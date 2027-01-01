package pandadb

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.{Arrays, UUID}
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import org.rocksdb.*
import pandadb.spi.TypedValue
import scala.collection.immutable.AbstractMap
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

private[pandadb] sealed trait GraphElement:
  def id: Long
  def properties: Map[String, Any]

private[pandadb] final case class Node(id: Long, labels: Vector[String], properties: Map[String, Any]) extends GraphElement
private[pandadb] final case class Edge(
    id: Long, from: Long, to: Long, kind: String, properties: Map[String, Any], derived: Boolean = false
) extends GraphElement
private[pandadb] final class Storage(
    directory: Path, maxBlobBytes: Int, indexedProperties: Set[String] = Set.empty
) extends AutoCloseable:
  import StorageKeys.*

  RocksDB.loadLibrary()
  Files.createDirectories(directory)

  private val propertyColumn = "property-index"
  private val nodeProperties = "node-properties"
  private val edgeProperties = "edge-properties"
  private val dictionary = "dictionary"
  private val names = Vector("default", "nodes", "edges", "labels", "adjacency", "blobs", "features",
    propertyColumn, nodeProperties, edgeProperties, dictionary)
  private val prefixSizes = Map("labels" -> taggedTokenSize, "adjacency" -> adjacencyAnchorSize,
    propertyColumn -> taggedTokenSize, nodeProperties -> entitySize, edgeProperties -> entitySize, "features" -> 37)
  private val wholeKeyFilters = Set("nodes", "edges", "labels", "blobs", "features", nodeProperties, edgeProperties)
  private val bloom = new BloomFilter(10.0)
  private val options = new DBOptions().setCreateIfMissing(true).setCreateMissingColumnFamilies(true)
  private val columnOptions = names.map { name =>
    val settings = new ColumnFamilyOptions()
    prefixSizes.get(name).foreach(settings.useFixedLengthPrefixExtractor)
    if wholeKeyFilters(name) || prefixSizes.contains(name) then
      settings.setTableFormatConfig(new BlockBasedTableConfig()
        .setFilterPolicy(bloom).setWholeKeyFiltering(wholeKeyFilters(name)))
    settings
  }
  private val handles = new java.util.ArrayList[ColumnFamilyHandle]()
  private val descriptors = names.zip(columnOptions).map { (name, settings) =>
    new ColumnFamilyDescriptor(text(name), settings)
  }
  private val database =
    try RocksDB.open(options, directory.toString, descriptors.asJava, handles)
    catch
      case ex: Exception =>
        handles.asScala.reverseIterator.foreach(_.close())
        columnOptions.reverseIterator.foreach(_.close())
        options.close()
        bloom.close()
        throw ex
  private val columns = names.zip(handles.asScala).toMap
  private val writer = new ReentrantLock(true)
  private val featureWrites = new Object()
  private val tokenLock = new Object()
  private val nextId = new AtomicLong(
    Option(database.get(columns("default"), text("last-id")))
      .map(PackStream.decode(_).asInstanceOf[Long]).getOrElse(0L)
  )
  private val formatMarker = text("graph-format")
  private val migrationMarker = text("graph-format-2-migrating")
  private val indexMarker = text("property-index-v3-ready")

  private enum TokenKind:
    case Label, Property, Relationship
    def tag: Byte = ordinal.toByte

  private final case class Tokens(names: Vector[String] = Vector.empty, ids: Map[String, Int] = Map.empty):
    def name(id: Int): String = names(id - 1)
    def add(name: String): Tokens = Tokens(names :+ name, ids.updated(name, Math.addExact(names.size, 1)))

  private var tokens = Vector.fill(TokenKind.values.length)(Tokens())

  try
    loadTokens()
    migrate()
    preparePropertyIndexes()
  catch
    case NonFatal(ex) =>
      close()
      throw ex

  private def loadTokens(): Unit =
    Using.resource(database.newIterator(columns(dictionary))) { iterator =>
      iterator.seekToFirst()
      while iterator.isValid do
        val key = iterator.key()
        require(key.length == taggedTokenSize, "invalid dictionary key")
        val category = key(0).toInt
        require(category >= 0 && category < tokens.size, "invalid dictionary category")
        val current = tokens(category)
        val name = new String(iterator.value(), UTF_8)
        require(tokenId(key, 1) == current.names.size + 1 && !current.ids.contains(name), "invalid dictionary ID")
        tokens = tokens.updated(category, current.add(name))
        iterator.next()
      iterator.status()
    }

  private def migrate(): Unit =
    val metadata = columns("default")
    Option(database.get(metadata, formatMarker)) match
      case Some(version) =>
        require(Arrays.equals(version, Array[Byte](2)), "unsupported PandaDB storage format")
      case None =>
        Using.resource(new WriteOptions().setSync(true)) { options =>
          if database.get(metadata, migrationMarker) == null then
            Using.resource(new WriteBatch()) { batch =>
              Vector("labels" -> "i/", "labels" -> "l/", "adjacency" -> "o/", "adjacency" -> "i/",
                propertyColumn -> "p/").foreach { (column, key) =>
                val prefix = text(key)
                batch.deleteRange(columns(column), prefix, upperBound(prefix).get)
              }
              batch.put(metadata, migrationMarker, Array.emptyByteArray)
              database.write(options, batch)
            }
          migrateRecords("nodes", (tx, key, raw) => tx.migrateNode(key, raw))
          migrateRecords("edges", (tx, key, raw) => tx.migrateEdge(key, raw))
          Using.resource(new WriteBatch()) { batch =>
            batch.delete(metadata, migrationMarker)
            batch.delete(metadata, text("property-index-v1-ready"))
            batch.put(metadata, formatMarker, Array[Byte](2))
            database.write(options, batch)
          }
        }

  private def migrateRecords(column: String, convert: (Tx, Array[Byte], Array[Byte]) => Unit): Unit =
    Using.resource(database.newIterator(columns(column))) { iterator =>
      iterator.seekToFirst()
      while iterator.isValid do
        Using.resource(begin(writable = true)) { tx =>
          var count = 0
          while iterator.isValid && count < 1000 do
            val key = iterator.key()
            if key.length == 16 then
              convert(tx, key, iterator.value())
              count += 1
            else require(key.length == entitySize, "invalid graph record key")
            iterator.next()
          iterator.status()
          tx.commit()
        }
    }

  private def preparePropertyIndexes(): Unit =
    val metadata = columns("default")
    val expected = PackStream.encode(indexedProperties.toVector.sorted)
    val ready = database.get(metadata, indexMarker)
    if !Arrays.equals(ready, expected) then
      val index = columns(propertyColumn)
      Using.resource(new WriteOptions().setSync(true)) { writeOptions =>
        Using.resource(new WriteBatch()) { batch =>
          batch.delete(metadata, indexMarker)
          batch.deleteRange(index, text("p"), text("q"))
          database.write(writeOptions, batch)
        }
        val table = tokens(TokenKind.Property.ordinal)
        val indexed = indexedProperties.flatMap(table.ids.get)
        if indexed.nonEmpty then
          Using.resources(database.newIterator(columns(nodeProperties)), new WriteBatch()) { (iterator, batch) =>
            iterator.seekToFirst()
            while iterator.isValid do
              val key = iterator.key()
              val property = tokenId(key, entitySize)
              if indexed(property) then
                indexedValue(property, PackStream.decode(iterator.value())).foreach { prefix =>
                  batch.put(index, withId(prefix, entityId(key)), Array.emptyByteArray)
                  if batch.count() >= 1000 then
                    database.write(writeOptions, batch)
                    batch.clear()
                }
              iterator.next()
            iterator.status()
            if batch.count() > 0 then database.write(writeOptions, batch)
          }
        database.put(metadata, writeOptions, indexMarker, expected)
      }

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
    bloom.close()

  final class Tx private[Storage] (val writable: Boolean) extends AutoCloseable:
    private val (snapshot, initialTokens) = tokenLock.synchronized((database.getSnapshot(), tokens))
    private val readOptions = new ReadOptions().setSnapshot(snapshot)
    private val changes = mutable.Map.empty[String, mutable.TreeMap[Key, Option[Array[Byte]]]]
    private var transactionTokens = initialTokens
    private val blobReferences = mutable.Map.empty[BlobRef, Long].withDefaultValue(0L)
    private val newBlobs = mutable.Set.empty[String]
    private val featureMemo = mutable.Map.empty[String, Any]
    private var closed = false
    private var committed = false

    private val measureQueries = Storage.measureQueries
    private var matchNanos = 0L
    private var batchNanos = 0L
    private var syncNanos = 0L
    private var nodeReads = 0L
    private var nodeReadCalls = 0L
    private var propertyReads = 0L
    private var topCandidates = 0L
    private var topRetained = 0L

    def blobSizeLimit: Int = maxBlobBytes

    def measureMatch[A](run: => A): A =
      if !measureQueries then run
      else
        val started = System.nanoTime()
        try run
        finally matchNanos += System.nanoTime() - started

    def recordTopK(candidates: Long, retained: Int): Unit =
      if measureQueries then
        topCandidates += candidates
        topRetained += retained

    def queryMetrics: Map[String, Long] =
      if !measureQueries then Map.empty
      else Map("match_ns" -> matchNanos, "batch_ns" -> batchNanos, "sync_ns" -> syncNanos,
        "node_reads" -> nodeReads, "node_read_calls" -> nodeReadCalls, "property_reads" -> propertyReads,
        "top_k_candidates" -> topCandidates, "top_k_retained" -> topRetained)

    private def lookup(kind: TokenKind, name: String): Option[Int] = transactionTokens(kind.ordinal).ids.get(name)

    private def token(kind: TokenKind, name: String): Int =
      lookup(kind, name).getOrElse {
        require(UTF_8.newEncoder().canEncode(name), "invalid Unicode name")
        val updated = transactionTokens(kind.ordinal).add(name)
        val id = updated.names.size
        put(dictionary, taggedToken(kind.tag, id), text(name))
        transactionTokens = transactionTokens.updated(kind.ordinal, updated)
        id
      }

    private def name(kind: TokenKind, id: Int): String = transactionTokens(kind.ordinal).name(id)

    private def pending(column: String, key: Array[Byte]): Option[Option[Array[Byte]]] =
      if writable then changes.get(column).flatMap(_.get(new Key(key))) else None

    private def get(column: String, key: Array[Byte]): Option[Array[Byte]] =
      pending(column, key).getOrElse(Option(database.get(columns(column), readOptions, key)))

    private def get(column: String, key: String): Option[Array[Byte]] = get(column, text(key))

    // Record only changes to columns that already had pending writes before this statement.
    private var undo = Map.empty[String, mutable.TreeMap[Key, Option[Option[Array[Byte]]]]]

    private[pandadb] def atomicStatement[A](run: => A): A =
      val previousTokens = transactionTokens
      val previousRefs = blobReferences.toMap
      val previousBlobs = newBlobs.toSet
      undo = changes.keysIterator.map(_ -> mutable.TreeMap.empty[Key, Option[Option[Array[Byte]]]]).toMap
      var succeeded = false
      try
        val result = run
        succeeded = true
        result
      finally
        if !succeeded then
          changes.filterInPlace((column, _) => undo.contains(column))
          undo.foreach { (column, entries) =>
            val overlay = changes(column)
            entries.foreach {
              case (key, Some(previous)) => overlay.update(key, previous)
              case (key, None) => overlay.remove(key)
            }
          }
          transactionTokens = previousTokens
          blobReferences.clear()
          blobReferences ++= previousRefs
          newBlobs.clear()
          newBlobs ++= previousBlobs
          featureMemo.clear()
        undo = Map.empty

    private def change(column: String, bytes: Array[Byte], value: Option[Array[Byte]]): Unit =
      require(writable && !committed, "transaction is not writable")
      val overlay = changes.getOrElseUpdate(column, mutable.TreeMap.empty)
      val key = new Key(bytes)
      undo.get(column).foreach(_.getOrElseUpdate(key, overlay.get(key)))
      overlay.update(key, value)

    private def put(column: String, key: Array[Byte], value: Array[Byte]): Unit =
      change(column, key, Some(value))

    private def put(column: String, key: String, value: Array[Byte]): Unit = put(column, text(key), value)

    private def remove(column: String, key: Array[Byte]): Unit =
      change(column, key, None)

    private def remove(column: String, key: String): Unit = remove(column, text(key))

    private def visitSnapshot(column: String, prefix: Array[Byte])(visit: RocksIterator => Unit): Unit =
      Using.Manager { use =>
        val bound = upperBound(prefix).map(b => use(new Slice(b)))
        val options = use(new ReadOptions(readOptions))
        bound.foreach(options.setIterateUpperBound)
        val restricted = prefixSizes.get(column).exists(_ <= prefix.length)
        if restricted then options.setPrefixSameAsStart(true)
        else options.setTotalOrderSeek(true)
        val iterator = use(database.newIterator(columns(column), options))
        if prefix.isEmpty then iterator.seekToFirst() else iterator.seek(prefix)
        while iterator.isValid do
          visit(iterator)
          iterator.next()
        iterator.status()
      }.get

    private def scan[A](column: String, prefix: Array[Byte], includeValue: Boolean)
        (decode: (Array[Byte], Array[Byte]) => A): Vector[A] =
      changes.get(column) match
        case None =>
          val entries = Vector.newBuilder[A]
          visitSnapshot(column, prefix) { iterator =>
            entries += decode(iterator.key(), if includeValue then iterator.value() else Array.emptyByteArray)
          }
          entries.result()
        case Some(overlay) =>
          val entries = mutable.TreeMap.empty[Key, Array[Byte]]
          visitSnapshot(column, prefix) { iterator =>
            entries.put(new Key(iterator.key()), if includeValue then iterator.value() else Array.emptyByteArray)
          }
          overlay.iteratorFrom(new Key(prefix)).takeWhile((key, _) => startsWith(key.bytes, prefix)).foreach {
            case (key, Some(value)) => entries.put(key, value)
            case (key, None) => entries.remove(key)
          }
          entries.iterator.map((key, value) => decode(key.bytes, value)).toVector

    def propertyIndex(property: String, value: Any): Option[Array[Byte]] =
      if !indexedProperties(property) then None
      else value match
        case s: String if !UTF_8.newEncoder().canEncode(s) => None
        case _ => lookup(TokenKind.Property, property).flatMap(indexedValue(_, value))

    private def visitPropertyIndex(prefix: Array[Byte], labelName: Option[String])(visit: Long => Unit): Unit =
      val labelId = labelName.flatMap(lookup(TokenKind.Label, _))
      if labelName.isEmpty || labelId.isDefined then
        val labelKey = labelId.map(id => withId(label(id), 0L))
        val labels = columns("labels")
        visitSnapshot(propertyColumn, prefix) { iterator =>
          val key = iterator.key()
          val offset = key.length - entitySize
          val matchesLabel = labelKey.forall { lookup =>
            Array.copy(key, offset, lookup, taggedTokenSize, entitySize)
            database.get(labels, readOptions, lookup, Array.emptyByteArray) >= 0
          }
          if matchesLabel then visit(entityId(key, offset))
        }

    def indexedNodes(prefix: Array[Byte], label: Option[String]): Iterator[Node] =
      if changes.contains(propertyColumn) || changes.contains("labels") then
        val labelId = label.flatMap(lookup(TokenKind.Label, _))
        if label.nonEmpty && labelId.isEmpty then Iterator.empty
        else scan(propertyColumn, prefix, includeValue = false)((key, _) => entityId(key, key.length - entitySize))
          .iterator.filter(id => labelId.forall(token => get("labels", withId(StorageKeys.label(token), id)).nonEmpty))
          .flatMap(node)
      else
        val result = Vector.newBuilder[Node]
        visitPropertyIndex(prefix, label)(id => node(id).foreach(result += _))
        result.result().iterator

    def countProperty(
        labelName: Option[String], property: String, index: Option[Array[Byte]], exactIndexMatch: Boolean
    )(matches: Any => Boolean): Long =
      lookup(TokenKind.Property, property).fold(0L) { propertyId =>
        val key = attribute(0L, propertyId)
        val view = ByteBuffer.wrap(key)
        val column = columns(nodeProperties)
        var count = 0L
        def check(id: Long): Unit =
          view.putLong(0, id)
          if readAttribute(column, key).exists(matches) then count += 1L
        index match
          case Some(prefix) =>
            if exactIndexMatch then visitPropertyIndex(prefix, labelName)(_ => count += 1L)
            else visitPropertyIndex(prefix, labelName)(check)
          case None => labelName match
            case Some(value) => lookup(TokenKind.Label, value).foreach { id =>
              visitSnapshot("labels", label(id))(iterator => check(entityId(iterator.key(), taggedTokenSize)))
            }
            case None => visitSnapshot("nodes", Array.emptyByteArray)(iterator => check(entityId(iterator.key())))
        count
      }

    private def packProperty(value: Any): Any = value match
      case b: BlobRef => PackStream.Structure(0x42, Vector(b.id, b.mimeType, b.size.toLong))
      case item: TypedValue => PackStream.Structure(0x43, Vector(item.typeId, item.codecVersion.toLong,
        item.payload, item.original.map(packProperty).orNull))
      case other => other

    private def unpackProperty(value: Any): Any = value match
      case PackStream.Structure(0x42, Vector(id: String, mime: String, size: Long)) =>
        BlobRef(id, mime, size.toInt)
      case PackStream.Structure(0x43, Vector(id: String, version: Long, payload: Array[Byte], original)) =>
        val asset = Option(original).map(unpackProperty).map {
          case blob: BlobRef => blob
          case _ => throw IllegalStateException("invalid stored plugin BLOB reference")
        }
        TypedValue(id, version.toInt, payload, asset)
      case native: PackStream.Structure => NativeValues.decode(native)
      case list: Vector[?] => list.map(unpackProperty)
      case other => other

    private val scratch = Storage.attributeBuffer

    private def readAttribute(column: ColumnFamilyHandle, key: Array[Byte]): Option[Any] =
      if measureQueries then propertyReads += 1
      val buffer = scratch.get()
      val size = database.get(column, readOptions, key, buffer)
      if size < 0 then None
      else if size <= buffer.length then Some(unpackProperty(PackStream.decode(buffer, size)))
      else Option(database.get(column, readOptions, key)).map(raw => unpackProperty(PackStream.decode(raw)))

    private def readAttribute(column: String, entity: Long, property: String): Option[Any] =
      lookup(TokenKind.Property, property).flatMap { id =>
        val key = attribute(entity, id)
        pending(column, key).fold(readAttribute(columns(column), key))(_.map(raw => unpackProperty(PackStream.decode(raw))))
      }

    private final class DeferredProperties(column: String, id: Long) extends AbstractMap[String, Any]:
      private var complete: Option[Map[String, Any]] = None
      private var recent: Option[(String, Option[Any])] = None

      private def readAll(): Map[String, Any] =
        Tx.this.scan(column, entity(id), includeValue = true) { (key, raw) =>
          name(TokenKind.Property, tokenId(key, entitySize)) -> unpackProperty(PackStream.decode(raw))
        }.toMap

      private def materialize: Map[String, Any] =
        if writable then readAll()
        else complete.getOrElse {
          val properties = readAll()
          complete = Some(properties)
          recent = None
          properties
        }

      override def get(key: String): Option[Any] =
        if writable then readAttribute(column, id, key)
        else complete match
          case Some(properties) => properties.get(key)
          case None => recent match
            case Some((property, value)) if property == key => value
            case _ =>
              val value = readAttribute(column, id, key)
              recent = Some(key -> value)
              value

      override def iterator: Iterator[(String, Any)] = materialize.iterator
      override def removed(key: String): Map[String, Any] = materialize.removed(key)
      override def updated[V >: Any](key: String, value: V): Map[String, V] = materialize.updated(key, value)

    private def decodeNode(id: Long, raw: Array[Byte]): Node =
      val buffer = ByteBuffer.wrap(raw)
      require(raw.length % tokenSize == 0, "invalid node metadata")
      val labels = Vector.fill(raw.length / tokenSize)(name(TokenKind.Label, buffer.getInt()))
      Node(id, labels, new DeferredProperties(nodeProperties, id))

    private def edgeView(id: Long, from: Long, to: Long, kind: Int): Edge =
      Edge(id, from, to, name(TokenKind.Relationship, kind), new DeferredProperties(edgeProperties, id))

    private def decodeEdge(id: Long, raw: Array[Byte]): Edge =
      require(raw.length == 2 * entitySize + tokenSize, "invalid relationship metadata")
      val buffer = ByteBuffer.wrap(raw)
      edgeView(id, buffer.getLong(), buffer.getLong(), buffer.getInt())

    private def writeAttribute(column: String, entityId: Long, property: String, value: Any): Unit =
      if value == null then lookup(TokenKind.Property, property).foreach(id => remove(column, attribute(entityId, id)))
      else put(column, attribute(entityId, token(TokenKind.Property, property)), PackStream.encode(packProperty(value)))

    private def updateIndexedValue(id: Long, property: String, before: Option[Any], after: Option[Any]): Unit =
      if indexedProperties(property) then lookup(TokenKind.Property, property).foreach { propertyId =>
        val oldPrefix = before.flatMap(indexedValue(propertyId, _))
        val newPrefix = after.flatMap(indexedValue(propertyId, _))
        if !Arrays.equals(oldPrefix.orNull, newPrefix.orNull) then
          oldPrefix.foreach(prefix => remove(propertyColumn, withId(prefix, id)))
          newPrefix.foreach(prefix => put(propertyColumn, withId(prefix, id), Array.emptyByteArray))
      }

    private def updateBusinessId(id: Long, labels: Vector[Int], before: Option[Any], after: Option[Any]): Unit =
      if before != after then
        labels.foreach { labelId =>
          before.collect { case value: (String | Boolean) => value }
            .foreach(value => remove("labels", withId(businessId(labelId, value), id)))
          after.collect { case value: (String | Boolean) => value }
            .foreach(value => put("labels", withId(businessId(labelId, value), id), Array.emptyByteArray))
        }

    private def storeNode(node: Node): Unit =
      val labels = node.labels.map(token(TokenKind.Label, _))
      val metadata = ByteBuffer.allocate(labels.size * tokenSize)
      labels.foreach { id =>
        metadata.putInt(id)
        put("labels", withId(label(id), node.id), Array.emptyByteArray)
      }
      put("nodes", entity(node.id), metadata.array())
      updateBusinessId(node.id, labels, None, node.properties.get("id"))
      node.properties.foreach((key, value) => writeAttribute(nodeProperties, node.id, key, value))

    private def edgeKeys(edge: Edge, kind: Int): Vector[Array[Byte]] = Vector(
      withId(StorageKeys.adjacency(edge.from, true, Some(kind), Some(edge.to)), edge.id),
      withId(StorageKeys.adjacency(edge.to, false, Some(kind), Some(edge.from)), edge.id)
    )

    private def storeEdge(edge: Edge): Unit =
      val kind = token(TokenKind.Relationship, edge.kind)
      put("edges", entity(edge.id),
        ByteBuffer.allocate(2 * entitySize + tokenSize).putLong(edge.from).putLong(edge.to).putInt(kind).array())
      edgeKeys(edge, kind).foreach(put("adjacency", _, Array.emptyByteArray))
      edge.properties.foreach((key, value) => writeAttribute(edgeProperties, edge.id, key, value))

    private[Storage] def migrateNode(oldKey: Array[Byte], raw: Array[Byte]): Unit = PackStream.decode(raw) match
      case PackStream.Structure(0x4e, Vector(id: Long, labels: Vector[?], properties: Map[?, ?])) =>
        require(legacyId(oldKey) == id, "legacy node key and record disagree")
        val original = properties.asInstanceOf[Map[String, Any]]
        storeNode(Node(id, labels.asInstanceOf[Vector[String]], original.view.mapValues(unpackProperty).toMap))
        remove("nodes", oldKey)
      case _ => throw IllegalStateException("invalid legacy node")

    private[Storage] def migrateEdge(oldKey: Array[Byte], raw: Array[Byte]): Unit = PackStream.decode(raw) match
      case PackStream.Structure(0x52, Vector(id: Long, from: Long, to: Long, kind: String, properties: Map[?, ?])) =>
        require(legacyId(oldKey) == id, "legacy relationship key and record disagree")
        val original = properties.asInstanceOf[Map[String, Any]]
        storeEdge(Edge(id, from, to, kind, original.view.mapValues(unpackProperty).toMap))
        remove("edges", oldKey)
      case _ => throw IllegalStateException("invalid legacy relationship")

    private def allocateId(): Long =
      val id = nextId.incrementAndGet()
      put("default", "last-id", PackStream.encode(id))
      id

    def node(id: Long): Option[Node] =
      if measureQueries then
        nodeReads += 1
        nodeReadCalls += 1
      get("nodes", entity(id)).map(decodeNode(id, _))

    def nodesById(ids: Vector[Long]): Vector[Option[Node]] =
      if writable || ids.size < 2 then ids.map(node)
      else
        if measureQueries then
          nodeReads += ids.size
          nodeReadCalls += 1
        val handles = java.util.Collections.nCopies(ids.size, columns("nodes"))
        val values = database.multiGetAsList(readOptions, handles, ids.map(entity).asJava)
        ids.iterator.zip(values.asScala.iterator).map((id, raw) => Option(raw).map(decodeNode(id, _))).toVector
    def edge(id: Long): Option[Edge] = get("edges", entity(id)).map(decodeEdge(id, _))

    def nodes(labelName: Option[String], id: Option[Any] = None): Iterator[Node] = labelName match
      case Some(value) => lookup(TokenKind.Label, value).iterator.flatMap { labelId =>
        val prefix = id.collect {
          case value: (String | Boolean) => businessId(labelId, value)
        }.getOrElse(label(labelId))
        scan("labels", prefix, includeValue = false)((key, _) => entityId(key, key.length - entitySize))
          .iterator.flatMap(node)
      }
      case None => scan("nodes", Array.emptyByteArray, includeValue = true)((key, raw) => decodeNode(entityId(key), raw)).iterator

    def adjacency(node: Long, outgoing: Boolean, kind: Option[String], opposite: Option[Long] = None): Iterator[Edge] =
      val kindId = kind.flatMap(lookup(TokenKind.Relationship, _))
      if kind.isDefined && kindId.isEmpty then Iterator.empty
      else
        val prefix = StorageKeys.adjacency(node, outgoing, kindId, opposite.filter(_ => kindId.isDefined))
        scan("adjacency", prefix, includeValue = false) { (key, _) =>
          val neighbor = entityId(key, adjacencyTypeSize)
          val id = entityId(key, adjacencyTypeSize + entitySize)
          val relation = tokenId(key, adjacencyAnchorSize)
          if outgoing then edgeView(id, node, neighbor, relation)
          else edgeView(id, neighbor, node, relation)
        }.iterator

    def createNode(labels: Vector[String], properties: Map[String, Any]): Node =
      val result = Node(allocateId(), labels.distinct, storableProperties(properties))
      trackBlobs(Map.empty, result.properties)
      storeNode(result)
      result.properties.foreach((key, value) => updateIndexedValue(result.id, key, None, Some(value)))
      result

    def createEdge(from: Node, to: Node, kind: String, properties: Map[String, Any]): Edge =
      require(get("nodes", entity(from.id)).isDefined && get("nodes", entity(to.id)).isDefined,
        "relationship endpoints must exist")
      val result = Edge(allocateId(), from.id, to.id, kind, storableProperties(properties))
      trackBlobs(Map.empty, result.properties)
      storeEdge(result)
      result

    def changeLabels(id: Long, names: Vector[String], deleting: Boolean): Node =
      val current = node(id).getOrElse(throw IllegalArgumentException("node was deleted"))
      val labels = if deleting then current.labels.filterNot(names.contains) else (current.labels ++ names).distinct
      val removed = current.labels.diff(labels).map(token(TokenKind.Label, _))
      val added = labels.diff(current.labels).map(token(TokenKind.Label, _))
      if removed.nonEmpty || added.nonEmpty then
        val business = current.properties.get("id")
        updateBusinessId(id, removed, business, None)
        updateBusinessId(id, added, None, business)
        removed.foreach(t => remove("labels", withId(label(t), id)))
        added.foreach(t => put("labels", withId(label(t), id), Array.emptyByteArray))
        val metadata = ByteBuffer.allocate(labels.size * tokenSize)
        labels.foreach(name => metadata.putInt(token(TokenKind.Label, name)))
        put("nodes", entity(id), metadata.array())
      current.copy(labels = labels)

    def set(element: GraphElement, property: String, value: Any): GraphElement =
      val (column, current) = element match
        case existing: Node =>
          nodeProperties -> node(existing.id).getOrElse(throw IllegalArgumentException("node was deleted"))
        case existing: Edge =>
          require(!existing.derived, "derived relationships cannot be written")
          edgeProperties -> edge(existing.id).getOrElse(throw IllegalArgumentException("relationship was deleted"))
      val before = current.properties.get(property)
      val after = Option(value).map(storable)
      trackBlobs(before.map(property -> _).toMap, after.map(property -> _).toMap)
      writeAttribute(column, current.id, property, after.orNull)
      current match
        case n: Node =>
          updateIndexedValue(n.id, property, before, after)
          if property == "id" then updateBusinessId(n.id, n.labels.map(token(TokenKind.Label, _)), before, after)
        case _ => ()
      current

    def delete(element: GraphElement, detach: Boolean): Unit = element match
      case item: Node => node(item.id).foreach { current =>
        val edges = (adjacency(current.id, true, None) ++ adjacency(current.id, false, None)).toVector.distinctBy(_.id)
        if !detach && edges.nonEmpty then
          throw CypherFailure("ConstraintVerificationFailed", "runtime", "DeleteConnectedNode", "node has relationships; use DETACH DELETE")
        edges.foreach(delete(_, detach = false))
        val properties = current.properties.iterator.toMap
        trackBlobs(properties, Map.empty)
        properties.foreach { (key, value) =>
          updateIndexedValue(current.id, key, Some(value), None)
          writeAttribute(nodeProperties, current.id, key, null)
        }
        val labels = current.labels.map(token(TokenKind.Label, _))
        updateBusinessId(current.id, labels, properties.get("id"), None)
        labels.foreach(id => remove("labels", withId(label(id), current.id)))
        remove("nodes", entity(current.id))
      }
      case item: Edge =>
        require(!item.derived, "derived relationships cannot be deleted")
        edge(item.id).foreach { current =>
          val properties = current.properties.iterator.toMap
          trackBlobs(properties, Map.empty)
          properties.keysIterator.foreach(key => writeAttribute(edgeProperties, current.id, key, null))
          edgeKeys(current, token(TokenKind.Relationship, current.kind)).foreach(remove("adjacency", _))
          remove("edges", entity(current.id))
        }

    private def storableProperties(values: Map[String, Any]): Map[String, Any] =
      values.collect { case (key, value) if value != null => key -> storable(value) }

    private def storable(value: Any): Any = value match
      case loaded: BlobContent => putBlob(loaded.content, loaded.mimeType)
      case typed: TypedValue =>
        require(typed.payload.length <= maxBlobBytes, "plugin property exceeds configured size limit")
        val original = typed.original.map {
          case loaded: BlobContent => putBlob(loaded.content, loaded.mimeType)
          case ref: BlobRef => ref
          case _ => throw IllegalArgumentException("unexpected plugin BLOB handle")
        }
        typed.copy(payload = typed.payload.clone(), original = original)
      case scalar: (String | Boolean | Long | Double | BlobRef | Array[Byte] | NativeValues.Value) => scalar
      case list: Vector[?] =>
        if !list.forall {
          case _: (String | Boolean | Long | Double | NativeValues.Value) => true
          case _ => false
        } || list.map(_.getClass).distinct.size > 1 then
          throw CypherFailure("TypeError", "runtime", "InvalidPropertyType", "expected a homogeneous list of scalar properties")
        require(list.collect { case point: Point => point.crs }.distinct.size <= 1,
          "points in a property list must use the same CRS")
        list
      case _ => throw IllegalArgumentException("unsupported graph property value")

    private val chunkSize = 1024 * 1024

    private def putBlob(data: Array[Byte], mime: String): BlobRef =
      require(BlobValue.isMimeType(mime), "invalid BLOB MIME type")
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
      def refs(values: Map[String, Any]): Iterator[BlobRef] = values.valuesIterator.flatMap {
        case ref: BlobRef => Iterator.single(ref)
        case typed: TypedValue => typed.original.iterator.collect { case ref: BlobRef => ref }
        case _ => Iterator.empty
      }
      refs(previous).foreach { ref =>
        blobReferences.update(ref, blobReferences(ref) - 1L)
      }
      refs(current).foreach { ref =>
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
            entries.keysIterator.filter(key => startsWith(key.bytes, text(prefix))).toVector
              .foreach(key => remove("features", key.bytes))
          }
          // This iterator uses the latest view to include cached results written since the transaction snapshot.
          val options = new ReadOptions().setPrefixSameAsStart(true)
          val iterator = database.newIterator(columns("features"), options)
          try
            iterator.seek(text(prefix))
            var inside = iterator.isValid
            while inside do
              val key = new String(iterator.key(), UTF_8)
              if key.startsWith(prefix) then
                remove("features", key)
                iterator.next()
                inside = iterator.isValid
              else inside = false
            iterator.status()
          finally
            iterator.close()
            options.close()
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
      cached(ref, model)(compute).asInstanceOf[Vector[Vector[Double]]]

    def cached(ref: BlobRef, signature: String)(compute: => Any): Any =
      val key = s"${ref.id}/$signature"
      featureMemo.getOrElseUpdate(key, {
        val persisted = pending("features", text(key)).getOrElse(Option(database.get(columns("features"), text(key))))
        persisted match
          case Some(value) => PackStream.decode(value)
          case None =>
            val result = compute
            val encoded = PackStream.encode(result)
            if newBlobs(ref.id) then put("features", key, encoded)
            else featureWrites.synchronized {
              if database.get(columns("blobs"), text(referenceKey(ref))) != null then
                database.put(columns("features"), text(key), encoded)
            }
            result
      })

    def commit(): Unit =
      require(!closed && !committed, "transaction is closed")
      if changes.nonEmpty then featureWrites.synchronized {
        val buildStarted = if measureQueries then System.nanoTime() else 0L
        finalizeBlobs()
        val batch = new WriteBatch()
        val writeOptions = new WriteOptions().setSync(true)
        try
          changes.foreach { (column, entries) =>
            val handle = columns(column)
            entries.foreach {
              case (key, Some(value)) => batch.put(handle, key.bytes, value)
              case (key, None) => batch.delete(handle, key.bytes)
            }
          }
          if measureQueries then batchNanos += System.nanoTime() - buildStarted
          def write(): Unit =
            val started = if measureQueries then System.nanoTime() else 0L
            database.write(writeOptions, batch)
            if measureQueries then syncNanos += System.nanoTime() - started
          if transactionTokens eq initialTokens then write()
          else tokenLock.synchronized {
            write()
            tokens = transactionTokens
          }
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

private object Storage:
  val measureQueries: Boolean = java.lang.Boolean.getBoolean("pandadb.queryMetrics")
  // A thread can serve multiple transactions. Decode synchronously before reusing this buffer.
  val attributeBuffer: ThreadLocal[Array[Byte]] = ThreadLocal.withInitial(() => new Array[Byte](512))
