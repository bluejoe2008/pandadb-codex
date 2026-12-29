package pandadb

import java.io.{BufferedInputStream, BufferedOutputStream, DataInputStream, DataOutputStream, IOException}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import scala.util.Using

private[pandadb] trait FaceModel extends AutoCloseable:
  def version: String
  def extract(image: Array[Byte]): Vector[Vector[Double]]
  override def close(): Unit = ()

private[pandadb] final class OpenCvFaces(config: FaceConfig) extends FaceModel:
  private val code = Using.resource(getClass.getResourceAsStream("/face_worker.py"))(_.readAllBytes())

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

private[pandadb] final class DerivedRelations(rules: Vector[RelationRule], model: Option[FaceModel]):
  private val byName = rules.map(rule => rule.name -> rule).toMap
  def rule(name: String): Option[RelationRule] = byName.get(name)
  def all: Vector[RelationRule] = rules

  def matches(tx: Storage#Tx, rule: RelationRule, from: Node, to: Node): Boolean =
    if !from.labels.contains(rule.from.label) || !to.labels.contains(rule.to.label) then false
    else
      (from.properties.get(rule.from.property), to.properties.get(rule.to.property)) match
        case (Some(photo: BlobRef), Some(portrait: BlobRef))
            if photo.mimeType.startsWith("image/") && portrait.mimeType.startsWith("image/") =>
          val extractor = model.getOrElse(throw IllegalStateException("missing face model"))
          val faces = tx.features(photo, extractor.version)(extractor.extract(tx.blob(photo)))
          faces.nonEmpty && {
            val references = tx.features(portrait, extractor.version)(extractor.extract(tx.blob(portrait)))
            references match
              case Vector(reference) =>
                faces.exists { vector =>
                  vector.size == reference.size &&
                    vector.iterator.zip(reference).map((left, right) => left * right).sum >= rule.threshold
                }
              case _ => false
          }
        case _ => false
