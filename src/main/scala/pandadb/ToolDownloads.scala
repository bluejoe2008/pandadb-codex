package pandadb

import java.io.{IOException, InputStream}
import java.net.{ConnectException, ProxySelector, SocketTimeoutException, URI, URISyntaxException}
import java.util.Locale
import javax.net.ssl.SSLHandshakeException
import org.apache.hc.client5.http.auth.{AuthScope, UsernamePasswordCredentials}
import org.apache.hc.client5.http.classic.methods.HttpGet
import org.apache.hc.client5.http.config.ConnectionConfig
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider
import org.apache.hc.client5.http.impl.classic.HttpClients
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder
import org.apache.hc.client5.http.impl.routing.SystemDefaultRoutePlanner
import org.apache.hc.core5.http.{ConnectionClosedException, HttpHost, NoHttpResponseException}
import org.apache.hc.core5.util.Timeout
import scala.util.Using

private[pandadb] object ToolDownloads:
  def read[A](url: URI, timeoutMillis: Int)(consume: InputStream => A): A =
    def attempt(retriesLeft: Int): A =
      try transfer(url, timeoutMillis)(consume)
      catch
        case error: IOException =>
          val retry = error match
            case _: ConnectException | _: SocketTimeoutException | _: ConnectionClosedException | _: NoHttpResponseException => true
            case handshake: SSLHandshakeException => handshake.getCause.isInstanceOf[java.io.EOFException]
            case _ => false
          if retriesLeft == 0 || !retry then throw IOException(s"download failed for $url: ${error.getMessage}", error)
          Thread.sleep(500L)
          attempt(retriesLeft - 1)
    attempt(3)

  private def transfer[A](url: URI, timeoutMillis: Int)(consume: InputStream => A): A =
    val systemProxy = sys.props.contains("https.proxyHost")
    val proxyUri = Option.unless(systemProxy)(environmentProxy(url)).flatten
    val timeout = Timeout.ofMilliseconds(timeoutMillis)
    val manager = PoolingHttpClientConnectionManagerBuilder.create()
      .setDefaultConnectionConfig(ConnectionConfig.custom()
        .setConnectTimeout(Timeout.ofSeconds(10)).setSocketTimeout(timeout).build())
      .build()
    val builder = HttpClients.custom().setConnectionManager(manager)
    if systemProxy then builder.setRoutePlanner(new SystemDefaultRoutePlanner(ProxySelector.getDefault))
    proxyUri.foreach { proxy =>
      val host = new HttpHost(proxy.getScheme, proxy.getHost, proxy.getPort)
      builder.setProxy(host)
      Option(proxy.getUserInfo).foreach { credentials =>
        val parts = credentials.split(":", 2)
        val password = parts.lift(1).getOrElse("").toCharArray
        val provider = new BasicCredentialsProvider()
        provider.setCredentials(new AuthScope(host), new UsernamePasswordCredentials(parts(0), password))
        builder.setDefaultCredentialsProvider(provider)
      }
    }

    Using.resource(builder.build()) { client =>
      val request = new HttpGet(url)
      val target = new HttpHost(url.getScheme, url.getHost, url.getPort)
      Using.resource(client.executeOpen(target, request, null)) { response =>
        try
          val status = response.getCode
          if status != 200 then throw IOException(s"HTTP $status downloading $url")
          val entity = Option(response.getEntity).getOrElse(throw IOException(s"empty download from $url"))
          consume(entity.getContent)
        finally request.cancel()
      }
    }

  private def environmentProxy(url: URI): Option[URI] =
    def setting(key: String): Option[String] =
      sys.env.get(key.toLowerCase(Locale.ROOT)).orElse(sys.env.get(key)).filter(_.nonEmpty)

    val host = url.getHost.toLowerCase(Locale.ROOT)
    val authority = s"$host:${if url.getPort == -1 then 443 else url.getPort}"
    val bypass = setting("NO_PROXY").exists(_.split(',').iterator.map(_.trim.toLowerCase(Locale.ROOT))
      .filter(_.nonEmpty).map(_.stripPrefix(".")).exists { suffix =>
        suffix == "*" || host == suffix || host.endsWith(s".$suffix") || authority == suffix ||
          authority.endsWith(s".$suffix")
      })

    setting("HTTPS_PROXY").filterNot(_ => bypass).map { value =>
      val proxy = try new URI(if value.contains("://") then value else s"http://$value")
      catch case _: URISyntaxException => throw IllegalArgumentException("invalid HTTPS_PROXY URL")
      require(Set("http", "https")(proxy.getScheme) && proxy.getHost != null,
        "HTTPS_PROXY must identify an HTTP or HTTPS proxy")
      proxy
    }
