package pandadb

import java.io.{ByteArrayOutputStream, IOException, InputStream}
import java.net.{InetAddress, URI, URLConnection}
import java.nio.channels.Channels
import java.nio.file.{Files, LinkOption, NoSuchFileException, OpenOption, Path, SecureDirectoryStream, StandardOpenOption}
import java.nio.file.attribute.BasicFileAttributeView
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import org.apache.hc.client5.http.classic.methods.HttpGet
import org.apache.hc.client5.http.config.ConnectionConfig
import org.apache.hc.client5.http.impl.InMemoryDnsResolver
import org.apache.hc.client5.http.impl.classic.HttpClients
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder
import org.apache.hc.core5.http.HttpHost
import org.apache.hc.core5.util.Timeout
import scala.util.Using

sealed trait BlobValue

object BlobValue:
  def apply(url: String): BlobValue =
    require(url != null && url.nonEmpty, "BLOB path or URL must be a nonempty string")
    BlobUrl(url)

  def apply(mimeType: String, bytes: Array[Byte]): BlobValue =
    require(isMimeType(mimeType), "invalid BLOB MIME type")
    require(bytes != null, "BLOB bytes are required")
    BlobContent(bytes.clone(), mimeType)

  private[pandadb] def isMimeType(value: String): Boolean =
    value != null && value.matches("[A-Za-z0-9][A-Za-z0-9.+_-]*/[A-Za-z0-9][A-Za-z0-9.+_-]*")

private[pandadb] final case class BlobUrl(url: String) extends BlobValue

private[pandadb] sealed trait ResolvedBlob:
  def mimeType: String
  def size: Int

  def metadata: Map[String, Any] = Map("$type" -> "BLOB", "mimeType" -> mimeType, "size" -> size)

private[pandadb] final case class BlobContent(content: Array[Byte], mimeType: String) extends BlobValue with ResolvedBlob:
  def size: Int = content.length

private[pandadb] final case class BlobRef(id: String, mimeType: String, size: Int) extends ResolvedBlob

private[pandadb] final case class BlobOrigin(scheme: String, host: String, port: Int):
  override def toString: String = s"$scheme://$host:$port"

private[pandadb] object BlobOrigin:
  def fromUrl(uri: URI): BlobOrigin =
    val scheme = Option(uri.getScheme).map(_.toLowerCase(Locale.ROOT)).getOrElse("")
    require(scheme == "http" || scheme == "https", "expected an HTTP or HTTPS BLOB URL")
    require(uri.getHost != null && uri.getRawUserInfo == null && uri.getRawFragment == null,
      "HTTP BLOB URLs require a host and may not contain credentials or a fragment")
    val port = uri.getPort
    require(port == -1 || (port > 0 && port <= 65535), "invalid BLOB URL port")
    BlobOrigin(scheme, uri.getHost.toLowerCase(Locale.ROOT),
      if port != -1 then port else if scheme == "https" then 443 else 80)

  def parse(value: String): BlobOrigin =
    val uri = URI.create(value)
    require(uri.getRawQuery == null && Set("", "/").contains(uri.getRawPath),
      "BLOB HTTP origins must contain only a scheme, host and optional port")
    fromUrl(uri)

private[pandadb] final case class BlobSources(
    importDirectory: Path = Path.of("blob-import"),
    allowedFilePaths: Vector[Path] = Vector.empty,
    httpOrigins: Set[BlobOrigin] = Set.empty,
    storageDirectory: Option[Path] = None
)

private[pandadb] object BlobLoader:
  private val schemePrefix = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*:")

  def isPublicAddress(address: InetAddress): Boolean =
    val octets = address.getAddress.map(_ & 0xff)
    val first = octets(0)
    val second = octets(1)
    val third = octets(2)
    // Exclude IANA special-use networks along with private and local addresses.
    if octets.length == 4 then
      val special = (first == 100 && second >= 64 && second <= 127) ||
        (first == 192 && ((second == 0 && (third == 0 || third == 2)) ||
          (second == 88 && third == 99))) ||
        (first == 198 && (second == 18 || second == 19 || (second == 51 && third == 100))) ||
        (first == 203 && second == 0 && third == 113)
      first != 0 && first < 224 && !special && !address.isLoopbackAddress &&
        !address.isLinkLocalAddress && !address.isSiteLocalAddress
    else
      val special = (first == 0x20 && ((second == 0x01 && (third < 2 ||
        (third == 0x0d && octets(3) == 0xb8))) || second == 0x02)) ||
        (first == 0x3f && second == 0xff && third < 0x10)
      (first & 0xe0) == 0x20 && !special && !address.isSiteLocalAddress

