package pandadb

import java.net.URLClassLoader
import java.nio.file.Files
import java.util.{Locale, ServiceLoader}
import pandadb.spi.*
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

private[pandadb] final class Plugins private (
    contributions: Vector[Plugin], val previewImages: Map[String, PropertyPreviewImage], loaders: Vector[URLClassLoader]
) extends AutoCloseable:
  val propertyTypes: Vector[PropertyType] = contributions.flatMap(_.propertyTypes)
  private val types = unique(propertyTypes, _.id, "property type")
  private val reservedTypes = Set("BLOB", "BYTES", "STRING", "MAP", "LIST", "BOOLEAN", "INTEGER", "FLOAT",
    "NULL", "UNKNOWN", "TRUE", "FALSE")
  private val constructors = unique(propertyTypes, _.name, "property type name").map { (name, codec) =>
    require(name.matches("[A-Z_][A-Z_0-9]*") && !reservedTypes(name), s"invalid or reserved property type name: $name")
    codec.constructors.foreach { constructor =>
      require(constructor.method.matches("[a-z][A-Za-z_0-9]*"),
        s"invalid property constructor method: ${codec.constructorName(constructor)}")
    }
    val methods = unique(codec.constructors, (constructor: PropertyConstructor) => normalized(constructor.method),
      s"constructor method on $name")
    name -> (codec, methods)
  }
  require(previewImages.keySet.subsetOf(constructors.keySet), "preview image registered for an unloaded property type")
  val extractors: Map[String, PropertyExtractor] =
    unique(contributions.flatMap(_.extractors), _.id, "property extractor")
  val relationshipProviders: Map[String, RelationshipProvider] =
    unique(contributions.flatMap(_.relationships), _.id, "relationship provider")

  def construct(typeName: String, method: String, arguments: => Vector[Any], context: ValueContext): TypedValue =
    val (codec, methods) = constructors.getOrElse(typeName.toUpperCase(Locale.ROOT),
      throw IllegalArgumentException(s"property type is not loaded: $typeName"))
    val constructor = methods.getOrElse(normalized(method),
      throw IllegalArgumentException(s"unknown property constructor: ${codec.name}.$method"))
    val name = codec.constructorName(constructor)
    val args = arguments
    val kinds = args.map(ValueKind.of)
    require(constructor.signatures.contains(kinds), s"$name does not accept (${kinds.mkString(", ")})")
    val value = constructor.construct(args, context)
    require(value.typeId == codec.id, s"$name must return ${codec.name}")
    propertyType(value)
    value

  def propertyType(value: TypedValue): PropertyType =
    val codec = types.getOrElse(value.typeId, throw IllegalArgumentException(s"property type is not loaded: ${value.typeId}"))
    require(codec.codecVersion == value.codecVersion,
      s"unsupported codec version ${value.codecVersion} for ${value.typeId}")
    codec

  def findType(value: TypedValue): Option[PropertyType] =
    types.get(value.typeId).filter(_.codecVersion == value.codecVersion)

  override def close(): Unit =
    Using.Manager { use =>
      loaders.foreach(loader => use(loader))
      contributions.foreach(plugin => use(plugin))
    }.get

  private def normalized(name: String): String = name.toLowerCase(Locale.ROOT)

  private def unique[A](values: Vector[A], name: A => String, kind: String): Map[String, A] =
    val grouped = values.groupBy(name)
    require(grouped.valuesIterator.forall(_.size == 1), s"duplicate $kind: ${grouped.filter(_._2.size > 1).keys.toVector.sorted.mkString(", ")}")
    values.iterator.map(value => name(value) -> value).toMap

