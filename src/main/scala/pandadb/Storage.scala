package pandadb

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.{Base64, UUID}
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import org.rocksdb.*
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

private[pandadb] sealed trait GraphElement:
  def id: Long
  def properties: Map[String, Any]

private[pandadb] final case class Node(id: Long, labels: Vector[String], properties: Map[String, Any]) extends GraphElement
private[pandadb] final case class Edge(
    id: Long, from: Long, to: Long, kind: String, properties: Map[String, Any], derived: Boolean = false
) extends GraphElement
private[pandadb] final case class BlobRef(id: String, mimeType: String, size: Int):
  def metadata: Map[String, Any] = Map("$type" -> "BLOB", "mimeType" -> mimeType, "size" -> size)

private[pandadb] final class Storage(directory: Path, maxBlobBytes: Int) extends AutoCloseable:
  RocksDB.loadLibrary()
  Files.createDirectories(directory)

  private val names = Vector("default", "nodes", "edges", "labels", "adjacency", "blobs", "features")
  private val options = new DBOptions().setCreateIfMissing(true).setCreateMissingColumnFamilies(true)
  private val columnOptions = names.map(_ => new ColumnFamilyOptions())
  private val handles = new java.util.ArrayList[ColumnFamilyHandle]()
  private val descriptors = names.zip(columnOptions).map { (name, settings) =>
    new ColumnFamilyDescriptor(bytes(name), settings)
  }
  private val database =
    try RocksDB.open(options, directory.toString, descriptors.asJava, handles)
    catch
      case ex: Exception =>
        handles.asScala.reverseIterator.foreach(_.close())
        columnOptions.reverseIterator.foreach(_.close())
        options.close()
        throw ex
  private val columns = names.zip(handles.asScala).toMap
  private val writer = new ReentrantLock(true)
  private val featureWrites = new Object()
  private val nextId = new AtomicLong(
    Option(database.get(columns("default"), bytes("last-id")))
      .map(PackStream.decode(_).asInstanceOf[Long]).getOrElse(0L)
  )

  private def bytes(s: String): Array[Byte] = s.getBytes(UTF_8)
  private def idKey(id: Long): String = f"$id%016x"
  private def keyPart(value: String): String = Base64.getUrlEncoder.withoutPadding().encodeToString(bytes(value))
  private def idValue(value: Any): String = Base64.getUrlEncoder.withoutPadding().encodeToString(PackStream.encode(value))

  def begin(writable: Boolean): Tx =
    if writable then writer.lockInterruptibly()
    try new Tx(writable)
    catch
      case ex: Exception =>
        if writable then writer.unlock()
        throw ex

  override def close(): Unit =
    handles.asScala.reverseIterator.foreach(_.close())
    database.close()
    columnOptions.reverseIterator.foreach(_.close())
    options.close()

  final class Tx private[Storage] (val writable: Boolean) extends AutoCloseable:
    private val snapshot = database.getSnapshot()
    private val readOptions = new ReadOptions().setSnapshot(snapshot)
    private val changes = mutable.Map.empty[String, mutable.TreeMap[String, Option[Array[Byte]]]]
    private val blobReferences = mutable.Map.empty[BlobRef, Long].withDefaultValue(0L)
    private val newBlobs = mutable.Set.empty[String]
    private val featureMemo = mutable.Map.empty[String, Vector[Vector[Double]]]
    private var closed = false
    private var committed = false

    private def get(column: String, key: String): Option[Array[Byte]] =
      changes.get(column).flatMap(_.get(key)).getOrElse {
        Option(database.get(columns(column), readOptions, bytes(key)))
      }

    private def put(column: String, key: String, value: Array[Byte]): Unit =
      require(writable, "write in a read-only transaction")
      changes.getOrElseUpdate(column, mutable.TreeMap.empty).update(key, Some(value))

    private def remove(column: String, key: String): Unit =
      require(writable, "write in a read-only transaction")
      changes.getOrElseUpdate(column, mutable.TreeMap.empty).update(key, None)

    private def scan(column: String, prefix: String): Vector[Array[Byte]] =
      val entries = mutable.TreeMap.empty[String, Array[Byte]]
      val iterator = database.newIterator(columns(column), readOptions)
      try
        iterator.seek(bytes(prefix))
        var inside = iterator.isValid
        while inside do
          val key = new String(iterator.key(), UTF_8)
          if key.startsWith(prefix) then
            entries.put(key, iterator.value())
            iterator.next()
            inside = iterator.isValid
          else inside = false
        iterator.status()
      finally iterator.close()
      changes.get(column).foreach(_.iteratorFrom(prefix).takeWhile(_._1.startsWith(prefix)).foreach {
        case (key, Some(value)) => entries.put(key, value)
        case (key, None) => entries.remove(key)
      })
      entries.valuesIterator.toVector

    private def packProperties(properties: Map[String, Any]): Map[String, Any] =
      properties.map { (key, value) =>
        val encoded = value match
          case b: BlobRef => PackStream.Structure(0x42, Vector(b.id, b.mimeType, b.size.toLong))
          case other => other
        key -> encoded
      }

    private def unpackProperties(value: Any): Map[String, Any] =
      value.asInstanceOf[Map[String, Any]].map { (key, value) =>
        val decoded = value match
          case PackStream.Structure(0x42, Vector(id: String, mime: String, size: Long)) =>
            BlobRef(id, mime, size.toInt)
          case other => other
        key -> decoded
      }

    private def decodeNode(value: Array[Byte]): Node = PackStream.decode(value) match
      case PackStream.Structure(0x4e, Vector(id: Long, labels: Vector[?], props)) =>
        Node(id, labels.asInstanceOf[Vector[String]], unpackProperties(props))
      case _ => throw IllegalStateException("invalid stored node")

    private def decodeEdge(value: Array[Byte]): Edge = PackStream.decode(value) match
      case PackStream.Structure(0x52, Vector(id: Long, from: Long, to: Long, kind: String, props)) =>
        Edge(id, from, to, kind, unpackProperties(props))
      case _ => throw IllegalStateException("invalid stored relationship")

    private def labelKeys(node: Node): Vector[String] = node.labels.flatMap { label =>
      val prefix = keyPart(label)
      val labelKey = s"l/$prefix/${idKey(node.id)}"
      node.properties.get("id").collect {
        case id: (String | Boolean) =>
          s"i/$prefix/${idValue(id)}/${idKey(node.id)}"
      }.fold(Vector(labelKey))(id => Vector(labelKey, id))
    }

    private def writeNode(node: Node, previous: Option[Node]): Unit =
      trackBlobs(previous.map(_.properties).getOrElse(Map.empty), node.properties)
      val keys = labelKeys(node)
      previous.foreach(old => labelKeys(old).filterNot(keys.contains).foreach(remove("labels", _)))
      keys.foreach(put("labels", _, PackStream.encode(node.id)))
      put("nodes", idKey(node.id), PackStream.encode(
        PackStream.Structure(0x4e, Vector(node.id, node.labels, packProperties(node.properties)))
      ))

    private def edgeKeys(edge: Edge): Vector[String] = Vector(
      s"o/${idKey(edge.from)}/${keyPart(edge.kind)}/${idKey(edge.id)}",
      s"i/${idKey(edge.to)}/${keyPart(edge.kind)}/${idKey(edge.id)}"
    )

    private def writeEdge(edge: Edge, previous: Option[Edge]): Unit =
      require(!edge.derived, "derived relationships cannot be written")
      trackBlobs(previous.map(_.properties).getOrElse(Map.empty), edge.properties)
      edgeKeys(edge).foreach(put("adjacency", _, PackStream.encode(edge.id)))
      put("edges", idKey(edge.id), PackStream.encode(
        PackStream.Structure(0x52, Vector(edge.id, edge.from, edge.to, edge.kind, packProperties(edge.properties)))
      ))

    private def allocateId(): Long =
      val id = nextId.incrementAndGet()
      put("default", "last-id", PackStream.encode(id))
      id

    def node(id: Long): Option[Node] = get("nodes", idKey(id)).map(decodeNode)
    def edge(id: Long): Option[Edge] = get("edges", idKey(id)).map(decodeEdge)

    def nodes(label: Option[String], id: Option[Any] = None): Iterator[Node] = label match
      case Some(label) =>
        val labelPart = keyPart(label)
        val prefix = id.collect {
          case id: (String | Boolean) => s"i/$labelPart/${idValue(id)}/"
        }.getOrElse(s"l/$labelPart/")
        scan("labels", prefix).iterator.flatMap(raw => node(PackStream.decode(raw).asInstanceOf[Long]))
      case None => scan("nodes", "").iterator.map(decodeNode)

    def adjacency(node: Long, outgoing: Boolean, kind: Option[String]): Iterator[Edge] =
      val direction = if outgoing then "o" else "i"
      val prefix = s"$direction/${idKey(node)}/" + kind.map(s => keyPart(s) + "/").getOrElse("")
      scan("adjacency", prefix).iterator.flatMap(raw => edge(PackStream.decode(raw).asInstanceOf[Long]))

    def createNode(labels: Vector[String], properties: Map[String, Any]): Node =
      val result = Node(allocateId(), labels.distinct, storableProperties(properties))
      writeNode(result, None)
      result

    def createEdge(from: Node, to: Node, kind: String, properties: Map[String, Any]): Edge =
      require(node(from.id).isDefined && node(to.id).isDefined, "relationship endpoints must exist")
      val result = Edge(allocateId(), from.id, to.id, kind, storableProperties(properties))
      writeEdge(result, None)
      result

    def set(element: GraphElement, property: String, value: Any): GraphElement =
      def update(props: Map[String, Any]): Map[String, Any] =
        if value == null then props.removed(property) else props.updated(property, storable(value))
      element match
        case existing: Node =>
          val current = node(existing.id).getOrElse(throw IllegalArgumentException("node was deleted"))
          val updated = current.copy(properties = update(current.properties))
          writeNode(updated, Some(current))
          updated
        case existing: Edge =>
          require(!existing.derived, "derived relationships cannot be written")
          val current = edge(existing.id).getOrElse(throw IllegalArgumentException("relationship was deleted"))
          val updated = current.copy(properties = update(current.properties))
          writeEdge(updated, Some(current))
          updated

    def delete(element: GraphElement, detach: Boolean): Unit = element match
      case item: Node => node(item.id).foreach { current =>
        val edges = (adjacency(current.id, true, None) ++ adjacency(current.id, false, None)).toVector.distinctBy(_.id)
        require(detach || edges.isEmpty, "node has relationships; use DETACH DELETE")
        edges.foreach(delete(_, detach = false))
        trackBlobs(current.properties, Map.empty)
        labelKeys(current).foreach(remove("labels", _))
        remove("nodes", idKey(current.id))
      }
      case item: Edge =>
        require(!item.derived, "derived relationships cannot be deleted")
        edge(item.id).foreach { current =>
          trackBlobs(current.properties, Map.empty)
          edgeKeys(current).foreach(remove("adjacency", _))
          remove("edges", idKey(current.id))
        }

    private def storableProperties(values: Map[String, Any]): Map[String, Any] =
      values.collect { case (key, value) if value != null => key -> storable(value) }

    private def storable(value: Any): Any = value match
      case m: Map[?, ?] if m.asInstanceOf[Map[String, Any]].get("$type").contains("BLOB") =>
        val fields = m.asInstanceOf[Map[String, Any]]
        require(fields.keySet == Set("$type", "content", "mimeType"), "BLOB requires content and mimeType")
        (fields("content"), fields("mimeType")) match
          case (data: Array[Byte], mime: String) => putBlob(data, mime)
          case _ => throw IllegalArgumentException("BLOB content must be bytes and mimeType a string")
      case scalar: (String | Boolean | Long | Double | BlobRef | Array[Byte]) => scalar
      case list: Vector[?] =>
        require(list.forall {
          case _: (String | Boolean | Long | Double) => true
          case _ => false
        } && list.map(_.getClass).distinct.size <= 1, "expected a homogeneous list of scalar properties")
        list
      case _ => throw IllegalArgumentException("unsupported graph property value")

    private val chunkSize = 1024 * 1024

    private def putBlob(data: Array[Byte], mime: String): BlobRef =
      require(mime.matches("[A-Za-z0-9][A-Za-z0-9.+_-]*/[A-Za-z0-9][A-Za-z0-9.+_-]*"), "invalid BLOB MIME type")
      require(data.length <= maxBlobBytes, "BLOB exceeds configured size limit")
      val id = UUID.randomUUID().toString
      val ref = BlobRef(id, mime, data.length)
      newBlobs += id
      blobReferences.update(ref, 0L)
      data.grouped(chunkSize).zipWithIndex.foreach { (chunk, index) =>
        put("blobs", s"$id/$index", chunk)
      }
      ref

    private def trackBlobs(previous: Map[String, Any], current: Map[String, Any]): Unit =
      previous.valuesIterator.collect { case ref: BlobRef => ref }.foreach { ref =>
        blobReferences.update(ref, blobReferences(ref) - 1L)
      }
      current.valuesIterator.collect { case ref: BlobRef => ref }.foreach { ref =>
        blobReferences.update(ref, blobReferences(ref) + 1L)
      }

    private def referenceKey(ref: BlobRef): String = s"${ref.id}/refs"

    private def finalizeBlobs(): Unit =
      blobReferences.foreach { (ref, delta) =>
        val oldCount = get("blobs", referenceKey(ref)).map(PackStream.decode(_).asInstanceOf[Long]).getOrElse(0L)
        val count = Math.addExact(oldCount, delta)
        require(count >= 0, "invalid BLOB reference count")
        if count > 0 then put("blobs", referenceKey(ref), PackStream.encode(count))
        else
          remove("blobs", referenceKey(ref))
          val chunks = (ref.size + chunkSize - 1) / chunkSize
          (0 until chunks).foreach(index => remove("blobs", s"${ref.id}/$index"))
          val prefix = s"${ref.id}/"
          changes.get("features").foreach { entries =>
            entries.keysIterator.filter(_.startsWith(prefix)).toVector.foreach(remove("features", _))
          }
          // This iterator uses the latest view to include cached results written since the transaction snapshot.
          val iterator = database.newIterator(columns("features"))
          try
            iterator.seek(bytes(prefix))
            var inside = iterator.isValid
            while inside do
              val key = new String(iterator.key(), UTF_8)
              if key.startsWith(prefix) then
                remove("features", key)
                iterator.next()
                inside = iterator.isValid
              else inside = false
            iterator.status()
          finally iterator.close()
      }

    def blob(ref: BlobRef): Array[Byte] =
      val data = new Array[Byte](ref.size)
      var offset = 0
      var index = 0
      while offset < data.length do
        val part = get("blobs", s"${ref.id}/$index").getOrElse(throw IllegalStateException("missing BLOB chunk"))
        Array.copy(part, 0, data, offset, part.length)
        offset += part.length
        index += 1
      data

    def features(ref: BlobRef, model: String)(compute: => Vector[Vector[Double]]): Vector[Vector[Double]] =
      val key = s"${ref.id}/$model"
      featureMemo.getOrElseUpdate(key, {
        val persisted = Option(database.get(columns("features"), bytes(key)))
        persisted match
          case Some(value) => PackStream.decode(value).asInstanceOf[Vector[Vector[Double]]]
          case None =>
            val result = compute
            val encoded = PackStream.encode(result)
            if newBlobs(ref.id) then put("features", key, encoded)
            else featureWrites.synchronized {
              if database.get(columns("blobs"), bytes(referenceKey(ref))) != null then
                database.put(columns("features"), bytes(key), encoded)
            }
            result
      })

    def commit(): Unit =
      require(!closed && !committed, "transaction is closed")
      if changes.nonEmpty then featureWrites.synchronized {
        finalizeBlobs()
        val batch = new WriteBatch()
        val writeOptions = new WriteOptions().setSync(true)
        try
          changes.foreach { (column, entries) =>
            val handle = columns(column)
            entries.foreach {
              case (key, Some(value)) => batch.put(handle, bytes(key), value)
              case (key, None) => batch.delete(handle, bytes(key))
            }
          }
          database.write(writeOptions, batch)
        finally
          writeOptions.close()
          batch.close()
      }
      committed = true

    override def close(): Unit =
      if !closed then
        closed = true
        readOptions.close()
        database.releaseSnapshot(snapshot)
        if writable then writer.unlock()
