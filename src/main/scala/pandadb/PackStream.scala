package pandadb

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, DataInputStream, DataOutput, DataOutputStream}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8

private[pandadb] object PackStream:
  final case class Structure(tag: Int, fields: Vector[Any])

  def encode(value: Any): Array[Byte] =
    val bytes = new ByteArrayOutputStream()
    encodeTo(new DataOutputStream(bytes), value)
    bytes.toByteArray

  def encodeTo(out: DataOutput, value: Any): Unit = write(out, value)

  def decode(bytes: Array[Byte]): Any =
    readComplete(inputAt(bytes, 0), 0)

  def decode(bytes: Array[Byte], length: Int): Any =
    require(length > 0 && length <= bytes.length, "invalid PackStream value length")
    val tag = bytes(0) & 255
    if length == 1 && (tag < 0x80 || tag >= 0xf0) then bytes(0).toLong
    else if length == 1 && (tag == 0xc2 || tag == 0xc3) then tag == 0xc3
    else if length == 2 && tag == 0xc8 then bytes(1).toLong
    else if length == 3 && tag == 0xc9 then ByteBuffer.wrap(bytes).getShort(1).toLong
    else if length == 5 && tag == 0xca then ByteBuffer.wrap(bytes).getInt(1).toLong
    else if length == 9 && tag == 0xcb then ByteBuffer.wrap(bytes).getLong(1)
    else if length == 9 && tag == 0xc1 then ByteBuffer.wrap(bytes).getDouble(1)
    else readComplete(new DataInputStream(new ByteArrayInputStream(bytes, 0, length)), 0)

  def storedNodeHeader(bytes: Array[Byte]): (Long, Vector[String], Int) =
    val input = inputAt(bytes, 0)
    require(input.readUnsignedByte() == 0xb3 && input.readUnsignedByte() == 0x4e, "invalid stored node")
    (read(input, 1), read(input, 1)) match
      case (id: Long, labels: Vector[?]) => (id, labels.asInstanceOf[Vector[String]], bytes.length - input.available())
      case _ => throw IllegalArgumentException("invalid stored node header")

  def storedProperties(bytes: Array[Byte], offset: Int): Map[String, Any] =
    readComplete(inputAt(bytes, offset), 1) match
      case properties: Map[?, ?] => properties.asInstanceOf[Map[String, Any]]
      case _ => throw IllegalArgumentException("invalid stored properties")

  def storedProperty(bytes: Array[Byte], key: String): Option[Any] =
    val input = inputAt(bytes, 0)
    require(input.readUnsignedByte() == 0xb3 && input.readUnsignedByte() == 0x4e, "invalid stored node")
    skip(input, 1)
    skip(input, 1)
    readStoredProperty(input, key)

  def storedProperty(bytes: Array[Byte], offset: Int, key: String): Option[Any] =
    readStoredProperty(inputAt(bytes, offset), key)

  private def readStoredProperty(input: DataInputStream, key: String): Option[Any] =
    val marker = input.readUnsignedByte()
    val count = if marker >= 0xa0 && marker <= 0xaf then marker & 15 else readSize(input, marker, 0xd8)
    require(count <= input.available() / 2, "truncated PackStream map")
    var entry = 0
    while entry < count do
      read(input, 2) match
        case name: String if name == key => return Some(read(input, 2))
        case _: String => skip(input, 2)
        case _ => throw IllegalArgumentException("PackStream map keys must be strings")
      entry += 1
    require(input.available() == 0, "trailing PackStream bytes")
    None

  private def inputAt(bytes: Array[Byte], offset: Int): DataInputStream =
    new DataInputStream(new ByteArrayInputStream(bytes, offset, bytes.length - offset))

  private def readComplete(input: DataInputStream, depth: Int): Any =
    val value = read(input, depth)
    require(input.available() == 0, "trailing PackStream bytes")
    value

  private def readSize(input: DataInputStream, marker: Int, base: Int): Int =
    val count = marker - base match
      case 0 => input.readUnsignedByte()
      case 1 => input.readUnsignedShort()
      case 2 => input.readInt()
      case _ => throw IllegalArgumentException(f"unsupported PackStream marker 0x$marker%02x")
    require(count >= 0 && count <= input.available(), "invalid PackStream length")
    count

  private def skip(input: DataInputStream, depth: Int): Unit =
    require(depth <= 64, "PackStream nesting limit exceeded")
    val marker = input.readUnsignedByte()
    def children(count: Int): Unit =
      require(count <= input.available(), "truncated PackStream container")
      var child = 0
      while child < count do
        skip(input, depth + 1)
        child += 1

    if marker <= 0x7f || marker >= 0xf0 then ()
    else if marker <= 0x8f then input.skipNBytes(marker & 15)
    else if marker <= 0x9f then children(marker & 15)
    else if marker <= 0xaf then children(2 * (marker & 15))
    else if marker <= 0xbf then
      input.readUnsignedByte()
      children(marker & 15)
    else marker match
      case 0xc0 | 0xc2 | 0xc3 => ()
      case 0xc1 | 0xcb => input.skipNBytes(8)
      case 0xc8 => input.skipNBytes(1)
      case 0xc9 => input.skipNBytes(2)
      case 0xca => input.skipNBytes(4)
      case 0xcc | 0xcd | 0xce => input.skipNBytes(readSize(input, marker, 0xcc))
      case 0xd0 | 0xd1 | 0xd2 => input.skipNBytes(readSize(input, marker, 0xd0))
      case 0xd4 | 0xd5 | 0xd6 => children(readSize(input, marker, 0xd4))
      case 0xd8 | 0xd9 | 0xda =>
        val count = readSize(input, marker, 0xd8)
        require(count <= input.available() / 2, "truncated PackStream map")
        children(2 * count)
      case _ => throw IllegalArgumentException(f"unsupported PackStream marker 0x$marker%02x")

  private def writeSized(out: DataOutput, size: Int, tiny: Int, marker: Int): Unit =
    if tiny != 0 && size < 16 then out.writeByte(tiny | size)
    else if size <= 255 then
      out.writeByte(marker)
      out.writeByte(size)
    else if size <= 65535 then
      out.writeByte(marker + 1)
      out.writeShort(size)
    else
      out.writeByte(marker + 2)
      out.writeInt(size)

  private def write(out: DataOutput, value: Any): Unit = value match
    case null => out.writeByte(0xc0)
    case b: Boolean => out.writeByte(if b then 0xc3 else 0xc2)
    case i: Int => write(out, i.toLong)
    case i: Long =>
      if i >= -16 && i < 128 then out.writeByte(i.toInt)
      else if i >= Byte.MinValue && i <= Byte.MaxValue then
        out.writeByte(0xc8)
        out.writeByte(i.toInt)
      else if i >= Short.MinValue && i <= Short.MaxValue then
        out.writeByte(0xc9)
        out.writeShort(i.toInt)
      else if i >= Int.MinValue && i <= Int.MaxValue then
        out.writeByte(0xca)
        out.writeInt(i.toInt)
      else
        out.writeByte(0xcb)
        out.writeLong(i)
    case f: Float => write(out, f.toDouble)
    case f: Double =>
      out.writeByte(0xc1)
      out.writeDouble(f)
    case bytes: Array[Byte] =>
      writeSized(out, bytes.length, 0, 0xcc)
      out.write(bytes)
    case s: String =>
      val bytes = s.getBytes(UTF_8)
      writeSized(out, bytes.length, 0x80, 0xd0)
      out.write(bytes)
    case m: Map[?, ?] =>
      writeSized(out, m.size, 0xa0, 0xd8)
      m.foreach { (key, item) =>
        write(out, key)
        write(out, item)
      }
    case s: Seq[?] =>
      writeSized(out, s.size, 0x90, 0xd4)
      s.foreach(write(out, _))
    case native: NativeValues.Value => write(out, NativeValues.encode(native))
    case Structure(tag, fields) =>
      require(fields.size < 16, "too many structure fields")
      out.writeByte(0xb0 | fields.size)
      out.writeByte(tag)
      fields.foreach(write(out, _))
    case other => throw IllegalArgumentException(s"unsupported wire value: ${other.getClass.getSimpleName}")

  private def read(in: DataInputStream, depth: Int): Any =
    require(depth <= 64, "PackStream nesting limit exceeded")
    val tag = in.readUnsignedByte()
    def size(base: Int): Int = readSize(in, tag, base)
    def data(count: Int): Array[Byte] =
      require(count >= 0 && count <= in.available(), "truncated PackStream value")
      val bytes = new Array[Byte](count)
      in.readFully(bytes)
      bytes
    def list(count: Int): Vector[Any] =
      require(count <= in.available(), "truncated PackStream list")
      Vector.fill(count)(read(in, depth + 1))
    def map(count: Int): Map[String, Any] =
      require(count <= in.available() / 2, "truncated PackStream map")
      var entries = Map.empty[String, Any]
      for _ <- 0 until count do
        val key = read(in, depth + 1) match
          case key: String => key
          case _ => throw IllegalArgumentException("PackStream map keys must be strings")
        require(!entries.contains(key), "duplicate PackStream map key")
        entries = entries.updated(key, read(in, depth + 1))
      entries

    if tag <= 0x7f then tag.toLong
    else if tag >= 0xf0 then tag.toByte.toLong
    else if tag <= 0x8f then new String(data(tag & 15), UTF_8)
    else if tag <= 0x9f then list(tag & 15)
    else if tag <= 0xaf then map(tag & 15)
    else if tag <= 0xbf then
      val signature = in.readUnsignedByte()
      Structure(signature, list(tag & 15))
    else tag match
      case 0xc0 => null
      case 0xc1 => in.readDouble()
      case 0xc2 => false
      case 0xc3 => true
      case 0xc8 => in.readByte().toLong
      case 0xc9 => in.readShort().toLong
      case 0xca => in.readInt().toLong
      case 0xcb => in.readLong()
      case 0xcc | 0xcd | 0xce => data(size(0xcc))
      case 0xd0 | 0xd1 | 0xd2 => new String(data(size(0xd0)), UTF_8)
      case 0xd4 | 0xd5 | 0xd6 => list(size(0xd4))
      case 0xd8 | 0xd9 | 0xda => map(size(0xd8))
      case _ => throw IllegalArgumentException(f"unsupported PackStream marker 0x$tag%02x")