private[pandadb] object Plugins:
  val empty: Plugins = new Plugins(Vector.empty, Map.empty, Vector.empty)

  def apply(contributions: Vector[Plugin]): Plugins = new Plugins(contributions, Map.empty, Vector.empty)

  def classpathPreviewImages(): Map[String, PropertyPreviewImage] =
    previewImages(discover(classOf[PluginProvider].getClassLoader))

  private def discover(loader: ClassLoader): Vector[PluginProvider] =
    ServiceLoader.load(classOf[PluginProvider], loader).iterator().asScala.toVector

  private def previewImages(providers: Vector[PluginProvider]): Map[String, PropertyPreviewImage] =
    val renderers = providers.flatMap(_.previewImages)
    require(renderers.map(_.typeName).distinct.size == renderers.size, "duplicate property preview image renderer")
    renderers.map(image => image.typeName -> image).toMap

  def load(config: PluginConfig, parent: ClassLoader = classOf[PluginProvider].getClassLoader): Plugins =
    val directory = config.directory.getOrElse(PluginPackages.defaultDirectory(config.base))
    config.directory.foreach(path => require(Files.isDirectory(path), s"plugin directory does not exist or is not a directory: $path"))
    val looseJars = if Files.isDirectory(directory) then
      Using.resource(Files.list(directory)) { entries =>
        entries.iterator().asScala.filter(entry =>
          Files.isRegularFile(entry) && entry.getFileName.toString.endsWith(".jar"))
          .toVector.sortBy(_.toString)
      }
    else Vector.empty
    val packages = new PluginPackages(directory)
    // Managed packages share the SPI and Scala runtime, and resolve implementation classes from their own JARs.
    val packageParent = new ClassLoader(ClassLoader.getPlatformClassLoader):
      override protected def loadClass(name: String, resolve: Boolean): Class[?] =
        if name.startsWith("pandadb.spi.") || name.startsWith("scala.") then parent.loadClass(name)
        else super.loadClass(name, resolve)
    val loaders = mutable.ArrayBuffer.empty[URLClassLoader]
    val opened = mutable.ArrayBuffer.empty[Plugin]
    def pluginLoader(jars: Vector[java.nio.file.Path], classParent: ClassLoader): URLClassLoader =
      val loader = new URLClassLoader(jars.map(_.toUri.toURL).toArray, classParent)
      loaders += loader
      loader

    try
      val discovered = discover(if looseJars.isEmpty then parent else pluginLoader(looseJars, parent)).groupBy(_.id)
      val available = discovered.keySet ++ packages.ids()
      val unknownSettings = config.settings.keySet -- available
      require(unknownSettings.isEmpty, s"settings supplied for an unknown plugin: ${unknownSettings.toVector.sorted.mkString(", ")}")
      val providers = available.toVector.sorted.map { id =>
        val existing = discovered.getOrElse(id, Vector.empty)
        packages.find(id) match
          case Some(installed) =>
            val loader = pluginLoader(installed.jars, packageParent)
            val providerClass = Class.forName(installed.manifest.provider, false, loader)
            require(providerClass.getClassLoader == loader, s"plugin provider must come from package: $id")
            val provider = providerClass.asSubclass(classOf[PluginProvider]).getConstructor().newInstance()
            require(provider.id == id, s"plugin provider ID ${provider.id} does not match package ID $id")
            provider
          case None => existing match
            case Vector(provider) => provider
            case Vector() => throw IllegalArgumentException(s"plugin package disappeared during startup: $id")
            case _ => throw IllegalArgumentException(s"duplicate plugin provider: $id")
      }
      providers.foreach { provider =>
        opened += provider.open(PluginSettings(config.base, config.settings.getOrElse(provider.id, Map.empty)))
      }
      new Plugins(opened.toVector, previewImages(providers), loaders.toVector)
    catch
      case NonFatal(ex) =>
        opened.reverseIterator.foreach { plugin =>
          try plugin.close()
          catch case NonFatal(error) => ex.addSuppressed(error)
        }
        loaders.reverseIterator.foreach { loader =>
          try loader.close()
          catch case NonFatal(error) => ex.addSuppressed(error)
        }
        throw ex
