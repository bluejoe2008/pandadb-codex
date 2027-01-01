package pandadb

import java.io.{InputStream, IOException}
import java.net.{HttpURLConnection, URI}
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.{CREATE, WRITE}
import java.util.jar.{Attributes, JarFile}
import java.util.zip.{CRC32, CheckedInputStream, ZipFile}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

private[pandadb] object PluginPackages:
  private val descriptor = "pandadb-plugin.yaml"
  private val service = "META-INF/services/pandadb.spi.PluginProvider"
  private val maxArchiveBytes = 256L * 1024 * 1024
  private val maxUnpackedBytes = 512L * 1024 * 1024
  private val maxDescriptorBytes = 8192
  private val assetLimits = Map("logo.png" -> (512L * 1024), "README.md" -> (64L * 1024),
    "README_zh.md" -> (64L * 1024))
  private val maxEntries = 512
  private val idPattern = "[a-z][a-z0-9_-]{0,63}"
  private val jarPattern = "[A-Za-z0-9][A-Za-z0-9._+-]{0,199}\\.jar"

  final case class Manifest(id: String, version: String, provider: String)
  final case class Installed(manifest: Manifest, jars: Vector[Path])

  def defaultDirectory(base: Path): Path = base.resolve("external-plugins")

  private def readManifest(path: Path): Manifest =
    require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) <= maxDescriptorBytes,
      s"expected a plugin manifest of at most $maxDescriptorBytes bytes: $path")
    val values = Using.resource(Files.newInputStream(path))(Configuration.yamlMapping(_, descriptor))
    require(values.keySet == Set("id", "version", "provider"), s"$descriptor requires id, version and provider")
    def field(key: String, pattern: String): String = values(key) match
      case value: String if value.matches(pattern) => value
      case _ => throw IllegalArgumentException(s"invalid plugin $key in $descriptor")
    Manifest(field("id", idPattern), field("version", "[A-Za-z0-9][A-Za-z0-9._+-]{0,63}"),
      field("provider", "(?:[A-Za-z_$][A-Za-z0-9_$]*\\.)+[A-Za-z_$][A-Za-z0-9_$]*"))

  private def copy(input: InputStream, path: Path, limit: Long, limitMessage: String,
      check: () => Unit = () => ()): Long =
    Using.resource(Files.newOutputStream(path)) { output =>
      val buffer = new Array[Byte](32 * 1024)
      var total = 0L
      var count = input.read(buffer)
      while count != -1 do
        check()
        total += count
        require(total <= limit, limitMessage)
        output.write(buffer, 0, count)
        count = input.read(buffer)
      check()
      total
    }

  private def download(initial: URI, path: Path): Unit =
    val deadline = System.nanoTime() + java.time.Duration.ofMinutes(5).toNanos
    def checkDeadline(): Unit =
      if System.nanoTime() - deadline >= 0 then throw IOException("plugin download timed out")

    def fetch(uri: URI, redirects: Int): Unit =
      checkDeadline()
      require(Set("http", "https").exists(_.equalsIgnoreCase(uri.getScheme)) &&
        uri.getHost != null && uri.getRawUserInfo == null && uri.getRawFragment == null,
        "plugin URL must use HTTP or HTTPS and have a host without credentials or a fragment")
      val connection = uri.toURL.openConnection().asInstanceOf[HttpURLConnection]
      connection.setInstanceFollowRedirects(false)
      connection.setConnectTimeout(10000)
      connection.setReadTimeout(15000)
      val next = try
        val status = connection.getResponseCode
        if Set(301, 302, 303, 307, 308)(status) then
          require(redirects > 0, "too many plugin download redirects")
          val location = Option(connection.getHeaderField("Location")).getOrElse(
            throw IOException("plugin download redirect has no Location header"))
          val target = uri.resolve(location)
          require(!"https".equalsIgnoreCase(uri.getScheme) || "https".equalsIgnoreCase(target.getScheme),
            "plugin download cannot redirect from HTTPS to another protocol")
          Some(target)
        else
          require(status == 200, s"plugin download returned HTTP $status")
          val length = connection.getContentLengthLong
          val limitMessage = "plugin ZIP exceeds 256 MiB"
          require(length <= maxArchiveBytes, limitMessage)
          val count = Using.resource(connection.getInputStream) { input =>
            copy(input, path, maxArchiveBytes, limitMessage, () => checkDeadline())
          }
          require(length < 0 || length == count, "plugin download ended before its declared size")
          None
      finally connection.disconnect()
      next.foreach(fetch(_, redirects - 1))

    fetch(initial, 5)

  private def unpack(archive: Path, destination: Path): Unit =
    require(Files.isRegularFile(archive) && Files.size(archive) <= maxArchiveBytes,
      "plugin source must be a ZIP file of at most 256 MiB")
    Files.createDirectories(destination.resolve("lib"))
    Using.resource(new ZipFile(archive.toFile)) { zip =>
      require(zip.size() <= maxEntries, s"plugin ZIP exceeds $maxEntries entries")
      val entries = zip.entries().asScala.toVector
      require(entries.map(_.getName).distinct.size == entries.size, "duplicate paths in plugin ZIP")
      var total = 0L
      entries.foreach { entry =>
        val name = entry.getName
        if entry.isDirectory then require(name == "lib/", s"unsupported directory in plugin ZIP: $name")
        else
          require(name == descriptor || assetLimits.contains(name) ||
            (name.startsWith("lib/") && name.stripPrefix("lib/").matches(jarPattern)),
            s"unsupported path in plugin ZIP: $name")
          val fileLimit = if name == descriptor then Some(maxDescriptorBytes.toLong) else assetLimits.get(name)
          val limit = math.min(fileLimit.getOrElse(maxUnpackedBytes), maxUnpackedBytes - total)
          val limitMessage = if fileLimit.contains(limit) then s"$name exceeds $limit bytes"
            else "unpacked plugin ZIP exceeds 512 MiB"
          require(entry.getSize >= 0 && entry.getSize <= limit, limitMessage)
          val crc = new CRC32()
          val size = Using.resource(new CheckedInputStream(zip.getInputStream(entry), crc)) { input =>
            copy(input, destination.resolve(name), limit, limitMessage)
          }
          require(size == entry.getSize && crc.getValue == entry.getCrc, s"corrupt plugin ZIP entry: $name")
          total += size
      }
    }

  private def readInstalled(directory: Path): Installed =
    require(Files.isDirectory(directory, NOFOLLOW_LINKS), s"invalid plugin package directory: $directory")
    val manifest = readManifest(directory.resolve(descriptor))
    val lib = directory.resolve("lib")
    require(Files.isDirectory(lib, NOFOLLOW_LINKS), s"plugin package has no lib directory: $directory")
    val jars = Using.resource(Files.list(lib)) { entries =>
      entries.iterator().asScala.toVector.sortBy(_.getFileName.toString)
    }
    require(jars.nonEmpty && jars.forall(path => Files.isRegularFile(path, NOFOLLOW_LINKS) &&
      path.getFileName.toString.matches(jarPattern)), s"plugin package requires lib/*.jar: $directory")
    Installed(manifest, jars)

  private def validateJars(installed: Installed): Unit =
    val classPath = installed.manifest.provider.replace('.', '/') + ".class"
    val providers = installed.jars.flatMap { path =>
      Using.resource(new JarFile(path.toFile, false)) { jar =>
        val externalClassPath = Option(jar.getManifest).flatMap(m => Option(m.getMainAttributes.getValue(Attributes.Name.CLASS_PATH)))
        require(!externalClassPath.exists(value => !value.isBlank),
          s"put all plugin dependencies in lib/ and remove the JAR Class-Path: ${path.getFileName}")
        Option(jar.getJarEntry(service)).map { entry =>
          val content = Using.resource(jar.getInputStream(entry))(_.readNBytes(maxDescriptorBytes + 1))
          require(content.length <= maxDescriptorBytes, s"plugin service declaration is too large: ${path.getFileName}")
          val names = new String(content, UTF_8).linesIterator.map(_.takeWhile(_ != '#').trim).filter(_.nonEmpty).toVector
          require(names == Vector(installed.manifest.provider) && jar.getJarEntry(classPath) != null,
            s"plugin service declaration must name ${installed.manifest.provider} and its class must be in the same JAR")
          path
        }
      }
    }
    require(providers.size == 1, s"plugin ZIP must contain one $service declaration")

  private def deleteTree(path: Path): Unit =
    Using.resource(Files.walk(path)) { entries =>
      entries.iterator().asScala.toVector.reverseIterator.foreach(Files.delete)
    }

