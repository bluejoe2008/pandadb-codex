package pandadb

import java.net.InetAddress
import java.nio.file.{Files, Path}
import org.yaml.snakeyaml.{LoaderOptions, Yaml}
import org.yaml.snakeyaml.constructor.SafeConstructor
import scala.jdk.CollectionConverters.*

private[pandadb] final case class Endpoint(label: String, property: String)
private[pandadb] final case class RelationRule(name: String, from: Endpoint, to: Endpoint, threshold: Double)
private[pandadb] final case class FaceConfig(python: String, detector: Path, recognizer: Path)
private[pandadb] final case class BoltConfig(
    host: InetAddress, port: Int, user: Option[String] = None, password: Option[String] = None
)
private[pandadb] final case class Configuration(
    directory: Path, maxBlobBytes: Int, bolt: BoltConfig, rules: Vector[RelationRule],
    face: Option[FaceConfig], blobSources: BlobSources
)

private[pandadb] object Configuration:
  def load(path: Path): Configuration =
    val absolute = path.toAbsolutePath.normalize()
    val input = Files.newInputStream(absolute)
    val root = try
      val options = new LoaderOptions()
      options.setAllowDuplicateKeys(false)
      section(new Yaml(new SafeConstructor(options)).load[Any](input), "configuration")
    finally input.close()

    def fields(values: Map[String, Any], allowed: Set[String], name: String): Unit =
      require(values.keySet.subsetOf(allowed), s"unknown $name setting: ${(values.keySet -- allowed).mkString(", ")}")

    def optional(values: Map[String, Any], name: String): Map[String, Any] =
      values.get(name).map(section(_, name)).getOrElse(Map.empty)

    def text(values: Map[String, Any], key: String, default: Option[String] = None): String =
      values.get(key).orElse(default) match
        case Some(s: String) if s.nonEmpty => s
        case _ => throw IllegalArgumentException(s"$key must be a nonempty string")

    def integer(values: Map[String, Any], key: String, default: Int, min: Int, max: Int): Int =
      values.getOrElse(key, default) match
        case n: Int if n >= min && n <= max => n
        case _ => throw IllegalArgumentException(s"$key must be an integer between $min and $max")

    def relative(name: String): Path = absolute.getParent.resolve(name).normalize()

    def endpoint(value: String): Endpoint = value.split("\\.", -1) match
      case Array(label, property) if label.nonEmpty && property.nonEmpty => Endpoint(label, property)
      case _ => throw IllegalArgumentException("relationship endpoints use Label.property")

    fields(root, Set("storage", "bolt", "recognition", "schema", "blob_sources"), "root")
    val storage = optional(root, "storage")
    fields(storage, Set("path", "max_blob_bytes"), "storage")
    val storageDirectory = relative(text(storage, "path", Some("data")))
    val sources = optional(root, "blob_sources")
    fields(sources, Set("import_dir", "allowed_file_paths", "http_origins"), "blob_sources")
    val importDirectory = relative(text(sources, "import_dir", Some("blob-import")))
    val allowedFilePaths = sources.get("allowed_file_paths").map {
      case list: java.util.List[?] => list.asScala.iterator.map {
        case path: String if path.nonEmpty => relative(path)
        case _ => throw IllegalArgumentException("blob_sources.allowed_file_paths must contain nonempty paths")
      }.toVector
      case _ => throw IllegalArgumentException("blob_sources.allowed_file_paths must be a list")
    }.getOrElse(Vector(importDirectory))
    val httpOrigins = sources.get("http_origins").map {
      case list: java.util.List[?] => list.asScala.iterator.map {
        case origin: String => BlobOrigin.parse(origin)
        case _ => throw IllegalArgumentException("blob_sources.http_origins must contain URL strings")
      }.toSet
      case _ => throw IllegalArgumentException("blob_sources.http_origins must be a list")
    }.getOrElse(Set.empty)
    val bolt = optional(root, "bolt")
    fields(bolt, Set("host", "port", "user", "password_env"), "bolt")
    val host = InetAddress.getByName(text(bolt, "host", Some("127.0.0.1")))
    require(host.isLoopbackAddress, "the local Bolt service requires a loopback address")
    val user = bolt.get("user").map(_ => text(bolt, "user"))
    val password = bolt.get("password_env").map { _ =>
      val name = text(bolt, "password_env")
      sys.env.get(name).filter(_.nonEmpty).getOrElse(throw IllegalArgumentException(s"missing environment variable $name"))
    }
    require(user.isDefined == password.isDefined, "bolt.user and bolt.password_env must be specified together")

    val schema = optional(root, "schema")
    fields(schema, Set("relationships"), "schema")
    val rules = schema.get("relationships").map {
      case list: java.util.List[?] =>
        list.asScala.toVector.map { value =>
          val rule = section(value, "relationship rule")
          fields(rule, Set("name", "from", "to", "rule", "threshold"), "relationship")
          require(text(rule, "rule") == "face_match", "unknown relationship rule")
          val threshold = rule.get("threshold") match
            case Some(value: java.lang.Number) if value.doubleValue() >= 0.0 && value.doubleValue() <= 1.0 =>
              value.doubleValue()
            case _ => throw IllegalArgumentException("face_match threshold must be between 0 and 1")
          RelationRule(text(rule, "name"), endpoint(text(rule, "from")), endpoint(text(rule, "to")), threshold)
        }
      case _ => throw IllegalArgumentException("schema.relationships must be a list")
    }.getOrElse(Vector.empty)
    require(rules.map(_.name).distinct.size == rules.size, "duplicate derived relationship name")

    val face = root.get("recognition").map { value =>
      val config = section(value, "recognition")
      fields(config, Set("python", "detector", "recognizer"), "recognition")
      val python = text(config, "python", Some("python3"))
      val executable = if python.contains("/") then relative(python).toString else python
      FaceConfig(executable, relative(text(config, "detector")), relative(text(config, "recognizer")))
    }
    require(rules.isEmpty || face.nonEmpty, "face_match requires recognition configuration")

    Configuration(
      storageDirectory,
      integer(storage, "max_blob_bytes", 32 * 1024 * 1024, 1, 60 * 1024 * 1024),
      BoltConfig(host, integer(bolt, "port", 7687, 0, 65535), user, password),
      rules,
      face,
      BlobSources(importDirectory, allowedFilePaths, httpOrigins, Some(storageDirectory))
    )

  private def section(value: Any, name: String): Map[String, Any] = value match
    case m: java.util.Map[?, ?] =>
      m.asScala.iterator.map { (key, value) =>
        require(key != null && key.isInstanceOf[String], s"$name keys must be strings")
        key.asInstanceOf[String] -> value
      }.toMap
    case _ => throw IllegalArgumentException(s"$name must be a mapping")