private[pandadb] final class BlobLoader(sources: BlobSources):
  def load(location: String, limit: Int): BlobContent =
    require(location.nonEmpty, "BLOB path or URL must be a nonempty string")
    try
      if !BlobLoader.schemePrefix.matcher(location).find() then
        require(!location.startsWith("//") && !location.startsWith("\\\\"), "expected a local BLOB path")
        fromFile(Path.of(location), limit)
      else
        val uri = try URI.create(location)
        catch case _: IllegalArgumentException => throw IllegalArgumentException("invalid BLOB URL")
        uri.getScheme.toLowerCase(Locale.ROOT) match
          case "file" => fromFile(fileUrlPath(uri), limit)
          case "http" | "https" => fromHttp(uri, limit)
          case _ => throw IllegalArgumentException("blob() accepts local paths and file, http and https URLs")
    catch
      case ex: IOException => throw IllegalArgumentException("BLOB source could not be read", ex)

  private def fileUrlPath(uri: URI): Path =
    require(!uri.isOpaque && uri.getRawQuery == null && uri.getRawFragment == null,
      "file BLOB URLs may not contain a query or fragment")
    val authority = Option(uri.getRawAuthority)
    require(authority.forall(value => value == "." || value.equalsIgnoreCase("localhost")),
      "expected a local file URL")
    val value = uri.getPath
    require(value.startsWith("/") && !value.startsWith("//"), "invalid file BLOB URL path")
    if authority.contains(".") then
      val relative = Path.of(value.substring(1))
      require(!relative.isAbsolute && relative.toString.nonEmpty, "file://./ requires a relative file path")
      relative
    else Path.of(new URI("file", null, value, null))

  private def fromFile(path: Path, limit: Int): BlobContent =
    require(sources.allowedFilePaths.nonEmpty, "no local file paths are allowed for blob()")
    val relative = !path.isAbsolute
    val base = sources.importDirectory
    val file = (if relative then base.resolve(path) else path).toRealPath()
    require(!relative || file.startsWith(base.toRealPath()), "relative BLOB path is outside blob_sources.import_dir")
    require(!sources.storageDirectory.exists(directory => file.startsWith(directory.toRealPath())),
      "BLOB cannot read PandaDB graph storage")
    require(sources.allowedFilePaths.exists { allowed =>
      try file.startsWith(allowed.toRealPath())
      catch case _: NoSuchFileException => false
    }, "BLOB path is outside blob_sources.allowed_file_paths")
    val content = Using.resource(Files.newDirectoryStream(file.getRoot)) {
      case root: SecureDirectoryStream[Path] => readLocalFile(root, file, 0, limit)
      case _ => throw IllegalArgumentException("local BLOB imports require a filesystem with secure directory access")
    }
    val detected = Option(Files.probeContentType(file))
    BlobContent(content, mimeType(detected, file.toString))

  // Walk from an open root without following links that may have changed since toRealPath.
  private def readLocalFile(parent: SecureDirectoryStream[Path], file: Path, index: Int, limit: Int): Array[Byte] =
    require(index < file.getNameCount, "BLOB path must identify a regular file")
    val name = file.getName(index)
    if index + 1 < file.getNameCount then
      Using.resource(parent.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
        child => readLocalFile(child, file, index + 1, limit)
      }
    else
      val attrs = parent.getFileAttributeView(name, classOf[BasicFileAttributeView], LinkOption.NOFOLLOW_LINKS)
        .readAttributes()
      require(attrs.isRegularFile, "BLOB path must identify a regular file")
      require(attrs.size() <= limit, "BLOB exceeds configured size limit")
      val options = java.util.Set.of[OpenOption](StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
      Using.resource(parent.newByteChannel(name, options)) { channel =>
        boundedRead(Channels.newInputStream(channel), limit)
      }

  private def fromHttp(initial: URI, limit: Int): BlobContent =
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
    val redirectCodes = Set(301, 302, 303, 307, 308)

    def checkDeadline(): Unit =
      require(System.nanoTime() - deadline < 0, "BLOB HTTP request timed out")

    def fetch(uri: URI, redirectsLeft: Int): BlobContent =
      checkDeadline()
      val origin = BlobOrigin.fromUrl(uri)
      val addresses = InetAddress.getAllByName(origin.host)
      require(sources.httpOrigins(origin) || addresses.forall(BlobLoader.isPublicAddress),
        s"BLOB HTTP origin '$origin' resolves to a non-public address and requires blob_sources.http_origins")
      checkDeadline()

      // Connect using exactly the addresses checked above, with the original host for TLS.
      val resolver = new InMemoryDnsResolver()
      resolver.add(origin.host, addresses*)
      val manager = PoolingHttpClientConnectionManagerBuilder.create().setDnsResolver(resolver)
        .setDefaultConnectionConfig(ConnectionConfig.custom()
          .setConnectTimeout(Timeout.ofSeconds(5)).setSocketTimeout(Timeout.ofSeconds(10)).build())
        .build()
      val request = new HttpGet(uri)
      request.setHeader("Accept-Encoding", "identity")
      val target = new HttpHost(origin.scheme, origin.host, origin.port)
      val result = Using.resource(HttpClients.custom().setConnectionManager(manager)
        .disableRedirectHandling().disableAutomaticRetries().disableContentCompression().build()) { client =>
        Using.resource(client.executeOpen(target, request, null)) { response =>
          try
            checkDeadline()
            val status = response.getCode
            if redirectCodes(status) then
              require(redirectsLeft > 0, "too many BLOB HTTP redirects")
              val location = Option(response.getFirstHeader("Location")).map(_.getValue)
                .getOrElse(throw IllegalArgumentException("BLOB redirect has no Location"))
              Left(uri.resolve(location))
            else
              require(status == 200, s"BLOB HTTP source returned status $status")
              val entity = Option(response.getEntity)
              val length = entity.fold(0L)(_.getContentLength)
              require(length <= limit, "BLOB exceeds configured size limit")
              val content = entity.fold(Array.emptyByteArray) { body =>
                boundedRead(body.getContent, limit, () => checkDeadline())
              }
              require(length < 0 || content.length == length, "BLOB HTTP response ended before its declared size")
              val contentType = Option(response.getFirstHeader("Content-Type")).map(_.getValue)
              Right(BlobContent(content, mimeType(contentType, uri.getPath)))
          finally request.cancel() // Close the connection before response cleanup can drain an unread body.
        }
      }
      result match
        case Left(next) => fetch(next, redirectsLeft - 1)
        case Right(blob) => blob

    fetch(initial, 4)

  private def boundedRead(input: InputStream, limit: Int, check: () => Unit = () => ()): Array[Byte] =
    val buffer = new Array[Byte](8192)
    val output = new ByteArrayOutputStream()
    var count = input.read(buffer, 0, Math.min(buffer.length, limit + 1))
    while count != -1 do
      check()
      require(output.size() + count <= limit, "BLOB exceeds configured size limit")
      output.write(buffer, 0, count)
      count = input.read(buffer, 0, Math.min(buffer.length, limit - output.size() + 1))
    check()
    output.toByteArray

  private def mimeType(detected: Option[String], name: String): String =
    val fallback = "application/octet-stream"
    detected.map(_.takeWhile(_ != ';').trim.toLowerCase(Locale.ROOT))
      .filter(value => BlobValue.isMimeType(value) && value != fallback)
      .orElse(Option(URLConnection.guessContentTypeFromName(name)).filter(BlobValue.isMimeType))
      .getOrElse(fallback)
