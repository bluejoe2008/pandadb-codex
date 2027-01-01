package pandadb

import java.security.MessageDigest
import java.util.HexFormat
import pandadb.spi.{PropertyExtractor, TypedValue, ValueContext, ValueKind}

private[pandadb] final class DerivedProperties(definitions: Vector[ExtractedProperty], plugins: Plugins):
  private def digest(data: Array[Byte]): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data))

  private def canonical(value: Any): Any = value match
    case map: java.util.Map[?, ?] =>
      import scala.jdk.CollectionConverters.*
      canonical(map.asScala.toMap)
    case list: java.util.List[?] =>
      import scala.jdk.CollectionConverters.*
      list.asScala.toVector.map(canonical)
    case map: Map[?, ?] =>
      scala.collection.immutable.SortedMap.from(map.iterator.map { (k,v) => k.toString -> canonical(v) })
    case other => other

  final class Binding(val rule: ExtractedProperty, val provider: PropertyExtractor):
    private val run = provider.bind(rule.options)
    require(provider.version.nonEmpty && provider.sourceTypes.nonEmpty, "extractors require version and source types")
    private val signature = "property-v1/" + digest(PackStream.encode(
      Vector(provider.id, provider.version, canonical(rule.options))))

    def read(input: Any, context: ValueContext, tx: Storage#Tx): Any =
      def compute: Any =
        val result = run(input, context)
        def valid(v: Any): Boolean = v match
          case null | _: String | _: Boolean | _: Long | _: Double => true
          case xs: Vector[?] => xs.forall(valid)
          case m: Map[?, ?] => m.forall((k,v) => k.isInstanceOf[String] && valid(v))
          case _ => false
        require(valid(result), s"unsupported output from extractor ${provider.id}")
        result
      if !provider.sourceTypes(ValueKind.of(input)) then null
      else input match
        case ref: BlobRef => tx.cached(ref, signature + "/BLOB")(compute)
        case TypedValue(kind, codec, bytes, Some(ref: BlobRef)) =>
          tx.cached(ref, s"$signature/$kind/$codec/${digest(bytes)}")(compute)
        case _ => compute

  require(definitions.distinctBy(r => (r.from.label, r.name)).size == definitions.size, "duplicate derived property")
  val all = definitions.map { rule =>
    require(rule.name != "id" && !rule.name.isBlank, "invalid derived property name")
    require(!definitions.exists(r => r.from.label == rule.from.label && r.name == rule.from.property),
      "a derived property requires a stored source property")
    new Binding(rule, plugins.extractors.getOrElse(rule.extractor,
      throw IllegalArgumentException(s"unknown property extractor: ${rule.extractor}")))
  }
  private val byName = all.groupBy(_.rule.name)

  def contains(name: String): Boolean = byName.contains(name)
  def binding(labels: Vector[String], name: String): Option[Binding] =
    byName.get(name).flatMap { options =>
      val matches = options.filter(b => labels.contains(b.rule.from.label))
      require(matches.size <= 1, s"ambiguous derived property: $name")
      matches.headOption
    }

  def writable(labels: Vector[String], name: String): Unit =
    require(binding(labels, name).isEmpty, s"derived property is read-only: $name")

  def checkLabels(labels: Vector[String], stored: Map[String, Any]): Unit =
    byName.keysIterator.foreach { name =>
      if binding(labels, name).isDefined then
        require(!stored.contains(name), s"stored property conflicts with derived property: $name")
    }
