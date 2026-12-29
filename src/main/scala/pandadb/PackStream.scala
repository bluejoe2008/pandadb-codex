package pandadb

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, DataInputStream, DataOutputStream}
import java.nio.charset.StandardCharsets.UTF_8

private[pandadb] object PackStream:
  final case class Structure(tag: Int, fields: Vector[Any])

  def encode(value: Any): Array[Byte] =
    val bytes = new ByteArrayOutputStream()
    write(new DataOutputStream(bytes), value)
    bytes.toByteArray

  def decode(bytes: Array[Byte]): Any =
    val input = new DataInputStream(new ByteArrayInputStream(bytes))
    val value = read(input, 0)
    require(input.available() == 0, "trailing PackStream bytes")
    value

  private def writeSized(out: DataOutputStream, size: Int, tiny: Int, marker: Int): Unit =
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

  private def write(out: DataOutputStream, value: Any): Unit = value match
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
    case Structure(tag, fields) =>
      require(fields.size < 16, "too many structure fields")
      out.writeByte(0xb0 | fields.size)
      out.writeByte(tag)
      fields.foreach(write(out, _))
    case other => throw IllegalArgumentException(s"unsupported wire value: ${other.getClass.getSimpleName}")

  private def read(in: DataInputStream, depth: Int): Any =
    require(depth <= 64, "PackStream nesting limit exceeded")
    val tag = in.readUnsignedByte()
    def size(base: Int): Int =
      val count = tag - base match
        case 0 => in.readUnsignedByte()
        case 1 => in.readUnsignedShort()
        case 2 => in.readInt()
      require(count >= 0 && count <= in.available(), "invalid PackStream length")
      count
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
