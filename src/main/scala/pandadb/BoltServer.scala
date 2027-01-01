package pandadb

import java.io.{BufferedInputStream, BufferedOutputStream, ByteArrayOutputStream, DataInputStream, DataOutputStream, EOFException, IOException}
import java.net.{InetSocketAddress, Socket}
import java.nio.channels.ServerSocketChannel
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.concurrent.{ConcurrentHashMap, RejectedExecutionException, SynchronousQueue, ThreadPoolExecutor, TimeUnit}
import java.util.concurrent.atomic.AtomicLong
import pandadb.PackStream.Structure
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

private[pandadb] final class BoltServer(config: BoltConfig, store: Storage, engine: QueryEngine) extends AutoCloseable:
  private val listener = ServerSocketChannel.open().socket()
  listener.bind(new InetSocketAddress(config.host, config.port))
  val port: Int = listener.getLocalPort
  private val address = s"${if config.host.getHostAddress.contains(":") then s"[${config.host.getHostAddress}]" else config.host.getHostAddress}:$port"
  private val sockets = ConcurrentHashMap.newKeySet[Socket]()
  private val nextConnection = new AtomicLong()
  private val sessions = new ThreadPoolExecutor(0, 32, 30, TimeUnit.SECONDS, new SynchronousQueue[Runnable]())
  private val database = "neo4j"
  private val connectionThread = new Thread(() => accept(), "pandadb-bolt-listener")
  connectionThread.start()

  private def accept(): Unit =
    while !listener.isClosed do
      try
        val socket = listener.accept()
        socket.setTcpNoDelay(true)
        sockets.add(socket)
        try sessions.execute(() => serve(socket))
        catch
          case _: RejectedExecutionException =>
            sockets.remove(socket)
            socket.close()
      catch
        case _: IOException if listener.isClosed => ()
        case ex: IOException => System.err.println(s"Bolt listener: ${ex.getMessage}")

  private def serve(socket: Socket): Unit =
    try new Session(socket, s"pandadb-${nextConnection.incrementAndGet()}").run()
    catch
      case _: IOException | _: InterruptedException => ()
      case NonFatal(ex) => System.err.println(s"Bolt connection closed: ${ex.getMessage}")
    finally
      sockets.remove(socket)
      socket.close()

  override def close(): Unit =
    listener.close()
    connectionThread.join()
    sockets.asScala.foreach(_.close())
    sessions.shutdownNow()
    while !sessions.awaitTermination(1, TimeUnit.SECONDS) do ()

  private final class Session(socket: Socket, id: String):
    private val in = new DataInputStream(new BufferedInputStream(socket.getInputStream))
    private val out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream))
    private lazy val largeRecords = new BoltRecordWriter(socket.getChannel)
    private val maxMessageSize = 64 * 1024 * 1024
    private val version44 = 0x00000404
    private val version51 = 0x00000105
    private val manifest = 0x000001ff
    private var version = 0

    private final case class Cursor(result: QueryResult, queryType: String, var offset: Int = 0)
    private var explicit = false
    private var authenticated = false
    private var greeted = false
    private var failed = false
    private var tx: Option[Storage#Tx] = None
    private val cursors = mutable.Map.empty[Long, Cursor]
    private var lastCursor = -1L

    def run(): Unit =
      if !handshake() then return
      try
        var active = true
        while active do
          val message = PackStream.decode(readMessage()) match
            case item: Structure => item
            case _ => throw IllegalArgumentException("expected a Bolt message structure")
          if message.tag == 0x02 then active = false
          else if failed && message.tag != 0x0f then send(Structure(0x7e, Vector.empty))
          else
            try active = handle(message)
            catch
              case ex: IllegalArgumentException =>
                clear()
                failed = true
                val code = if Option(ex.getMessage).exists(_.startsWith("Cypher syntax")) then "SyntaxError" else "ArgumentError"
                failure(s"Neo.ClientError.Statement.$code", Option(ex.getMessage).getOrElse("invalid request"))
              case ex: IOException => throw ex
              case NonFatal(ex) =>
                clear()
                failed = true
                ex.printStackTrace(System.err)
                failure("Neo.DatabaseError.General.UnknownError", "PandaDB could not execute the query")
      finally clear()

    private def handshake(): Boolean =
      if in.readInt() != 0x6060b017 then return false
      val proposals = Vector.fill(4)(in.readInt())
      if proposals.head == manifest then
        out.writeInt(manifest)
        out.writeByte(2)
        out.writeInt(version51)
        out.writeInt(version44)
        out.writeByte(0)
        out.flush()
        version = in.readInt()
        val capabilities = in.readUnsignedByte()
        (version == version51 || version == version44) && capabilities == 0
      else
        version = proposals.iterator.flatMap { offered =>
          val min = ((offered >>> 8) & 255) - ((offered >>> 16) & 255)
          val max = (offered >>> 8) & 255
          Vector(version51, version44).find { v =>
            val minor = (v >>> 8) & 255
            (v & 255) == (offered & 255) && minor >= min && minor <= max
          }
        }.take(1).toVector.headOption.getOrElse(0)
        out.writeInt(version)
        out.flush()
        version != 0

    private def readMessage(): Array[Byte] =
      val body = new ByteArrayOutputStream()
      var complete = false
      while !complete do
        val length = in.readUnsignedShort()
        if length > 0 then
          require(body.size() + length <= maxMessageSize, "Bolt message exceeds size limit")
          val bytes = new Array[Byte](length)
          in.readFully(bytes)
          body.write(bytes)
        else complete = body.size() != 0
      body.toByteArray

    private def send(message: Structure): Unit =
      if message.tag == 0x71 then
        val size = BoltRecordWriter.largeBinarySize(message)
        if size > 0 then
          largeRecords.send(message, size)
          return
      val payload = PackStream.encode(message)
      var offset = 0
      while offset < payload.length do
        val size = Math.min(65535, payload.length - offset)
        out.writeShort(size)
        out.write(payload, offset, size)
        offset += size
      out.writeShort(0)
      out.flush()

    private def success(metadata: Map[String, Any] = Map.empty): Unit =
      send(Structure(0x70, Vector(metadata)))

    private def failure(code: String, reason: String): Unit =
      send(Structure(0x7f, Vector(Map("code" -> code, "message" -> reason))))

    private def clear(): Unit =
      cursors.clear()
      tx.foreach(_.close())
      tx = None
      explicit = false

    private def authorized(token: Map[?, ?]): Boolean =
      val fields = token.asInstanceOf[Map[String, Any]]
      config.user match
        case None => fields.getOrElse("scheme", "none") == "none"
        case Some(user) =>
          fields.get("scheme").contains("basic") && fields.get("principal").contains(user) &&
            fields.get("credentials").exists {
              case password: String =>
                MessageDigest.isEqual(password.getBytes(UTF_8), config.password.get.getBytes(UTF_8))
              case _ => false
            }

    private def authFailure(): Boolean =
      failure("Neo.ClientError.Security.Unauthorized", "authentication failed")
      false

    private def handle(message: Structure): Boolean =
      (message.tag, message.fields) match
        case (0x01, Vector(info: Map[?, ?])) if !greeted =>
          if version == version44 && !authorized(info) then return authFailure()
          greeted = true
          authenticated = version == version44
          // The official driver checks the Neo4j product prefix before using Bolt.
          success(Map("server" -> "Neo4j/5.1.0-PandaDB", "connection_id" -> id))
        case (0x6a, Vector(token: Map[?, ?])) if greeted && !authenticated && version == version51 =>
          if !authorized(token) then return authFailure()
          authenticated = true
          success()
        case (0x6b, Vector()) if authenticated && version == version51 =>
          clear()
          authenticated = false
          success()
        case (0x0f, Vector()) if greeted =>
          clear()
          failed = false
          success()
        case _ =>
          require(authenticated, "Bolt authentication is required")
          handleReady(message)
      true

    private def metadata(values: Map[?, ?], routing: Boolean = false): Map[String, Any] =
      val result = values.asInstanceOf[Map[String, Any]]
      require(result.get("db").forall(value => value == null || value == database || (routing && value == "system")),
        s"unknown database; use $database")
      require(result.get("imp_user").forall(_ == null), "user impersonation is unsupported")
      result

    private def handleReady(message: Structure): Unit = (message.tag, message.fields) match
      case (0x66, Vector(_: Map[?, ?], _: Vector[?], options: Map[?, ?])) =>
        require(tx.isEmpty, "ROUTE outside a transaction")
        val requested = metadata(options, routing = true).getOrElse("db", database)
        val roles = Vector("ROUTE", "READ", "WRITE").map(role => Map("role" -> role, "addresses" -> Vector(address)))
        success(Map("rt" -> Map("ttl" -> 300, "db" -> Option(requested).getOrElse(database), "servers" -> roles)))
      case (0x11, Vector(options: Map[?, ?])) =>
        require(tx.isEmpty, "transaction already open")
        tx = Some(store.begin(writable = !metadata(options).get("mode").contains("r")))
        explicit = true
        success()
      case (0x10, Vector(query: String, parameters: Map[?, ?], options: Map[?, ?])) =>
        val settings = metadata(options)
        require(explicit || tx.isEmpty, "consume the current result before RUN")
        val statement = engine.parse(query)
        if tx.isEmpty then
          require(!statement.writes || !settings.get("mode").contains("r"), "write in a read-only transaction")
          tx = Some(store.begin(writable = statement.writes))
        val bindings = parameters.asInstanceOf[Map[String, Any]].view.mapValues(NativeValues.decodeParameter).toMap
        val result = engine.execute(tx.get, statement, bindings)
        val queryType = if !statement.writes then "r" else if result.fields.isEmpty then "w" else "rw"
        lastCursor += 1
        cursors.update(lastCursor, Cursor(result, queryType))
        val summary = Map("fields" -> result.fields, "t_first" -> 0L)
        success(if explicit then summary.updated("qid", lastCursor) else summary)
      case (tag @ (0x3f | 0x2f), Vector(options: Map[?, ?])) =>
        val fields = options.asInstanceOf[Map[String, Any]]
        val id = fields.getOrElse("qid", -1L) match
          case -1L => lastCursor
          case query: Long => query
          case _ => throw IllegalArgumentException("qid must be an integer")
        val limit = fields.getOrElse("n", -1L) match
          case n: Long if n == -1 || n > 0 => n
          case _ => throw IllegalArgumentException("n must be positive or -1")
        consume(id, limit, tag == 0x3f)
      case (0x12, Vector()) =>
        require(explicit && tx.nonEmpty && cursors.isEmpty, "COMMIT requires a consumed transaction")
        tx.get.commit()
        clear()
        success()
      case (0x13, Vector()) =>
        require(explicit && tx.nonEmpty, "ROLLBACK requires an open transaction")
        clear()
        success()
      case _ => throw IllegalArgumentException(f"unsupported Bolt message 0x${message.tag}%02x")

    private def versioned(value: Any): Any =
      value match
        case dt: java.time.ZonedDateTime if version == version44 => NativeValues.encodeDateTime(dt, legacy = true)
        case Structure(tag, fields) if version == version44 => Structure(tag, fields.map(versioned))
        case Structure(0x4e, fields) =>
          Structure(0x4e, fields :+ fields(0).toString)
        case Structure(0x50, fields) => Structure(0x50, fields.map(versioned))
        case Structure(0x72, fields) => Structure(0x72, fields :+ fields(0).toString)
        case Structure(0x52, fields) =>
          Structure(0x52, fields ++ fields.take(3).map(_.toString))
        case sequence: Vector[?] => sequence.map(versioned)
        case map: Map[?, ?] => map.map((key, element) => key -> versioned(element))
        case other => other

    private def consume(id: Long, limit: Long, records: Boolean): Unit =
      val cursor = cursors.getOrElse(id, throw IllegalArgumentException("there is no result to consume"))
      val available = cursor.result.rows.size - cursor.offset
      val count = if limit == -1 then available else Math.min(limit, available).toInt
      val until = cursor.offset + count
      if records then
        cursor.result.rows.iterator.slice(cursor.offset, until).foreach { row =>
          send(Structure(0x71, Vector(versioned(row))))
        }
      cursor.offset = until
      if until < cursor.result.rows.size then success(Map("has_more" -> true))
      else
        cursors.remove(id)
        val metrics = if explicit then Map.empty[String, Long]
        else
          tx.get.commit()
          val measured = tx.get.queryMetrics
          clear()
          measured
        val summary = Map("type" -> cursor.queryType, "db" -> database, "t_last" -> 0L)
        val withStats = if cursor.result.stats.isEmpty then summary else summary.updated("stats", cursor.result.stats)
        val withMetrics = if metrics.isEmpty then withStats else withStats.updated("pandadb_metrics", metrics)
        success(cursor.result.plan.fold(withMetrics)(plan => withMetrics.updated("plan", plan)))