private[pandadb] final class PluginPackages(directory: Path):
  import PluginPackages.*

  private val packages = directory.resolve("packages")

  private def withLock[A](run: => A): A = PluginPackages.synchronized {
    require(Files.isDirectory(packages, NOFOLLOW_LINKS), s"invalid plugin packages directory: $packages")
    Using.resource(FileChannel.open(packages.resolve(".lock"), CREATE, WRITE, NOFOLLOW_LINKS)) { channel =>
      Using.resource(channel.lock())(_ => run)
    }
  }

  private def withStage[A](run: Path => A): A =
    require(Files.isDirectory(packages, NOFOLLOW_LINKS), s"invalid plugin packages directory: $packages")
    val stage = Files.createTempDirectory(packages, ".pending-")
    var failure: Option[Throwable] = None
    try run(stage)
    catch
      case NonFatal(error) =>
        failure = Some(error)
        throw error
    finally
      try deleteTree(stage)
      catch
        case NonFatal(error) if failure.nonEmpty => failure.get.addSuppressed(error)

  private def readPackage(path: Path): Installed =
    val installed = readInstalled(path)
    require(installed.manifest.id == path.getFileName.toString, s"plugin ID does not match its directory: $path")
    installed

  private def packagePaths(): Vector[Path] =
    if Files.notExists(packages, NOFOLLOW_LINKS) then Vector.empty
    else
      require(Files.isDirectory(packages, NOFOLLOW_LINKS), s"invalid plugin packages directory: $packages")
      Using.resource(Files.list(packages)) { entries =>
        entries.iterator().asScala.filter(_.getFileName.toString.matches(idPattern)).toVector
          .sortBy(_.getFileName.toString)
      }

  def ids(): Vector[String] = packagePaths().map(_.getFileName.toString)

  def list(): Vector[Manifest] =
    if Files.notExists(packages, NOFOLLOW_LINKS) then Vector.empty
    else withLock(packagePaths().map(path => readPackage(path).manifest))

  def find(id: String): Option[Installed] =
    if !id.matches(idPattern) || Files.notExists(packages, NOFOLLOW_LINKS) then None
    else
      require(Files.isDirectory(packages, NOFOLLOW_LINKS), s"invalid plugin packages directory: $packages")
      val path = packages.resolve(id)
      Option.unless(Files.notExists(path, NOFOLLOW_LINKS))(readPackage(path))

  def install(source: String): Manifest =
    Files.createDirectories(packages)
    withStage { stage =>
      val archive = if source.matches("(?is)https?://.*") then
        val path = stage.resolve("download.zip")
        download(URI.create(source), path)
        path
      else Path.of(source)
      val extracted = stage.resolve("plugin")
      unpack(archive, extracted)
      val installed = readInstalled(extracted)
      validateJars(installed)
      val manifest = installed.manifest
      withLock {
        val target = packages.resolve(manifest.id)
        require(Files.notExists(target, NOFOLLOW_LINKS), s"plugin already installed: ${manifest.id}")
        Files.move(extracted, target, ATOMIC_MOVE)
      }
      manifest
    }

  def uninstall(id: String): Unit =
    require(id.matches(idPattern), s"invalid plugin ID: $id")
    val path = packages.resolve(id)
    require(Files.exists(path, NOFOLLOW_LINKS), s"plugin is not installed: $id")
    withStage { stage =>
      withLock {
        require(Files.isDirectory(path, NOFOLLOW_LINKS), s"plugin package directory is missing or invalid: $id")
        Files.move(path, stage.resolve(id), ATOMIC_MOVE)
      }
    }
