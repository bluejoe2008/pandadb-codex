package pandadb

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.{US_ASCII, UTF_8}
import java.util.{Arrays, Base64}

private[pandadb] object StorageKeys:
  val entitySize = java.lang.Long.BYTES
  val tokenSize = java.lang.Integer.BYTES
  val propertySize = entitySize + tokenSize
  val taggedTokenSize = 1 + tokenSize
  val adjacencyAnchorSize = 1 + entitySize
  val adjacencyTypeSize = adjacencyAnchorSize + tokenSize
  val adjacencySize = adjacencyTypeSize + 2 * entitySize
  private val base64 = Base64.getUrlEncoder.withoutPadding()

  def text(value: String): Array[Byte] = value.getBytes(UTF_8)

  final class Key(val bytes: Array[Byte])
  given Ordering[Key] with
    override def compare(a: Key, b: Key): Int = Arrays.compareUnsigned(a.bytes, b.bytes)

  def upperBound(prefix: Array[Byte]): Option[Array[Byte]] =
    var last = prefix.length - 1
    while last >= 0 && prefix(last) == -1 do last -= 1
    Option.when(last >= 0) {
      val bound = Arrays.copyOf(prefix, last + 1)
      bound(last) = (bound(last) + 1).toByte
      bound
    }

  def startsWith(key: Array[Byte], prefix: Array[Byte]): Boolean =
    key.length >= prefix.length &&
      Arrays.equals(key, 0, prefix.length, prefix, 0, prefix.length)

  def entity(id: Long): Array[Byte] = ByteBuffer.allocate(entitySize).putLong(id).array()

  def entityId(key: Array[Byte], offset: Int = 0): Long = ByteBuffer.wrap(key).getLong(offset)

  def tokenId(key: Array[Byte], offset: Int): Int = ByteBuffer.wrap(key).getInt(offset)

  def attribute(entityId: Long, propertyId: Int): Array[Byte] =
    ByteBuffer.allocate(propertySize).putLong(entityId).putInt(propertyId).array()

  def taggedToken(tag: Byte, token: Int): Array[Byte] =
    ByteBuffer.allocate(taggedTokenSize).put(tag).putInt(token).array()

  def withId(prefix: Array[Byte], id: Long): Array[Byte] =
    val result = Arrays.copyOf(prefix, prefix.length + entitySize)
    ByteBuffer.wrap(result).putLong(prefix.length, id)
    result

  def label(labelId: Int): Array[Byte] = taggedToken('l'.toByte, labelId)

  def businessId(labelId: Int, value: Any): Array[Byte] =
    val encoded = base64.encode(PackStream.encode(value))
    ByteBuffer.allocate(taggedTokenSize + encoded.length + 1)
      .put('i'.toByte).putInt(labelId).put(encoded).put('/'.toByte).array()

  def indexedValue(property: Int, value: Any): Option[Array[Byte]] = value match
    case s: String =>
      val encoded = base64.encode(s.getBytes(UTF_8))
      Some(ByteBuffer.allocate(taggedTokenSize + 2 + encoded.length)
        .put('p'.toByte).putInt(property).put('s'.toByte).put(encoded).put('/'.toByte).array())
    case b: Boolean =>
      Some(ByteBuffer.allocate(taggedTokenSize + 1).put('p'.toByte).putInt(property)
        .put((if b then 't' else 'f').toByte).array())
    case n: Number =>
      // Mixed numeric comparisons use doubles. Large integer lookups recheck the original value.
      val value = n.doubleValue()
      val normalized = if value == 0.0 then 0.0 else value
      Some(ByteBuffer.allocate(taggedTokenSize + 1 + entitySize).put('p'.toByte).putInt(property)
        .put('n'.toByte).putLong(java.lang.Double.doubleToLongBits(normalized)).array())
    case _ => None

  def adjacency(anchor: Long, outgoing: Boolean, kind: Option[Int], opposite: Option[Long]): Array[Byte] =
    val size = adjacencyAnchorSize + kind.size * tokenSize + opposite.size * entitySize
    val buffer = ByteBuffer.allocate(size).put((if outgoing then 'o' else 'i').toByte).putLong(anchor)
    kind.foreach(buffer.putInt)
    opposite.foreach(buffer.putLong)
    buffer.array()

  def legacyId(key: Array[Byte]): Long = java.lang.Long.parseUnsignedLong(new String(key, US_ASCII), 16)
