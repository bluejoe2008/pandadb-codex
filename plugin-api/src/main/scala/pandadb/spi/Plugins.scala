package pandadb.spi

import java.nio.file.Path
import java.util.Arrays

/** A binary handle owned by the database. Providers read it through ValueContext. */
trait BinaryAsset:
  def mimeType: String
  def size: Int

final case class TypedValue(typeId: String, codecVersion: Int, payload: Array[Byte], original: Option[BinaryAsset] = None):
  override def equals(other: Any): Boolean = other match
    case value: TypedValue =>
      typeId == value.typeId && codecVersion == value.codecVersion &&
        Arrays.equals(payload, value.payload) && original == value.original
    case _ => false

  override def hashCode(): Int = (typeId, codecVersion, Arrays.hashCode(payload), original).hashCode()

object ValueKind:
  def of(value: Any): String = value match
    case _: String => "STRING"
    case _: Array[Byte] => "BYTES"
    case _: Map[?, ?] => "MAP"
    case _: Vector[?] => "LIST"
    case _: Boolean => "BOOLEAN"
    case _: Long => "INTEGER"
    case _: Double => "FLOAT"
    case _: BinaryAsset => "BLOB"
    case typed: TypedValue => typed.typeId
    case null => "NULL"
    case _ => "UNKNOWN"

/** Query-scoped access to original content and versioned cached features. */
trait ValueContext:
  def importBlob(location: String): BinaryAsset
  def blob(bytes: Array[Byte], mimeType: String): BinaryAsset
  def read(asset: BinaryAsset): Array[Byte]
  def features(asset: BinaryAsset, signature: String)(compute: => Vector[Vector[Double]]): Vector[Vector[Double]]

final case class PropertyConstructor(
    method: String,
    signatures: Vector[Vector[String]],
    exampleArguments: String,
    construct: (Vector[Any], ValueContext) => TypedValue,
    examplePrerequisite: Option[String] = None,
    exampleParameters: Map[String, Array[Byte]] = Map.empty
)

trait PropertyType:
  /** Stable on-disk identifier; the public type name also serves as its Cypher namespace. */
  def id: String
  def name: String
  def description: String
  def codecVersion: Int
  def constructors: Vector[PropertyConstructor]
  final def constructorName(constructor: PropertyConstructor): String = s"$name.${constructor.method}"
  def preview(value: TypedValue): Map[String, Any]
  def prepareMatch(pattern: Any, context: ValueContext): TypedValue => Boolean

/** A deterministic, read-only projection of one stored property. Version includes model and logic revisions. */
trait PropertyExtractor:
  def id: String
  def description: String
  def sourceTypes: Set[String]
  def version: String
  def bind(options: Map[String, Any]): (Any, ValueContext) => Any

trait RelationshipProvider:
  def id: String
  def description: String
  def fromTypes: Set[String]
  def toTypes: Set[String]
  def bind(options: Map[String, Any]): (Any, Any, ValueContext) => Boolean

final case class PluginSettings(directory: Path, options: Map[String, Any]):
  def resolve(value: String): Path = directory.resolve(value).normalize()

/** An optional, read-only PNG rendition of a text field returned by PropertyType.preview. */
final case class PropertyPreviewImage(typeName: String, field: String, renderPng: String => Array[Byte])

trait PluginProvider:
  def id: String
  /** Browser renderers can also be loaded on a client without opening the database plugin. */
  def previewImages: Vector[PropertyPreviewImage] = Vector.empty
  def open(settings: PluginSettings): Plugin

trait Plugin extends AutoCloseable:
  def propertyTypes: Vector[PropertyType] = Vector.empty
  def extractors: Vector[PropertyExtractor] = Vector.empty
  def relationships: Vector[RelationshipProvider] = Vector.empty
  override def close(): Unit = ()
