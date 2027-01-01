package pandadb

import com.fasterxml.jackson.databind.ObjectMapper
import java.net.{InetAddress, Socket, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.util.Base64
import org.neo4j.driver.{AuthTokens, GraphDatabase}
import scala.jdk.CollectionConverters.*
import scala.util.Using

import pandadb.plugins.face.{FaceMatchRule, FaceModel}
import pandadb.spi.Plugin

class BrowserSuite extends munit.FunSuite:
  test("the Browser is optional and defaults to an all-interface bind when enabled") {
    val config = Files.createTempFile("pandadb-browser-config-", ".yaml")
    try
      val disabled = Configuration.load(Files.writeString(config, "{}"))
      assertEquals(disabled.browser, BrowserConfig(false, None, 8891))
      val enabled = Configuration.load(Files.writeString(config, "browser: {enabled: true}"))
      assertEquals(enabled.browser, BrowserConfig(true, None, 8891))
      val specific = Configuration.load(Files.writeString(config,
        "browser: {enabled: true, host: '127.0.0.2', port: 8765}"))
      assertEquals(specific.browser, BrowserConfig(true, Some(InetAddress.getByName("127.0.0.2")), 8765))
      intercept[IllegalArgumentException] {
        Configuration.load(Files.writeString(config, "browser: {enabled: true, host: 'example.org'}"))
      }
    finally Files.deleteIfExists(config)
  }

  test("a wildcard listener accepts its own IP and origin, reusing Bolt credentials when supplied") {
    Using.resource(GraphDatabase.driver("bolt://127.0.0.1:1", AuthTokens.none())) { driver =>
      Using.resource(new BrowserServer(driver, 0, None, Some("operator" -> "test-password"))) { browser =>
        val client = HttpClient.newHttpClient()
        val token = Base64.getEncoder.encodeToString("operator:test-password".getBytes(UTF_8))
        val headers = s"Basic $token"
        val local = s"http://127.0.0.1:${browser.listeningPort}"
        def get(url: String, auth: Boolean) =
          val builder = HttpRequest.newBuilder(URI.create(url))
          if auth then builder.header("Authorization", headers)
          client.send(builder.build(), HttpResponse.BodyHandlers.ofString()).statusCode()

        assertEquals(get(local, false), 401)
        assertEquals(get(local, true), 200)
        val post = HttpRequest.newBuilder(URI.create(s"$local/api/query"))
          .header("Content-Type", "text/plain; charset=utf-8").header("Authorization", headers)
          .POST(HttpRequest.BodyPublishers.ofString(""))
        assertEquals(client.send(post.header("Origin", "http://example.org").build(),
          HttpResponse.BodyHandlers.discarding()).statusCode(), 403)

        Using.resource(new Socket("127.0.0.1", browser.listeningPort)) { socket =>
          socket.setSoTimeout(5000)
          val request = s"GET / HTTP/1.1\r\nHost: example.org:${browser.listeningPort}\r\nAuthorization: $headers\r\nConnection: close\r\n\r\n"
          socket.getOutputStream.write(request.getBytes(UTF_8))
          val response = new String(socket.getInputStream.readAllBytes(), UTF_8)
          assert(response.startsWith("HTTP/1.1 403"), response)
        }
      }
    }
  }

  test("the Browser renders installed capabilities without a database metadata request") {
    val from = Endpoint("Event", "image")
    val to = Endpoint("Person", "portrait")
    val faces = new FaceModel:
      override val version = "fixture"
      override def extract(image: Array[Byte]): Vector[Vector[Double]] = Vector.empty
    val plugin = new Plugin:
      override val relationships = Vector(new FaceMatchRule(faces))
    val plugins = Plugins(Vector(plugin))
    val rules = Vector(
      RelationRule("CONTAINS", from, to, "face_match", Map("threshold" -> 0.36)),
      RelationRule("EXAMPLE", from, to, "face_match", Map("threshold" -> 0.36), Some("匹配 <参考照> & 原图"))
    )
    Using.resource(GraphDatabase.driver("bolt://127.0.0.1:1", AuthTokens.none())) { driver =>
      Using.resource(new BrowserServer(driver, 0, capabilities = Some(BrowserServer.capabilities(new DerivedRelations(rules, plugins), plugins, readOnly = false)))) { browser =>
        val client = HttpClient.newHttpClient()
        val request = HttpRequest.newBuilder(URI.create(browser.origin + "/")).build()
        val page = client.send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(page.statusCode(), 200)
        assert(page.body().contains(">BLOB</button>"))
        assert(page.body().contains(">CONTAINS</button>"))
        assert(page.body().contains(">扩展属性类型</h2>"))
        assert(page.body().contains("暂无已加载的扩展属性类型"))
        assert(!page.body().contains(">IMAGE</button>"))
        assert(page.body().contains("比对照片中的人脸与目标参考照"))
        assert(page.body().contains("匹配 &lt;参考照&gt; &amp; 原图"))
        assert(page.body().contains("BLOB.bytes(&#39;text/plain&#39;, $data)"))
        assert(page.body().contains("MATCH (a:Event)-[:CONTAINS]-&gt;(b:Person)"))
        assert(!page.body().contains(">DNA</button>"))
        assert(page.body().contains("填入查询框"))
      }
    }
  }

  test("Browser previews BLOB results and properties without including original bytes in query JSON") {
    val directory = Files.createTempDirectory("pandadb-browser-test-")
    try
      val imports = Files.createDirectory(directory.resolve("imports"))
      val raw = Array[Byte](1, 2, 3, 4, 5)
      Files.write(imports.resolve("portrait.png"), raw)
      Files.writeString(imports.resolve("page.html"), "<script>alert(1)</script>")
      val engine = new QueryEngine(new DerivedRelations(Vector.empty), BlobSources(imports))
      val config = BoltConfig(InetAddress.getByName("127.0.0.1"), 0)
      Using.resource(new Storage(directory.resolve("db"), 4096)) { storage =>
        Using.resource(new BoltServer(config, storage, engine)) { server =>
          val uri = s"bolt://127.0.0.1:${server.port}"
          Using.resource(GraphDatabase.driver(uri, AuthTokens.none())) { driver =>
            Using.resource(new BrowserServer(driver, 0)) { browser =>
              val client = HttpClient.newHttpClient()
              val json = new ObjectMapper()
              def request(path: String) = HttpRequest.newBuilder(URI.create(browser.origin + path))
              def read(builder: HttpRequest.Builder) =
                client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
              def query(cypher: String, origin: String = browser.origin, example: Option[String] = None) =
                val builder = request("/api/query").header("Origin", origin).header("Content-Type", "text/plain; charset=utf-8")
                example.foreach(id => builder.header("X-PandaDB-Example", id))
                read(builder.POST(HttpRequest.BodyPublishers.ofString(cypher)))

              val page = read(request("/"))
              assertEquals(page.statusCode(), 200)
              assert(new String(page.body(), UTF_8).contains("PandaDB Browser"))
              assertEquals(query("CREATE (:Photo)", "https://example.org").statusCode(), 403)
              assertEquals(query("RETURN 1; RETURN 2").statusCode(), 400)
              assertEquals(query("RETURN pandadb_capabilities()").statusCode(), 400)
              assertEquals(query(BrowserServer.blobExample.example).statusCode(), 400)
              assertEquals(query("RETURN 1", example = Some("1000")).statusCode(), 400)
              val example = query(BrowserServer.blobExample.example, example = Some("0"))
              assertEquals(example.statusCode(), 200, new String(example.body(), UTF_8))
              val exampleValue = json.readTree(example.body()).path("rows").get(0).get(0)
              assertEquals(exampleValue.path("mimeType").asText(), "text/plain")
              assertEquals(new String(read(request(exampleValue.path("url").asText())).body(), UTF_8), "PandaDB Browser preview")
              val removedByteLiteral = query("RETURN x'4869'")
              assertEquals(removedByteLiteral.statusCode(), 400)
              assert(new String(removedByteLiteral.body(), UTF_8).contains("Cypher syntax"))
              val oldConstructor = query("RETURN blob('portrait.png')")
              assertEquals(oldConstructor.statusCode(), 400)
              assert(new String(oldConstructor.body(), UTF_8).contains("unsupported expression"))
              val reply = query("CREATE (n:Photo {`source-image`:BLOB.load('portrait.png')}) RETURN n, n.`source-image` AS raw")
              assertEquals(reply.statusCode(), 200, new String(reply.body(), UTF_8))
              val row = json.readTree(reply.body()).path("rows").get(0)
              val property = row.get(0).path("properties").path("source-image")
              val direct = row.get(1)
              for blob <- Vector(property, direct) do
                assertEquals(blob.get("mimeType").asText(), "image/png")
                assertEquals(blob.get("size").asInt(), raw.length)
                assert(!blob.has("content"))
                val response = read(request(blob.get("url").asText()).header("Range", "bytes=1-3"))
                assertEquals(response.statusCode(), 206)
                assertEquals(response.body().toVector, raw.slice(1, 4).toVector)
                assertEquals(response.headers().firstValue("Content-Type").orElse(""), "image/png")

              val htmlReply = query("RETURN BLOB.load('page.html') AS html")
              val htmlPath = json.readTree(htmlReply.body()).path("rows").get(0).get(0).path("url").asText()
              val download = read(request(htmlPath))
              assertEquals(download.statusCode(), 200)
              assertEquals(download.headers().firstValue("Content-Type").orElse(""), "application/octet-stream")
              assert(download.headers().firstValue("Content-Disposition").orElse("").startsWith("attachment"))
              val forbidden = query(s"RETURN BLOB.load('${imports.resolve("portrait.png")}') AS image")
              assertEquals(forbidden.statusCode(), 400)
              assert(new String(forbidden.body(), UTF_8).contains("requires a relative path"))
            }
            Using.resource(new BrowserServer(driver, 0, readOnly = true)) { demo =>
              val client = HttpClient.newHttpClient()
              def query(cypher: String) =
                client.send(HttpRequest.newBuilder(URI.create(s"${demo.origin}/api/query"))
                  .header("Origin", demo.origin).header("Content-Type", "text/plain; charset=utf-8")
                  .POST(HttpRequest.BodyPublishers.ofString(cypher)).build(), HttpResponse.BodyHandlers.ofString())
              val saved = query("MATCH (p:Photo) RETURN p.`source-image`")
              assertEquals(saved.statusCode(), 200, saved.body())
              assert(saved.body().contains("image/png"))
              assertEquals(query("CREATE (:Photo)").statusCode(), 400)
              assertEquals(query("RETURN [BLOB.load('portrait.png')]").statusCode(), 400)
              assertEquals(query("RETURN BLOB.bytes('text/plain', $data)").statusCode(), 400)
              val constructor = query("RETURN [IMAGE.load('portrait.png')]")
              assertEquals(constructor.statusCode(), 400)
              assert(constructor.body().contains("plugin constructors are disabled"))
              assertEquals(query("MATCH (p:Photo) WHERE EXISTS { MATCH (:Photo {f:BLOB.load('portrait.png')}) } RETURN p")
                .statusCode(), 400)
              assertEquals(query("RETURN 'BLOB.load() is a literal'").statusCode(), 200)
              assertEquals(query("MATCH (a), (b), (c), (d), (e) RETURN a").statusCode(), 400)
              assertEquals(query("RETURN 1 LIMIT 26").statusCode(), 400)
            }
          }
        }
      }
    finally
      Using.resource(Files.walk(directory)) { files =>
        files.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists)
      }
  }
