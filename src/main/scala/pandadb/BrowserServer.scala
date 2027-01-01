package pandadb

import com.fasterxml.jackson.databind.{JsonNode, ObjectMapper}
import com.sun.net.httpserver.{BasicAuthenticator, HttpExchange, HttpServer}
import java.io.IOException
import java.net.{InetAddress, InetSocketAddress, URI}
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.{Locale, UUID}
import java.util.concurrent.{ArrayBlockingQueue, CountDownLatch, ThreadPoolExecutor, TimeUnit}
import org.neo4j.driver.{AccessMode, AuthToken, Config, Driver, GraphDatabase, SessionConfig, Value}
import org.neo4j.driver.exceptions.Neo4jException
import org.neo4j.driver.types.{MapAccessor, TypeSystem}
import pandadb.spi.PropertyPreviewImage
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.{Try, Using}
import scala.util.control.NonFatal

private[pandadb] object BrowserServer:
  val loopback: InetAddress = InetAddress.getByName("127.0.0.1")
  final case class Usage(description: String, example: String, prerequisite: Option[String] = None,
      parameters: Map[String, Array[Byte]] = Map.empty)
  val blobExample = Usage("BLOB.bytes() 从已有字节构造 BLOB。",
    "RETURN BLOB.bytes('text/plain', $data) AS sample;",
    parameters = Map("data" -> "PandaDB Browser preview".getBytes(UTF_8)))
  final case class Capability(name: String, usages: Vector[Usage])
  final case class Capabilities(
      builtInTypes: Vector[Capability], extendedTypes: Vector[Capability], relationships: Vector[Capability], properties: Vector[Capability] = Vector.empty
  )

  def capabilities(relations: DerivedRelations, plugins: Plugins, readOnly: Boolean): Capabilities =
    val blobDescription = "PandaDB 内置扩展类型，保存原始字节和 MIME 类型。"
    val blobUsages = if readOnly then Vector(Usage(blobDescription, "MATCH (e:Event) RETURN e.image AS photo LIMIT 1;"))
      else Vector(
        blobExample,
        Usage("从服务器的 BLOB 导入目录读取 logo.png。", "RETURN BLOB.load('logo.png') AS logo;")
      )
    val builtInTypes = Vector(Capability("BLOB", blobUsages))
    val extendedTypes = plugins.propertyTypes.sortBy(_.name).map { value =>
      val usages = if readOnly then Vector(Usage(value.description, ""))
        else value.constructors.map { constructor =>
          val name = value.constructorName(constructor)
          Usage(value.description, s"RETURN $name(${constructor.exampleArguments});",
            constructor.examplePrerequisite, constructor.exampleParameters)
        }
      Capability(value.name, usages)
    }
    val alternatives = relations.all.map { binding =>
      val rule = binding.rule
      val from = s"${rule.from.label}.${rule.from.property}"
      val to = s"${rule.to.label}.${rule.to.property}"
      val description = rule.description.getOrElse(s"$from → $to。 ${binding.provider.description}")
      val example = s"MATCH (a:${cypherName(rule.from.label)})-[:${cypherName(rule.name)}]->(b:${cypherName(rule.to.label)})\nRETURN a, b LIMIT 10;"
      rule.name -> Usage(s"$description 此查询从已有节点中查找匹配的关系。", example)
    }
    val relationships = alternatives.groupMap(_._1)(_._2).toVector.sortBy(_._1).map(Capability.apply)
    val properties = relations.properties.all.map { binding =>
      val prop = binding.rule
      val description = prop.description.getOrElse(s"${prop.from.label}.${prop.from.property} → ${prop.name}。 ${binding.provider.description}")
      val example = s"MATCH (n:${cypherName(prop.from.label)}) RETURN n.${cypherName(prop.name)} LIMIT 10;"
      prop.name -> Usage(description, example)
    }.groupMap(_._1)(_._2).toVector.sortBy(_._1).map(Capability.apply)
    Capabilities(builtInTypes, extendedTypes, relationships, properties)

  private def cypherName(value: String): String =
    if value.matches("[A-Za-z_][A-Za-z_0-9]*") then value
    else "`" + value.replace("`", "``") + "`"

  def connect(uri: String, auth: AuthToken): Driver =
    val config = Config.builder()
      .withMaxConnectionPoolSize(4)
      .withConnectionTimeout(5, TimeUnit.SECONDS)
      .withFetchSize(1).build()
    GraphDatabase.driver(uri, auth, config)

  def run(uri: String, auth: AuthToken, port: Int): Unit =
    require(port >= 0 && port <= 65535, "invalid Browser port")
    Using.resource(connect(uri, auth)) { driver =>
      driver.verifyConnectivity()
      Using.resource(new BrowserServer(driver, port, previewImages = Plugins.classpathPreviewImages())) { browser =>
        println(s"PandaDB Browser: ${browser.origin}/")
        val shutdown = new CountDownLatch(1)
        val finished = new CountDownLatch(1)
        val hook = new Thread(() => {
          shutdown.countDown()
          finished.await()
        }, "pandadb-browser-shutdown")
        Runtime.getRuntime.addShutdownHook(hook)
        try shutdown.await()
        finally
          try browser.close()
          finally finished.countDown()
          try Runtime.getRuntime.removeShutdownHook(hook)
          catch case _: IllegalStateException => ()
      }
    }

