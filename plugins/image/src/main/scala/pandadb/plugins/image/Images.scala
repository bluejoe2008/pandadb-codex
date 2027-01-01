package pandadb.plugins.image

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.util.Locale
import java.util.HexFormat
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import pandadb.spi.*
import scala.util.Using

final class ImagePlugin extends PluginProvider:
  override val id = "image"
  override def open(settings: PluginSettings): Plugin =
    require(settings.options.keySet.subsetOf(Set("threshold")), "unknown image plugin option")
    val threshold = settings.options.get("threshold").fold(0.94) {
      case n: Number => n.doubleValue()
      case _ => throw IllegalArgumentException("image.threshold must be a number")
    }
    require(threshold.isFinite && threshold >= 0 && threshold <= 1, "image.threshold must be between 0 and 1")
    new Plugin:
      override val propertyTypes = Vector(new ImageType(threshold))

private final class ImageType(threshold: Double) extends PropertyType:
  override val id = "media.image"
  override val name = "IMAGE"
  override val description = "JPEG 或 PNG 图像。原始字节由数据库保存，支持预览及整图视觉匹配。"
  override val codecVersion = 1
  private val signature = "image/rgb-thumbnail-16-v1"
  // A 16 × 16 PNG embedded in the examples so they work without file or URL imports.
  private val exampleBytes = HexFormat.of().parseHex("89504e470d0a1a0a0000000d4948445200000010000000100802000000909168360000004e4944415478da" +
    "63508dcb25093190a4da7b7a1d0349aab16bf8b2cf0f1921abc6a2014d3504c155a36bc0aa1a4d0f0331aa91f50c2f0d2487122476488807b" +
    "8101ed5080d68a278100349aa810800ec8774e0dd618ab20000000049454e44ae426082")

  override val constructors = Vector(
    PropertyConstructor("load", Vector(Vector("STRING")), "'photo.jpg'",
      (args, context) => fromAsset(context.importBlob(args.head.asInstanceOf[String]), context),
      examplePrerequisite = Some("将 photo.jpg 放入服务器配置的 BLOB 导入目录后运行。")),
    PropertyConstructor("bytes", Vector(Vector("BYTES")), "$data",
      (args, context) => construct(args.head.asInstanceOf[Array[Byte]], context),
      exampleParameters = Map("data" -> exampleBytes)),
    PropertyConstructor("fromBlob", Vector(Vector("BLOB")), "BLOB.bytes('image/png', $data)",
      (args, context) => fromAsset(args.head.asInstanceOf[BinaryAsset], context),
      exampleParameters = Map("data" -> exampleBytes))
  )

  private def inspect[A](bytes: Array[Byte])(read: (javax.imageio.ImageReader, String, Int, Int) => A): A =
    Using.resource(new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) { input =>
      val readers = ImageIO.getImageReaders(input)
      require(readers.hasNext, "unsupported or invalid image")
      val reader = readers.next()
      try
        val mime = reader.getFormatName.toUpperCase(Locale.ROOT) match
          case "JPEG" | "JPG" => "image/jpeg"
          case "PNG" => "image/png"
          case _ => throw IllegalArgumentException("IMAGE accepts JPEG and PNG")
        reader.setInput(input, true, true)
        val width = reader.getWidth(0)
        val height = reader.getHeight(0)
        require(width > 0 && height > 0 && width.toLong * height <= 24_000_000,
          "IMAGE dimensions exceed the 24 megapixel limit")
        read(reader, mime, width, height)
      catch
        case ex: java.io.IOException => throw IllegalArgumentException("invalid image", ex)
      finally reader.dispose()
    }

  private def sampled(reader: javax.imageio.ImageReader, width: Int, height: Int): BufferedImage =
    val params = reader.getDefaultReadParam
    params.setSourceSubsampling(math.max(1, width / 64), math.max(1, height / 64), 0, 0)
    reader.read(0, params)

  private def fromAsset(source: BinaryAsset, context: ValueContext): TypedValue =
    construct(context.read(source), context, Some(source))

  private def construct(bytes: Array[Byte], context: ValueContext, source: Option[BinaryAsset] = None): TypedValue =
    inspect(bytes) { (reader, mime, width, height) =>
      sampled(reader, width, height).flush()
      val original = source.filter(_.mimeType == mime).getOrElse(context.blob(bytes, mime))
      val payload = ByteBuffer.allocate(8).putInt(width).putInt(height).array()
      TypedValue(id, codecVersion, payload, Some(original))
    }

  override def preview(value: TypedValue): Map[String, Any] =
    val dimensions = ByteBuffer.wrap(value.payload)
    val width = dimensions.getInt().toLong
    val height = dimensions.getInt().toLong
    Map("width" -> width, "height" -> height, "summary" -> s"$width × $height")

  private def vector(asset: BinaryAsset, context: ValueContext): Vector[Double] =
    context.features(asset, signature) {
      Vector(inspect(context.read(asset)) { (reader, _, width, height) =>
        val original = sampled(reader, width, height)
        val thumb = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB)
        val painter = thumb.createGraphics()
        try
          painter.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
          painter.drawImage(original, 0, 0, 16, 16, null)
        finally
          painter.dispose()
          original.flush()
        val values = thumb.getRGB(0, 0, 16, 16, null, 0, 16).iterator.flatMap { rgb =>
          val channels = Vector((rgb >>> 16) & 255, (rgb >>> 8) & 255, rgb & 255)
          channels.iterator.flatMap(channel => Iterator(channel / 255d, (255 - channel) / 255d))
        }.toVector
        thumb.flush()
        val norm = math.sqrt(values.iterator.map(channel => channel * channel).sum)
        values.map(_ / norm)
      })
    }.head

  override def prepareMatch(pattern: Any, context: ValueContext): TypedValue => Boolean =
    val reference = pattern match
      case image: TypedValue if image.typeId == id && image.codecVersion == codecVersion => vector(image.original.get, context)
      case _ => throw IllegalArgumentException("IMAGE =~ expects an IMAGE value")
    image => vector(image.original.get, context).iterator.zip(reference).map((a, b) => a * b).sum + 1e-12 >= threshold
