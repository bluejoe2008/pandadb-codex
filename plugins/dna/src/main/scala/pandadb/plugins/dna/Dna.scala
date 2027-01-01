package pandadb.plugins.dna

import java.nio.charset.StandardCharsets.US_ASCII
import java.util.Locale
import pandadb.spi.*

final class DnaPlugin extends PluginProvider:
  override val id = "dna"
  override def open(settings: PluginSettings): Plugin =
    require(settings.options.isEmpty, "the DNA plugin has no options")
    new Plugin:
      override val propertyTypes = Vector(DnaType)
      override val relationships = Vector(SequenceMotif)

private object DnaType extends PropertyType:
  override val id = "bio.dna"
  override val name = "DNA"
  override val description = "保存规范化的 DNA 字符序列，支持正向精确片段匹配。"
  override val codecVersion = 1
  private val maxLength = 1_000_000

  private def normalize(text: String): String =
    require(text.nonEmpty && text.length <= maxLength, s"DNA length must be between 1 and $maxLength")
    require(text.forall(ch => "ACGTNacgtn".contains(ch)), "DNA accepts only A, C, G, T and N")
    text.toUpperCase(Locale.ROOT)

  private def encoded(value: String): TypedValue =
    TypedValue(id, codecVersion, normalize(value).getBytes(US_ASCII))

  override val constructors = Vector(
    PropertyConstructor("text", Vector(Vector("STRING")), "'ACGTTACG'",
      (args, _) => encoded(args.head.asInstanceOf[String])),
    PropertyConstructor("ascii", Vector(Vector("BYTES")), "$data",
      (args, _) => encoded(new String(args.head.asInstanceOf[Array[Byte]], US_ASCII)),
      exampleParameters = Map("data" -> "ACGT".getBytes(US_ASCII)))
  )

  def bases(value: TypedValue): String = new String(value.payload, US_ASCII)

  override def preview(value: TypedValue): Map[String, Any] =
    val count = value.payload.length
    val prefix = new String(value.payload, 0, math.min(count, 32), US_ASCII)
    Map("summary" -> (prefix + (if count > 32 then "…" else "")), "length" -> count.toLong)

  override def prepareMatch(pattern: Any, context: ValueContext): TypedValue => Boolean =
    val motif = pattern match
      case text: String => normalize(text)
      case value: TypedValue if value.typeId == id && value.codecVersion == codecVersion => bases(value)
      case _ => throw IllegalArgumentException("DNA =~ expects a DNA value or a literal sequence")
    value => bases(value).contains(motif)

private object SequenceMotif extends RelationshipProvider:
  override val id = "sequence_motif"
  override val description = "当目标 DNA 片段在源序列中正向精确出现时，推导包含关系。"
  override val fromTypes = Set(DnaType.id)
  override val toTypes = Set(DnaType.id)

  override def bind(options: Map[String, Any]): (Any, Any, ValueContext) => Boolean =
    require(options.isEmpty, "sequence_motif has no options")
    (left, right, context) => DnaType.prepareMatch(right, context)(left.asInstanceOf[TypedValue])