private[pandadb] final class BrowserServer(
    driver: Driver,
    port: Int,
    bindAddress: Option[InetAddress] = Some(BrowserServer.loopback),
    credentials: Option[(String, String)] = None,
    readOnly: Boolean = false,
    capabilities: Option[BrowserServer.Capabilities] = None,
    previewImages: Map[String, PropertyPreviewImage] = Map.empty
) extends AutoCloseable:
  private val json = new ObjectMapper()
  private val types = TypeSystem.getDefault()
  private val parameterizedExamples = if readOnly then Vector.empty else
    val usages = capabilities.toVector.flatMap(info => info.builtInTypes ++ info.extendedTypes ++ info.properties ++ info.relationships)
      .flatMap(_.usages)
    (BrowserServer.blobExample +: usages).filter(usage => usage.parameters.nonEmpty && usage.prerequisite.isEmpty).distinct
  private val assets = Map(
    "/" -> ("index.html", "text/html; charset=utf-8"),
    "/browser.css" -> ("browser.css", "text/css; charset=utf-8"),
    "/browser.js" -> ("browser.js", "application/javascript; charset=utf-8")
  )
  private val inlineTypes = Set("image/png", "image/jpeg", "image/gif", "image/webp", "image/avif", "image/svg+xml",
    "audio/mpeg", "audio/wav", "audio/x-wav", "audio/ogg", "audio/flac", "audio/mp4",
    "video/mp4", "video/webm", "video/ogg", "text/plain", "text/csv", "application/json")
  private val rangePattern = "bytes=([0-9]*)-([0-9]*)".r
  private val sessionConfig = SessionConfig.builder()
    .withDefaultAccessMode(if readOnly then AccessMode.READ else AccessMode.WRITE).build()
  private val executor = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.SECONDS,
    new ArrayBlockingQueue[Runnable](32), new ThreadPoolExecutor.CallerRunsPolicy())
  private val server = HttpServer.create(new InetSocketAddress(bindAddress.orNull, port), 32)
  val listeningPort: Int = server.getAddress.getPort
  private val displayHost = bindAddress.filterNot(_.isAnyLocalAddress).getOrElse(BrowserServer.loopback).getHostAddress
  val origin: String = if displayHost.contains(":") then s"http://[$displayHost]:$listeningPort"
    else s"http://$displayHost:$listeningPort"

  private sealed trait BlobSource
  private final case class Loaded(bytes: Array[Byte]) extends BlobSource
  private final case class Property(pattern: String, id: Long, key: String) extends BlobSource
  private final case class Generated(renderer: PropertyPreviewImage, input: String) extends BlobSource
  private final case class Blob(mimeType: String, source: BlobSource)
  private final case class Lease(blob: Blob, created: Long)
  private val leases = mutable.LinkedHashMap.empty[String, Lease]
  private val leaseLifetime = TimeUnit.MINUTES.toNanos(10)
  private val byteBudget = 64 * 1024 * 1024
  private var cachedBytes = 0L
  private val closing = new java.util.concurrent.atomic.AtomicBoolean()

  server.setExecutor(executor)
  private val context = server.createContext("/", exchange => handle(exchange))
  credentials.foreach { (user, password) =>
    val expectedPassword = password.getBytes(UTF_8)
    context.setAuthenticator(new BasicAuthenticator("PandaDB Browser", UTF_8):
      override def checkCredentials(name: String, secret: String): Boolean =
        name == user && MessageDigest.isEqual(secret.getBytes(UTF_8), expectedPassword)
    )
  }
  server.start()

  override def close(): Unit =
    if closing.compareAndSet(false, true) then
      server.stop(0)
      executor.shutdownNow()
      leases.synchronized { leases.clear() }

  private def handle(exchange: HttpExchange): Unit =
    val headers = exchange.getResponseHeaders
    headers.set("Cache-Control", "no-store")
    headers.set("X-Content-Type-Options", "nosniff")
    headers.set("Referrer-Policy", "no-referrer")
    headers.set("Cross-Origin-Resource-Policy", "same-origin")
    headers.set("Content-Security-Policy",
      "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; media-src 'self'; " +
      "connect-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'")
    try requestOrigin(exchange) match
      case None => error(exchange, 403, "Open the Browser using the IP address of this interface.")
      case Some(expectedOrigin) =>
        val method = exchange.getRequestMethod
        val path = exchange.getRequestURI.getRawPath
        (method, path) match
          case ("GET", item) if assets.contains(item) =>
            val (name, mime) = assets(item)
            Using.resource(getClass.getResourceAsStream(s"/browser/$name")) { stream =>
              val bytes = stream.readAllBytes()
              val content = if name == "index.html" then renderPage(bytes) else bytes
              send(exchange, 200, mime, content)
            }
          case ("POST", "/api/query") => runQuery(exchange, expectedOrigin)
          case ("GET", item) if item.matches("/api/blobs/[0-9a-f-]{36}") =>
            serveBlob(exchange, item.stripPrefix("/api/blobs/"))
          case _ => error(exchange, 404, "Page not found.")
    catch
      case _: IOException => () // The browser can close the request while a result is being written.
      case ex: IllegalArgumentException => error(exchange, 400, Option(ex.getMessage).getOrElse("Invalid query.").take(1000))
      case ex: Neo4jException => error(exchange, 400, Option(ex.getMessage).getOrElse("Query failed.").take(1000))
      case NonFatal(ex) =>
        System.err.println(s"PandaDB Browser request failed: ${ex.getClass.getSimpleName}")
        error(exchange, 500, "The Browser could not complete the request.")
    finally exchange.close()

  private def renderPage(bytes: Array[Byte]): Array[Byte] =
    new String(bytes, UTF_8)
      .replace("data-read-only=\"false\"", s"data-read-only=\"$readOnly\"")
      .replace("<!-- blob-example-query -->", escapeHtml(BrowserServer.blobExample.example))
      .replace("{{blob-example-attributes}}", exampleAttributes(BrowserServer.blobExample))
      .replace("<!-- built-in-types -->",
        capabilityList(capabilities.map(_.builtInTypes), "built-in-type", "暂无内置扩展类型"))
      .replace("<!-- extended-types -->",
        capabilityList(capabilities.map(_.extendedTypes), "extended-type", "暂无已加载的扩展属性类型"))
      .replace("<!-- derived-properties -->",
        capabilityList(capabilities.map(_.properties), "derived-property", "未配置推导属性"))
      .replace("<!-- derived-relationships -->",
        capabilityList(capabilities.map(_.relationships), "derived-relationship", "未配置推导关系"))
      .getBytes(UTF_8)

  private def exampleAttributes(usage: BrowserServer.Usage): String =
    val index = parameterizedExamples.indexOf(usage)
    if index < 0 then ""
    else
      val names = usage.parameters.keys.toVector.sorted.map("$" + _).mkString("、")
      s""" data-example="$index" data-example-parameters="${escapeHtml(names)}""""

  private def capabilityList(entries: Option[Vector[BrowserServer.Capability]], prefix: String, empty: String): String =
    entries match
      case None => "<li class=\"quiet\">当前连接未提供实例信息</li>"
      case Some(items) if items.isEmpty => s"<li class=\"quiet\">$empty</li>"
      case Some(items) => items.zipWithIndex.map { (entry, index) =>
        val id = s"$prefix-$index"
        val descriptions = entry.usages.zipWithIndex.map { (usage, usageIndex) =>
          val description = if entry.usages.lift(usageIndex - 1).exists(_.description == usage.description) then ""
            else s"""<p>${escapeHtml(usage.description)}</p>"""
          val example = if usage.example.isEmpty then "" else
            val action = usage.prerequisite match
              case Some(note) => s"""<p class="quiet">${escapeHtml(note)}</p>"""
              case None => s"""<button type="button" class="use-capability-example"${exampleAttributes(usage)}>填入查询框</button>"""
            s"""<pre><code class="capability-example">${escapeHtml(usage.example)}</code></pre>$action"""
          s"""<div class="capability-usage">$description$example</div>"""
        }.mkString
        s"""<li class="capability-item">
           |  <button type="button" class="capability-name" id="$id-name" aria-expanded="false" aria-controls="$id">${escapeHtml(entry.name)}</button>
           |  <div class="capability-description" role="group" aria-labelledby="$id-name" id="$id" hidden>
           |    <div class="capability-heading"><strong>${escapeHtml(entry.name)}</strong><button type="button" class="capability-close" aria-label="关闭说明">×</button></div>
           |    <div class="capability-body">$descriptions</div>
           |  </div>
           |</li>""".stripMargin
      }.mkString

  private def escapeHtml(value: String): String = value.flatMap {
    case '&' => "&amp;"
    case '<' => "&lt;"
    case '>' => "&gt;"
    case '"' => "&quot;"
    case '\'' => "&#39;"
    case c => c.toString
  }

  private def requestOrigin(exchange: HttpExchange): Option[String] =
    val endpoint = exchange.getLocalAddress
    Option(exchange.getRequestHeaders.getFirst("Host"))
      .flatMap(authority => Try(URI.create(s"http://$authority")).toOption)
      .filter { url =>
        val port = if url.getPort == -1 then 80 else url.getPort
        url.getRawPath == "" && url.getRawUserInfo == null && url.getRawQuery == null && url.getRawFragment == null &&
          port == endpoint.getPort
      }
      .flatMap(url => Option(url.getHost))
      .filter { host =>
        val address = host.stripPrefix("[").stripSuffix("]")
        (address.equalsIgnoreCase("localhost") && endpoint.getAddress.isLoopbackAddress) ||
          BrowserConfig.numericAddress(address).contains(endpoint.getAddress)
      }
      .map { host =>
        val authority = host.toLowerCase(Locale.ROOT)
        if endpoint.getPort == 80 then s"http://$authority" else s"http://$authority:${endpoint.getPort}"
      }

  private def runQuery(exchange: HttpExchange, expectedOrigin: String): Unit =
    val headers = exchange.getRequestHeaders
    if !Option(headers.getFirst("Origin")).contains(expectedOrigin) then
      error(exchange, 403, "The query must come from this Browser.")
      return
    if !Option(headers.getFirst("Content-Type")).exists(_.equalsIgnoreCase("text/plain; charset=utf-8")) then
      error(exchange, 415, "Send the query as UTF-8 text.")
      return
    val queryLimit = if readOnly then 4 * 1024 else 64 * 1024
    val body = exchange.getRequestBody.readNBytes(queryLimit + 1)
    if body.length > queryLimit then
      error(exchange, 413, s"The query exceeds ${queryLimit / 1024} KiB.")
      return
    CypherScript.parse(new String(body, UTF_8)).atEnd match
      case Vector(statement) =>
        val start = System.nanoTime()
        val query = if readOnly then BrowserQuery.forReadOnlyDemo(statement) else statement
        val parameters: Map[String, Object] = Option(headers.getFirst("X-PandaDB-Example")) match
          case None => Map.empty
          case Some(id) => id.toIntOption.flatMap(parameterizedExamples.lift).map(_.parameters).getOrElse(
            throw IllegalArgumentException("The Browser sample is unavailable. Select it again."))
        val payload = Using.resource(driver.session(sessionConfig)) { session =>
          val result = session.run(query, parameters.asJava)
          val keys = result.keys().asScala
          val output = json.createObjectNode()
          val columns = output.putArray("columns")
          keys.take(32).foreach(key => columns.add(key.take(200)))
          val rows = output.putArray("rows")
          val encoder = new ResultEncoder()
          var count = 0
          while count < 100 && result.hasNext do
            val record = result.next()
            val row = rows.addArray()
            (0 until columns.size()).foreach(index => row.add(encoder.value(record.get(index))))
            count += 1
          val limited = result.hasNext || keys.size > columns.size() || encoder.limited
          val counters = result.consume().counters()
          output.put("limited", limited)
          output.put("updated", counters.containsUpdates())
          output.put("elapsedMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
        }
        sendJson(exchange, 200, payload)
      case _ => error(exchange, 400, "Enter one Cypher statement at a time.")

  private def typed(value: Value): Boolean =
    value.hasType(types.MAP()) && value.get("codecVersion").hasType(types.INTEGER()) &&
      value.get("typeName").hasType(types.STRING()) && value.get("preview").hasType(types.MAP())

  private def binary(value: Value): Value =
    if typed(value) then value.get("original") else value

  private def describeBlob(value: Value): Option[(String, Long)] =
    if !value.hasType(types.MAP()) || !value.get("$type").hasType(types.STRING()) ||
        value.get("$type").asString() != "BLOB" || !value.get("mimeType").hasType(types.STRING()) ||
        !value.get("size").hasType(types.INTEGER()) then None
    else
      val mime = value.get("mimeType").asString().toLowerCase(Locale.ROOT)
      val size = value.get("size").asLong()
      Option.when(size >= 0 && size <= byteBudget && BlobValue.isMimeType(mime))(mime -> size)

  private final class ResultEncoder:
    private var remaining = 2500
    var limited = false

    private def text(raw: String): JsonNode =
      if raw.length > 1200 then limited = true
      json.getNodeFactory.textNode(raw.take(1200))

    private def truncate(): JsonNode =
      limited = true
      text("…")

    def value(item: Value, depth: Int = 0, property: Option[Property] = None): JsonNode =
      if remaining <= 0 || depth > 6 then return truncate()
      remaining -= 1
      val original = binary(item)
      describeBlob(original) match
        case Some((mime, size)) =>
          val output = json.createObjectNode().put("kind", "blob").put("mimeType", mime).put("size", size)
          if typed(item) then
            output.put("typeName", item.get("typeName").asString())
            output.put("summary", item.get("preview").get("summary").asString(""))
          val data = original.get("content")
          val source =
            if data.hasType(types.BYTES()) then
              val bytes = data.asByteArray()
              Option.when(bytes.length == size)(Loaded(bytes))
            else property
          source.foreach(blob => output.put("url", lease(Blob(mime, blob))))
          output
        case None if item.isNull => json.nullNode()
        case None if item.hasType(types.STRING()) => text(item.asString())
        case None if item.hasType(types.BOOLEAN()) => json.getNodeFactory.booleanNode(item.asBoolean())
        case None if item.hasType(types.INTEGER()) =>
          val value = item.asLong()
          if value >= -9007199254740991L && value <= 9007199254740991L then json.getNodeFactory.numberNode(value)
          else text(value.toString)
        case None if item.hasType(types.FLOAT()) => json.getNodeFactory.numberNode(item.asDouble())
        case None if item.hasType(types.BYTES()) => text(s"Bytes (${item.asByteArray().length})")
        case None if item.hasType(types.NODE()) =>
          val node = item.asNode()
          val output = json.createObjectNode().put("kind", "node").put("id", node.elementId())
          node.labels().asScala.take(32).foreach(label => output.withArray("labels").add(text(label)))
          output.set[JsonNode]("properties", properties(node, depth, "(e)", node.elementId()))
        case None if item.hasType(types.RELATIONSHIP()) =>
          val edge = item.asRelationship()
          val output = json.createObjectNode().put("kind", "relationship").put("id", edge.elementId())
            .put("type", edge.`type`().take(200)).put("from", edge.startNodeElementId()).put("to", edge.endNodeElementId())
          output.set[JsonNode]("properties", properties(edge, depth, "()-[e]->()", edge.elementId()))
        case None if typed(item) =>
          val typeName = item.get("typeName").asString()
          val summary = item.get("preview")
          val output = json.createObjectNode().put("kind", "typed").put("typeName", typeName)
          output.set[JsonNode]("preview", value(summary, depth + 1))
          previewImages.get(typeName).foreach { renderer =>
            val input = summary.get(renderer.field)
            if input.hasType(types.STRING()) && input.asString().length <= 8192 then
              output.put("graphicUrl", lease(Blob("image/png", Generated(renderer, input.asString()))))
          }
          output
        case None if item.hasType(types.MAP()) => properties(item, depth)
        case None if item.hasType(types.LIST()) =>
          val result = json.createArrayNode()
          item.values().asScala.take(40).foreach(element => result.add(value(element, depth + 1)))
          if item.size() > 40 then result.add(truncate())
          result
        case None => text(item.toString)

    private def properties(item: MapAccessor, depth: Int, pattern: String = "", id: String = ""): JsonNode =
      val result = json.createObjectNode()
      val keys = item.keys().asScala
      val numericId = id.toLongOption
      keys.take(40).foreach { key =>
        val locator = numericId.filter(_ => key.nonEmpty && !key.exists(c => c == '\r' || c == '\n'))
          .map(Property(pattern, _, key))
        result.set[JsonNode](key.take(200), value(item.get(key), depth + 1, locator))
      }
      if keys.size > 40 then limited = true
      result

  private def lease(blob: Blob): String = leases.synchronized {
    val now = System.nanoTime()
    leases.keysIterator.filter(key => now - leases(key).created > leaseLifetime).toVector.foreach(remove)
    val bytes = storedBytes(blob)
    while leases.size >= 256 || cachedBytes + bytes > byteBudget do remove(leases.head._1)
    val key = UUID.randomUUID().toString
    leases(key) = Lease(blob, now)
    cachedBytes += bytes
    s"/api/blobs/$key"
  }

  private def storedBytes(blob: Blob): Long = blob.source match
    case Loaded(bytes) => bytes.length.toLong
    case Generated(_, input) => input.length.toLong * 2
    case _: Property => 0L

  private def remove(key: String): Unit =
    leases.remove(key).foreach(entry => cachedBytes -= storedBytes(entry.blob))

  private def fetchBlob(key: String): Option[(String, Array[Byte])] =
    val stored = leases.synchronized {
      val entry = leases.get(key).filter(value => System.nanoTime() - value.created <= leaseLifetime)
      if entry.isEmpty then remove(key)
      entry.map(_.blob)
    }
    stored.flatMap { blob =>
      blob.source match
        case Loaded(bytes) => Some(blob.mimeType -> bytes)
        case Generated(renderer, input) =>
          val bytes = renderer.renderPng(input)
          Option.when(bytes.nonEmpty && bytes.length <= 2 * 1024 * 1024)(blob.mimeType -> bytes)
        case Property(pattern, id, key) =>
          val name = "`" + key.replace("`", "``") + "`"
          Using.resource(driver.session(sessionConfig)) { session =>
            val result = session.run(s"MATCH $pattern WHERE id(e) = $$id RETURN e.$name AS blob LIMIT 1",
              java.util.Map.of[String, Object]("id", Long.box(id)))
            val data = if result.hasNext then
              val value = binary(result.next().get("blob"))
              describeBlob(value).flatMap { (mime, size) =>
                val content = value.get("content")
                if !content.hasType(types.BYTES()) then None
                else
                  val bytes = content.asByteArray()
                  Option.when(size == bytes.length)(mime -> bytes)
              }
            else None
            result.consume()
            data
          }
    }

  private def serveBlob(exchange: HttpExchange, key: String): Unit = fetchBlob(key) match
    case None => error(exchange, 404, "The BLOB is unavailable. Run the query again.")
    case Some((mime, bytes)) =>
      val download = exchange.getRequestURI.getRawQuery == "download"
      val safeInline = inlineTypes(mime) && !download
      val headers = exchange.getResponseHeaders
      headers.set("Content-Security-Policy", "sandbox; default-src 'none'; style-src 'unsafe-inline'")
      headers.set("Accept-Ranges", "bytes")
      if !safeInline then
        val extension = mime.split("/").last.take(20)
        headers.set("Content-Disposition", s"""attachment; filename="blob.$extension"""")
      val responseType = if safeInline then mime else "application/octet-stream"
      Option(exchange.getRequestHeaders.getFirst("Range")) match
        case None => send(exchange, 200, responseType, bytes)
        case Some(range) =>
          byteRange(range, bytes.length) match
            case Some((start, end)) =>
              headers.set("Content-Range", s"bytes $start-$end/${bytes.length}")
              send(exchange, 206, responseType, bytes, start, end - start + 1)
            case None =>
              headers.set("Content-Range", s"bytes */${bytes.length}")
              error(exchange, 416, "This byte range is unavailable.")

  private def byteRange(value: String, length: Int): Option[(Int, Int)] = value match
    case rangePattern("", suffix) =>
      suffix.toLongOption.filter(count => count > 0 && length > 0)
        .map(count => ((length.toLong - count).max(0).toInt, length - 1))
    case rangePattern(first, last) =>
      for
        start <- first.toLongOption.filter(_ < length)
        end <- (if last.isEmpty then Some(length.toLong - 1) else last.toLongOption)
        if end >= start
      yield (start.toInt, end.min(length.toLong - 1).toInt)
    case _ => None

  private def error(exchange: HttpExchange, status: Int, message: String): Unit =
    sendJson(exchange, status, json.createObjectNode().put("error", message))

  private def sendJson(exchange: HttpExchange, status: Int, value: JsonNode): Unit =
    send(exchange, status, "application/json; charset=utf-8", json.writeValueAsBytes(value))

  private def send(exchange: HttpExchange, status: Int, mime: String, bytes: Array[Byte]): Unit =
    send(exchange, status, mime, bytes, 0, bytes.length)

  private def send(exchange: HttpExchange, status: Int, mime: String, bytes: Array[Byte], offset: Int, count: Int): Unit =
    exchange.getResponseHeaders.set("Content-Type", mime)
    exchange.sendResponseHeaders(status, if count == 0 then -1L else count.toLong)
    if count > 0 then exchange.getResponseBody.write(bytes, offset, count)
