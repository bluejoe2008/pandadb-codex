package pandadb.plugins.face

import java.nio.file.Files
import pandadb.spi.*
import scala.util.control.NonFatal

final class FaceMatchPlugin extends PluginProvider:
  override val id = "face_match"

  override def open(settings: PluginSettings): Plugin =
    require(settings.options.keySet.subsetOf(Set("python", "detector", "recognizer")), "unknown face_match plugin option")
    def pathOption(name: String, default: String): String = settings.options.getOrElse(name, default) match
      case value: String if value.nonEmpty => value
      case _ => throw IllegalArgumentException(s"face_match.$name must be a nonempty path")

    val python = pathOption("python", ".venv/bin/python")
    val detector = settings.resolve(pathOption("detector", "models/face_detection_yunet_2023mar.onnx"))
    val recognizer = settings.resolve(pathOption("recognizer", "models/face_recognition_sface_2021dec.onnx"))
    require(Files.isRegularFile(detector) && Files.isRegularFile(recognizer),
      "face_match models are missing. Run pandadb fetch-models before starting PandaDB.")
    val model = new OpenCvFaces(FaceConfig(
      if python.contains("/") then settings.resolve(python).toString else python, detector, recognizer))
    try model.prepare()
    catch
      case NonFatal(ex) =>
        model.close()
        throw ex
    new Plugin:
      override val relationships = Vector(new FaceMatchRule(model))
      override def close(): Unit = model.close()

final class FaceMatchRule(model: FaceModel) extends RelationshipProvider:
  override val id = "face_match"
  override val description = "比对照片中的人脸与目标参考照。参考照须包含一张可识别的人脸。"
  override val fromTypes = Set("media.image", "BLOB")
  override val toTypes = fromTypes

  override def bind(options: Map[String, Any]): (Any, Any, ValueContext) => Boolean =
    require(options.keySet == Set("threshold"), "face_match requires a threshold")
    val threshold = options("threshold") match
      case number: Number if number.doubleValue() >= 0 && number.doubleValue() <= 1 => number.doubleValue()
      case _ => throw IllegalArgumentException("face_match threshold must be between 0 and 1")

    (left, right, context) =>
      def original(value: Any): Option[BinaryAsset] = value match
        case image: TypedValue => image.original
        case blob: BinaryAsset if blob.mimeType.startsWith("image/") => Some(blob)
        case _ => None
      (original(left), original(right)) match
        case (Some(photo), Some(portrait)) =>
          val signature = "face_match/" + model.version
          val candidates = context.features(photo, signature)(model.extract(context.read(photo)))
          val references = context.features(portrait, signature)(model.extract(context.read(portrait)))
          references match
            case Vector(reference) =>
              candidates.exists { vector =>
                vector.size == reference.size &&
                  vector.iterator.zip(reference).map((a, b) => a * b).sum >= threshold
              }
            case _ => false
        case _ => false
