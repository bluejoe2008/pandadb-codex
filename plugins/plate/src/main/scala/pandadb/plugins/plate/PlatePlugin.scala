package pandadb.plugins.plate

import java.io.{DataInputStream, DataOutputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.{Callable, Executors, TimeUnit}
import pandadb.spi.*
import scala.util.Using

final class PlatePlugin extends PluginProvider:
  override val id = "plate_recognition"
  override def open(settings: PluginSettings): Plugin =
    require(settings.options.keySet.subsetOf(Set("python", "home")), "unknown plate_recognition setting")
    def path(key: String, default: String) = settings.options.getOrElse(key, default) match
      case s: String if s.nonEmpty => settings.resolve(s).toString
      case _ => throw IllegalArgumentException(s"plate_recognition.$key must be a path")
    val code = Using.resource(getClass.getResourceAsStream("/plate.py"))(_.readAllBytes())
    val builder = new ProcessBuilder(path("python", "models/plate/venv/bin/python"), "-I", "-u", "-c", new String(code, UTF_8))
      .redirectError(ProcessBuilder.Redirect.INHERIT)
    builder.environment().put("HOME", path("home", "models/plate"))
    builder.environment().put("OPENCV_IO_MAX_IMAGE_PIXELS", "24000000")
    val worker = new PlateWorker(builder.start(), code)
    try
      worker.start()
      worker
    catch
      case ex: Exception =>
        worker.close()
        throw IllegalStateException("plate_recognition failed to load its local runtime or models", ex)

private final class PlateWorker(process: Process, code: Array[Byte]) extends Plugin with PropertyExtractor:
  private val in = new DataInputStream(process.getInputStream)
  private val out = new DataOutputStream(process.getOutputStream)
  private val executor = Executors.newSingleThreadExecutor()
  private var revision = ""
  override val id = "plate_recognition"
  override val description = "识别照片中的中国车牌，按检测顺序返回去重后的号码列表。"
  override val sourceTypes = Set("media.image", "BLOB")
  override def version = revision
  override def extractors = Vector(this)

  private def timed[A](f: => A): A = synchronized {
    require(process.isAlive, "plate_recognition worker is unavailable")
    try executor.submit(new Callable[A]:
      override def call(): A = f
    ).get(45, TimeUnit.SECONDS)
    catch
      case ex: Exception =>
        close()
        throw IllegalStateException("plate_recognition worker failed or timed out", ex)
  }

  def start(): Unit =
    val fingerprint = timed {
      val bytes = new Array[Byte](32)
      in.readFully(bytes)
      bytes
    }
    revision = "v1/" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(code ++ fingerprint))

  override def bind(options: Map[String, Any]): (Any, ValueContext) => Any =
    require(options.keySet.subsetOf(Set("threshold")), "unknown plate_recognition option")
    val threshold = options.getOrElse("threshold", 0.8) match
      case n: Number => n.doubleValue()
      case _ => throw IllegalArgumentException("threshold must be numeric")
    require(threshold >= 0 && threshold <= 1, "threshold must be between 0 and 1")
    (value, context) =>
      val asset = value match
        case t: TypedValue => t.original
        case a: BinaryAsset if a.mimeType.startsWith("image/") => Some(a)
        case _ => None
      asset.map { a =>
        val bytes = context.read(a)
        val results = timed {
          out.writeInt(bytes.length)
          out.write(bytes)
          out.flush()
          val count = in.readInt()
          require(count >= -1 && count <= 2048, "invalid OCR response")
          if count < 0 then None else Some(Vector.fill(count) {
            val score = in.readDouble()
            val text = new Array[Byte](in.readUnsignedShort())
            in.readFully(text)
            new String(text, UTF_8) -> score
          })
        }
        results.getOrElse(throw IllegalArgumentException("could not decode or recognize plate image"))
          .collect { case (text, score) if score >= threshold && text.nonEmpty => text }.distinct
      }.orNull

  override def close(): Unit =
    process.destroyForcibly()
    executor.shutdownNow()
    process.waitFor(2, TimeUnit.SECONDS)
