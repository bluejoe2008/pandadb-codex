package pandadb.plugins.face

import java.io.{BufferedInputStream, BufferedOutputStream, DataInputStream, DataOutputStream, IOException}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.{Callable, Executors, TimeUnit}
import scala.util.Using

trait FaceModel extends AutoCloseable:
  def version: String
  def extract(image: Array[Byte]): Vector[Vector[Double]]
  override def close(): Unit = ()

private final class OpenCvFaces(config: FaceConfig) extends FaceModel:
  private val code = Using.resource(getClass.getResourceAsStream("/pandadb-face-worker.py"))(_.readAllBytes())

  private def digest(d: MessageDigest, path: Path): Unit =
    Using.resource(Files.newInputStream(path)) { file =>
      val buffer = new Array[Byte](64 * 1024)
      Iterator.continually(file.read(buffer)).takeWhile(_ != -1).foreach(d.update(buffer, 0, _))
    }

  override val version: String =
    val hash = MessageDigest.getInstance("SHA-256")
    hash.update(code)
    digest(hash, config.detector)
    digest(hash, config.recognizer)
    HexFormat.of().formatHex(hash.digest())

  private var worker: Option[Process] = None
  private var input: DataInputStream = scala.compiletime.uninitialized
  private var output: DataOutputStream = scala.compiletime.uninitialized

  private def start(): Unit =
    val builder = new ProcessBuilder(
      config.python, "-u", "-c", new String(code, UTF_8), config.detector.toString, config.recognizer.toString
    ).redirectError(ProcessBuilder.Redirect.INHERIT)
    builder.environment().put("OPENCV_IO_MAX_IMAGE_PIXELS", "24000000")
    val process = builder.start()
    worker = Some(process)
    input = new DataInputStream(new BufferedInputStream(process.getInputStream))
    output = new DataOutputStream(new BufferedOutputStream(process.getOutputStream))

    val startup = Executors.newSingleThreadExecutor()
    try
      val ready = startup.submit(new Callable[Int]:
        override def call(): Int = input.readInt()
      ).get(20, TimeUnit.SECONDS)
      require(ready == 0x50444246, "face_match worker did not load its models")
    catch
      case ex: Exception =>
        close()
        throw IllegalStateException("face_match could not load the configured OpenCV models", ex)
    finally startup.shutdownNow()

  def prepare(): Unit = synchronized {
    if worker.isEmpty then start()
  }

  override def extract(image: Array[Byte]): Vector[Vector[Double]] = synchronized {
    require(image.nonEmpty, "empty image")
    if worker.isEmpty then start()
    try
      output.writeInt(image.length)
      output.write(image)
      output.flush()
      val faces = input.readInt()
      if faces < 0 then throw IllegalArgumentException("could not decode or process an image")
      require(faces <= 2048, "invalid face worker result")
      Vector.fill(faces) {
        val size = input.readInt()
        require(size > 0 && size <= 4096, "invalid face descriptor size")
        Vector.fill(size)(input.readFloat().toDouble)
      }
    catch
      case ex: IOException =>
        close()
        throw IllegalStateException("face model worker stopped", ex)
  }

  override def close(): Unit = synchronized {
    worker.foreach { process =>
      process.destroy()
      if !process.waitFor(2, TimeUnit.SECONDS) then process.destroyForcibly()
    }
    worker = None
  }

private final case class FaceConfig(python: String, detector: Path, recognizer: Path)
