package pandadb

import io.netty.buffer.{ByteBufOutputStream, PooledByteBufAllocator}
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.util.Arrays

/** Sends large records in Bolt chunks without materializing an intermediate JVM byte array. */
private[pandadb] final class BoltRecordWriter(channel: SocketChannel):
  private val maximumChunk = 65535
  private var headerBytes = ByteBuffer.allocateDirect(0)
  private var headers = Array.empty[ByteBuffer]
  private var pieces = Array.empty[ByteBuffer]

  def send(message: PackStream.Structure, binarySize: Int): Unit =
    val payload = PooledByteBufAllocator.DEFAULT.directBuffer(binarySize)
    try
      PackStream.encodeTo(new ByteBufOutputStream(payload), message)
      val length = payload.readableBytes()
      val chunks = (length - 1) / maximumChunk + 1
      if headers.length < chunks + 1 then
        headerBytes = ByteBuffer.allocateDirect((chunks + 1) * 2)
        headers = Array.tabulate(chunks + 1)(i => headerBytes.slice(2 * i, 2))
        pieces = new Array[ByteBuffer](2 * chunks + 1)
      val used = chunks * 2 + 1
      try
        var offset = 0
        var chunk = 0
        while offset < length do
          val size = Math.min(maximumChunk, length - offset)
          headerBytes.putShort(chunk * 2, size.toShort)
          pieces(chunk * 2) = headers(chunk).rewind()
          pieces(chunk * 2 + 1) = payload.nioBuffer(offset, size)
          offset += size
          chunk += 1
        headerBytes.putShort(chunk * 2, 0.toShort)
        pieces(chunk * 2) = headers(chunk).rewind()
        var first = 0
        while first < used do
          channel.write(pieces, first, Math.min(128, used - first))
          while first < used && !pieces(first).hasRemaining do first += 1
      finally Arrays.fill(pieces.asInstanceOf[Array[Object]], 0, used, null)
    finally payload.release()

private[pandadb] object BoltRecordWriter:
  private val threshold = 256 * 1024

  def largeBinarySize(value: Any): Int = value match
    case bytes: Array[Byte] if bytes.length >= threshold => bytes.length
    case PackStream.Structure(_, fields) => firstLargeBinary(fields.iterator)
    case fields: Map[?, ?] => firstLargeBinary(fields.valuesIterator)
    case fields: Seq[?] => firstLargeBinary(fields.iterator)
    case _ => 0

  private def firstLargeBinary(values: Iterator[Any]): Int =
    values.map(largeBinarySize).find(_ != 0).getOrElse(0)
