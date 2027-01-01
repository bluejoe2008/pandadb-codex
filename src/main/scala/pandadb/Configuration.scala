package pandadb

import java.net.InetAddress
import java.io.InputStream
import java.nio.file.{Files, Path}
import org.yaml.snakeyaml.{LoaderOptions, Yaml}
import org.yaml.snakeyaml.constructor.SafeConstructor
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.Using

private[pandadb] final case class Endpoint(label: String, property: String)
private[pandadb] final case class ExtractedProperty(
    name: String, from: Endpoint, extractor: String, options: Map[String, Any] = Map.empty, description: Option[String] = None
)
private[pandadb] final case class RelationRule(
    name: String, from: Endpoint, to: Endpoint, provider: String,
    options: Map[String, Any] = Map.empty, description: Option[String] = None
)
private[pandadb] final case class PluginConfig(
    base: Path, directory: Option[Path], settings: Map[String, Map[String, Any]]
)
private[pandadb] final case class BoltConfig(
    host: InetAddress, port: Int, user: Option[String] = None, password: Option[String] = None
)
private[pandadb] final case class BrowserConfig(
    enabled: Boolean, host: Option[InetAddress], port: Int, readOnly: Boolean = false
)

private[pandadb] object BrowserConfig:
  def numericAddress(value: String): Option[InetAddress] =
    if value.contains(":") || value.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}") then
      Try(InetAddress.getByName(value)).toOption
    else None

private[pandadb] final case class Configuration(
    directory: Path, maxBlobBytes: Int, bolt: BoltConfig, rules: Vector[RelationRule],
    plugins: PluginConfig, blobSources: BlobSources, browser: BrowserConfig, indexedProperties: Set[String], extracted: Vector[ExtractedProperty] = Vector.empty
)

private[pandadb] object Configuration:
  def localPluginsDirectory(path: Path): Path =
    val absolute = path.toAbsolutePath.normalize()
    val plugins = pluginConfig(read(absolute), absolute.getParent)
    plugins.directory.getOrElse(PluginPackages.defaultDirectory(plugins.base))

  private def pluginConfig(root: Map[String, Any], base: Path): PluginConfig =
    val values = root.get("plugins").map(section(_, "plugins")).getOrElse(Map.empty)
    val unknown = values.keySet -- Set("directory", "settings")
    require(unknown.isEmpty, s"unknown plugins setting: ${unknown.toVector.sorted.mkString(", ")}")
    val directory = values.get("directory").map {
      case path: String if path.nonEmpty => base.resolve(path).normalize()
      case _ => throw IllegalArgumentException("plugins.directory must be a nonempty string")
    }
    val settings = values.get("settings").map(section(_, "plugins.settings")).getOrElse(Map.empty)
      .map { (id, options) => id -> section(options, id) }
    PluginConfig(base, directory, settings)

  private def read(path: Path): Map[String, Any] =
    Using.resource(Files.newInputStream(path))(yamlMapping(_, "configuration"))

  def yamlMapping(input: InputStream, name: String): Map[String, Any] =
    val options = new LoaderOptions()
    options.setAllowDuplicateKeys(false)
    section(new Yaml(new SafeConstructor(options)).load[Any](input), name)

  def load(path: Path): Configuration =
    val absolute = path.toAbsolutePath.normalize()
    val root = read(absolute)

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

    def browserFlag(values: Map[String, Any], key: String): Boolean =
      values.getOrElse(key, false) match
        case flag: Boolean => flag
        case _ => throw IllegalArgumentException(s"browser.$key must be a boolean")

    def relative(name: String): Path = absolute.getParent.resolve(name).normalize()

    def endpoint(value: String): Endpoint = value.split("\\.", -1) match
      case Array(label, property) if label.nonEmpty && property.nonEmpty => Endpoint(label, property)
      case _ => throw IllegalArgumentException("schema endpoints use Label.property")

    fields(root, Set("storage", "bolt", "browser", "plugins", "schema", "blob_sources"), "root")
    val storage = optional(root, "storage")
    fields(storage, Set("path", "max_blob_bytes"), "storage")
    val storageDirectory = relative(text(storage, "path", Some("data")))
    val sources = optional(root, "blob_sources")
    fields(sources, Set("import_dir", "http_origins"), "blob_sources")
    val importDirectory = relative(text(sources, "import_dir", Some("blob-import")))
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

    val browser = optional(root, "browser")
    fields(browser, Set("enabled", "host", "port", "read_only"), "browser")
    val browserHost = text(browser, "host", Some("*")) match
      case "*" => None
      case address => Some(BrowserConfig.numericAddress(address).getOrElse(
        throw IllegalArgumentException("browser.host must be an IP address or '*'")))

    val schema = optional(root, "schema")
    fields(schema, Set("relationships", "indexes", "extracted_properties"), "schema")
    val indexedProperties = schema.get("indexes").map {
      case list: java.util.List[?] =>
        val properties = list.asScala.toVector.map { value =>
          val index = section(value, "property index")
          fields(index, Set("property"), "property index")
          val property = text(index, "property")
          require(!property.isBlank, "index property must not be blank")
          property
        }
        require(properties.distinct.size == properties.size, "duplicate properties in schema.indexes")
        properties.toSet
      case _ => throw IllegalArgumentException("schema.indexes must be a list")
    }.getOrElse(Set.empty[String])
    val extracted = schema.get("extracted_properties").map {
      case list: java.util.List[?] => list.asScala.toVector.map { value =>
        val item = section(value, "extracted property")
        fields(item, Set("name", "from", "extractor", "options", "description"), "extracted property")
        ExtractedProperty(text(item, "name"), endpoint(text(item, "from")), text(item, "extractor"),
          optional(item, "options"), item.get("description").map(_ => text(item, "description")))
      }
      case _ => throw IllegalArgumentException("schema.extracted_properties must be a list")
    }.getOrElse(Vector.empty)
    require(!extracted.exists(e => indexedProperties(e.name)), "derived properties cannot be indexed")
    val rules = schema.get("relationships").map {
      case list: java.util.List[?] =>
        list.asScala.toVector.map { value =>
          val rule = section(value, "relationship rule")
          fields(rule, Set("name", "from", "to", "rule", "options", "description"), "relationship")
          RelationRule(text(rule, "name"), endpoint(text(rule, "from")), endpoint(text(rule, "to")),
            text(rule, "rule"), optional(rule, "options"), rule.get("description").map(_ => text(rule, "description")))
        }
      case _ => throw IllegalArgumentException("schema.relationships must be a list")
    }.getOrElse(Vector.empty)

    Configuration(
      storageDirectory,
      integer(storage, "max_blob_bytes", 32 * 1024 * 1024, 1, 60 * 1024 * 1024),
      BoltConfig(host, integer(bolt, "port", 7687, 0, 65535), user, password),
      rules,
      pluginConfig(root, absolute.getParent),
      BlobSources(importDirectory, Some(storageDirectory), httpOrigins),
      BrowserConfig(browserFlag(browser, "enabled"), browserHost,
        integer(browser, "port", 8891, 0, 65535), browserFlag(browser, "read_only")),
      indexedProperties, extracted
    )

  private def section(value: Any, name: String): Map[String, Any] = value match
    case m: java.util.Map[?, ?] =>
      m.asScala.iterator.map { (key, value) =>
        require(key != null && key.isInstanceOf[String], s"$name keys must be strings")
        key.asInstanceOf[String] -> value
      }.toMap
    case _ => throw IllegalArgumentException(s"$name must be a mapping")
