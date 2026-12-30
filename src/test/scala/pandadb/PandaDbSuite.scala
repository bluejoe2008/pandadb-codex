package pandadb

import com.sun.net.httpserver.HttpServer
import java.net.{InetAddress, InetSocketAddress}
import java.nio.file.{Files, Path}
import org.neo4j.driver.{AuthTokens, Config, GraphDatabase, Session}
import org.neo4j.driver.exceptions.ClientException
import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*
import scala.util.Using

class PandaDbSuite extends munit.FunSuite:
  private val rule = RelationRule("DEPICTS", Endpoint("Photo", "image"), Endpoint("Person", "portrait"), 0.9)
  private val local = BoltConfig(InetAddress.getLoopbackAddress, 0)
  private val maxBlob = 8 * 1024 * 1024

  private class TestFaces extends FaceModel:
    val version: String = "fixture-1"
    val calls: ArrayBuffer[Int] = ArrayBuffer.empty
    override def extract(image: Array[Byte]): Vector[Vector[Double]] = synchronized {
      calls += image.head.toInt
      image.head match
        case 1 => Vector(Vector(1.0, 0.0))
        case 2 => Vector(Vector(0.0, 1.0))
        case 3 => Vector(Vector(1.0, 0.0), Vector(0.0, -1.0))
        case _ => Vector.empty
    }

  private def temp[A](run: Path => A): A =
    val path = Files.createTempDirectory("pandadb-test-")
    try run(path)
    finally Using.resource(Files.walk(path))(_.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists))

  private def blob(data: Array[Byte]): BlobContent = BlobContent(data, "image/jpeg")

  private def call(
      storage: Storage, engine: QueryEngine, text: String, args: Map[String, Any] = Map.empty
  ): QueryResult =
    val stmt = engine.parse(text)
    Using.resource(storage.begin(stmt.writes)) { tx =>
      val result = engine.execute(tx, stmt, args)
      tx.commit()
      result
    }

  private def occurs(storage: Storage, engine: QueryEngine, person: String): Boolean =
    call(storage, engine,
      "MATCH (a:Photo {id:'group'}), (p:Person {id:$person}) RETURN EXISTS { MATCH (a)-[:DEPICTS]->(p) } AS appears",
      Map("person" -> person)
    ).rows.head.head.asInstanceOf[Boolean]

  test("BLOB properties, graph-restricted inference, changes and durable feature reuse") {
    temp { directory =>
      val firstModel = new TestFaces()
      val engine = new QueryEngine(new DerivedRelations(Vector(rule), Some(firstModel)))
      Using.resource(new Storage(directory, maxBlob)) { storage =>
        call(storage, engine,
          "CREATE (o:Organization {id:'office'}), (p:Person {id:'target', portrait:$one})" +
            "-[:WORKS_AT]->(o), (:Person {id:'other', portrait:$two}), (:Photo {id:'group', image:$group})",
          Map("one" -> blob(Array[Byte](1)), "two" -> blob(Array[Byte](2)), "group" -> blob(Array[Byte](3))))
        assert(firstModel.calls.isEmpty)
        val scoped = call(storage, engine,
          "MATCH (a:Photo {id:'group'})-[:DEPICTS]->(p:Person)-[:WORKS_AT]->(:Organization {id:'office'}) RETURN p.id"
        )
        assertEquals(scoped.rows, Vector(Vector("target")))
        assertEquals(firstModel.calls.toVector, Vector(3, 1))
        assert(occurs(storage, engine, "target"))
        assert(!occurs(storage, engine, "other"))
        assertEquals(firstModel.calls.toVector, Vector(3, 1, 2))
        call(storage, engine, "MATCH (p:Person {id:'target'}) SET p.portrait = $portrait",
          Map("portrait" -> blob(Array[Byte](2))))
        assert(!occurs(storage, engine, "target"))
        assertEquals(firstModel.calls.toVector, Vector(3, 1, 2, 2))
      }
      val secondModel = new TestFaces()
      Using.resource(new Storage(directory, maxBlob)) { storage =>
        val reopened = new QueryEngine(new DerivedRelations(Vector(rule), Some(secondModel)))
        assert(!occurs(storage, reopened, "target"))
        assert(secondModel.calls.isEmpty)
      }
    }
  }

  test("1,000 people and 1,000 photos with the organization filter before inference") {
    temp { directory =>
      val model = new TestFaces()
      val engine = new QueryEngine(new DerivedRelations(Vector(rule), Some(model)))
      Using.resource(new Storage(directory, maxBlob)) { storage =>
        val people = Vector.tabulate(1000)(id =>
          Map("id" -> s"P$id", "portrait" -> blob(Array(if id == 999 then 1.toByte else 2.toByte)))
        )
        val photos = Vector.tabulate(1000)(id =>
          Map("id" -> s"M$id", "image" -> blob(Array[Byte](3)))
        )
        call(storage, engine, "UNWIND $rows AS r CREATE (:Person {id:r.id, portrait:r.portrait})", Map("rows" -> people))
        call(storage, engine, "UNWIND $rows AS r CREATE (:Photo {id:r.id, image:r.image})", Map("rows" -> photos))
        call(storage, engine, "MATCH (p:Person {id:'P999'}) CREATE (p)-[:WORKS_AT]->(:Organization {id:'office'})")
        val matches = call(storage, engine,
          "MATCH (a:Photo {id:'M999'})-[:DEPICTS]->(p:Person)-[:WORKS_AT]->(:Organization {id:'office'}) RETURN p.id")
        assertEquals(matches.rows, Vector(Vector("P999")))
        assertEquals(model.calls.toVector, Vector(3, 1))
        val unscopedSyntax = call(storage, engine,
          "MATCH (a:Photo {id:'M998'})-[:DEPICTS]->(p:Person) WHERE p.id = 'P999' RETURN p.id")
        assertEquals(unscopedSyntax.rows, Vector(Vector("P999")))
        assertEquals(model.calls.toVector, Vector(3, 1, 3))
      }
    }
  }

  test("shared BLOB references survive updates and open snapshots survive reclamation") {
    temp { directory =>
      val engine = new QueryEngine(new DerivedRelations(Vector.empty, None))
      Using.resource(new Storage(directory, maxBlob)) { storage =>
        call(storage, engine, "CREATE (:Photo {id:'first', image:$image})",
          Map("image" -> blob(Array[Byte](1, 2, 3))))
        call(storage, engine,
          "MATCH (a:Photo {id:'first'}) CREATE (:Photo {id:'second', image:a.image})")
        Using.resource(storage.begin(writable = false)) { before =>
          val ref = before.nodes(Some("Photo"), Some("first")).next().properties("image").asInstanceOf[BlobRef]
          call(storage, engine, "MATCH (a:Photo {id:'first'}) DELETE a")
          Using.resource(storage.begin(writable = false)) { afterFirstDelete =>
            assertEquals(afterFirstDelete.blob(ref).toVector, Vector[Byte](1, 2, 3))
          }
          call(storage, engine, "MATCH (a:Photo {id:'second'}) DELETE a")
          Using.resource(storage.begin(writable = false)) { afterLastDelete =>
            intercept[IllegalStateException](afterLastDelete.blob(ref))
          }
          assertEquals(before.blob(ref).toVector, Vector[Byte](1, 2, 3))
        }
      }
    }
  }

  test("Neo4j Java driver imports a large BLOB by URL, rejects a BLOB map and supports rollback") {
    temp { directory =>
      val imports = Files.createDirectory(directory.resolve("imports"))
      val engine = new QueryEngine(new DerivedRelations(Vector.empty, None), BlobSources(allowedFilePaths = Vector(imports)))
      Using.resource(new Storage(directory.resolve("data"), maxBlob)) { storage =>
        Using.resource(new BoltServer(local, storage, engine)) { server =>
          def connect[A](scheme: String)(run: Session => A): A =
            val config = Config.builder().withFetchSize(1).build()
            Using.resource(GraphDatabase.driver(s"$scheme://127.0.0.1:${server.port}", AuthTokens.none(), config)) { driver =>
              driver.verifyConnectivity()
              Using.resource(driver.session())(run)
            }

          val raw = Array.tabulate[Byte](2 * 1024 * 1024 + 17)(_.toByte)
          val url = Files.write(imports.resolve("portrait.jpg"), raw).toUri.toString
          connect("bolt") { session =>
            session.run("CREATE (:Person {id:'p', portrait:blob($url)})", Map[String, Object]("url" -> url).asJava)
              .consume()
            val stored = session.run("MATCH (p:Person {id:'p'}) RETURN p.portrait AS portrait").single()
              .get("portrait")
            assertEquals(stored.get("mimeType").asString(), "image/jpeg")
            assert(java.util.Arrays.equals(stored.get("content").asByteArray(), raw))
            val node = session.run("MATCH (p:Person {id:'p'}) RETURN p").single().get("p").asNode()
            assertEquals(node.get("id").asString(), "p")
            assert(!node.get("portrait").containsKey("content"))
            Using.resource(session.beginTransaction()) { tx =>
              tx.run("CREATE (:Person {id:'temporary'})").consume()
              assertEquals(tx.run("MATCH (p:Person) RETURN count(p) AS count").single().get("count").asLong(), 2L)
              tx.rollback()
            }
            val oldMap = Map[String, Object](
              "$type" -> "BLOB", "content" -> Array[Byte](1), "mimeType" -> "image/jpeg"
            ).asJava
            val error = intercept[ClientException] {
              session.run("CREATE (:Person {portrait:$portrait})",
                Map[String, Object]("portrait" -> oldMap).asJava).consume()
            }
            assert(error.getMessage.contains("unsupported graph property value"))
            assertEquals(session.run("MATCH (p:Person) RETURN count(p) AS count").single().get("count").asLong(), 1L)
            session.run("UNWIND [1,2,3] AS n RETURN n ORDER BY n DESC").list().asScala.toVector
              .zip(Vector(3L, 2L, 1L)).foreach((record, expected) => assertEquals(record.get("n").asLong(), expected))
          }
          connect("neo4j") { session =>
            assertEquals(session.run("RETURN true AS connected").single().get("connected").asBoolean(), true)
          }
        }
      }
    }
  }

  test("blob(file URL) stores the bytes and MIME type and supports derived relationships") {
    temp { directory =>
      val imports = Files.createDirectory(directory.resolve("imports"))
      val portrait = Files.write(imports.resolve("reference portrait.jpg"), Array[Byte](1))
      val photo = Files.write(imports.resolve("group.png"), Array[Byte](3))
      val outside = Files.write(directory.resolve("outside.png"), Array[Byte](1))
      val linked = Files.createSymbolicLink(imports.resolve("outside.png"), outside)
      val config = Files.writeString(directory.resolve("pandadb.yaml"),
        "storage:\n  max_blob_bytes: 8\nblob_sources:\n  import_dir: imports\n")
      val options = Configuration.load(config)
      val engine = new QueryEngine(new DerivedRelations(Vector(rule), Some(new TestFaces())), options.blobSources)
      val urls = Map("portrait" -> portrait.toUri.toString, "photo" -> photo.toUri.toString)

      Using.resource(new Storage(options.directory, options.maxBlobBytes)) { storage =>
        val callResult = call(storage, engine,
          "WITH blob($portrait) AS portrait CREATE (:Person {id:'target', portrait:portrait}), " +
            "(:Photo {id:'group', image:blob($photo)})",
          urls)
        assertEquals(callResult.stats("nodes-created"), 2)
        assert(occurs(storage, engine, "target"))
        val result = call(storage, engine, "RETURN blob($photo).mimeType AS mime", urls)
        assertEquals(result.rows, Vector(Vector("image/png")))

        val error = intercept[IllegalArgumentException] {
          call(storage, engine, "MATCH (p:Person {id:'target'}) SET p.portrait = blob($url)",
            Map("url" -> linked.toUri.toString))
        }
        assert(error.getMessage.contains("blob_sources.allowed_file_paths"))
        assert(occurs(storage, engine, "target"))
      }

      Files.delete(portrait)
      Files.delete(photo)
      Using.resource(new Storage(options.directory, options.maxBlobBytes)) { storage =>
        val value = call(storage, engine, "MATCH (a:Photo {id:'group'}) RETURN a.image")
          .rows.head.head.asInstanceOf[Map[String, Any]]
        assertEquals(value("$type"), "BLOB")
        assertEquals(value("mimeType"), "image/png")
        assertEquals(value("content").asInstanceOf[Array[Byte]].toVector, Vector[Byte](3))
      }
    }
  }

  test("local BLOB paths use the data directory and require an allowed resolved path") {
    temp { directory =>
      val data = Files.createDirectory(directory.resolve("blob-import"))
      val config = directory.resolve("pandadb.yaml")
      val defaults = Configuration.load(Files.writeString(config, "{}"))
      assertEquals(defaults.blobSources.importDirectory, data)
      assertEquals(defaults.blobSources.allowedFilePaths, Vector(data))
      assertEquals(defaults.directory, directory.resolve("data"))
      val graph = Files.createDirectory(defaults.directory)

      Files.write(data.resolve("abc.jpg"), Array[Byte](9))
      Files.write(data.resolve("a #%.jpg"), Array[Byte](8))
      val defaultLoader = new BlobLoader(defaults.blobSources)
      for path <- Vector("abc.jpg", "./abc.jpg", "file://./abc.jpg", data.resolve("abc.jpg").toString) do
        assertEquals(defaultLoader.load(path, 8).content.toVector, Vector[Byte](9), path)
      for path <- Vector("a #%.jpg", "file://./a%20%23%25.jpg") do
        assertEquals(defaultLoader.load(path, 8).content.toVector, Vector[Byte](8), path)

      val media = Files.createDirectory(directory.resolve("media"))
      val external = Files.createDirectory(directory.resolve("external"))
      val approved = Files.write(external.resolve("approved.jpg"), Array[Byte](7))
      val privateFile = Files.write(external.resolve("private.jpg"), Array[Byte](6))
      val graphFile = Files.writeString(graph.resolve("CURRENT"), "graph metadata")
      val photo = Files.write(media.resolve("abc.jpg"), Array[Byte](5))
      Files.createSymbolicLink(media.resolve("outside"), external)
      val settings = Configuration.load(Files.writeString(config,
        """blob_sources:
          |  import_dir: media
          |  allowed_file_paths: [media, external/approved.jpg, data]
          |""".stripMargin))
      val loader = new BlobLoader(settings.blobSources)
      for path <- Vector("abc.jpg", photo.toString, photo.toUri.toString) do
        assertEquals(loader.load(path, 8).content.toVector, Vector[Byte](5), path)
      assertEquals(loader.load(approved.toString, 8).content.toVector, Vector[Byte](7))
      for (path, reason) <- Vector(
        "../external/approved.jpg" -> "outside blob_sources.import_dir",
        "file://./%2e%2e/external/approved.jpg" -> "outside blob_sources.import_dir",
        "outside/approved.jpg" -> "outside blob_sources.import_dir",
        privateFile.toString -> "outside blob_sources.allowed_file_paths",
        media.resolve("outside/private.jpg").toString -> "outside blob_sources.allowed_file_paths",
        "file://remote.example/abc.jpg" -> "expected a local file URL",
        "file://./abc.jpg?arg=1" -> "may not contain a query or fragment",
        "file://./abc.jpg#photo" -> "may not contain a query or fragment",
        graphFile.toString -> "cannot read PandaDB graph storage",
        media.toString -> "must identify a regular file"
      ) do
        val error = intercept[IllegalArgumentException](loader.load(path, 8))
        assert(error.getMessage.contains(reason), s"$path: " + error.getMessage)

      val disabled = Configuration.load(Files.writeString(config, "blob_sources:\n  allowed_file_paths: []\n"))
      val error = intercept[IllegalArgumentException](new BlobLoader(disabled.blobSources).load("abc.jpg", 8))
      assert(error.getMessage.contains("no local file paths are allowed"))
    }
  }

  test("public BLOB addresses exclude local and special-use IPv4 and IPv6 ranges") {
    for ip <- Vector("8.8.8.8", "1.1.1.1", "2606:4700::1111", "2a00:1450::1") do
      assert(BlobLoader.isPublicAddress(InetAddress.getByName(ip)), ip)
    for ip <- Vector(
      "0.0.0.0", "10.0.0.1", "100.64.0.1", "127.0.0.1", "169.254.169.254",
      "172.16.0.1", "192.0.2.1", "192.168.1.1", "198.18.0.1", "203.0.113.1",
      "224.0.0.1", "255.255.255.255", "::1", "::ffff:127.0.0.1", "64:ff9b::a00:1",
      "2001:db8::1", "2002:a00:1::1", "3fff::1", "fc00::1", "fe80::1", "ff02::1"
    ) do
      assert(!BlobLoader.isPublicAddress(InetAddress.getByName(ip)), ip)
  }

  test("blob(http URL) supports redirects and oversized or failed imports leave the database unchanged") {
    temp { directory =>
      val source = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      val origin = s"http://127.0.0.1:${source.getAddress.getPort}"
      def register(path: String, status: Int, body: Array[Byte], chunked: Boolean = false): Unit =
        source.createContext(path, exchange => {
          try
            exchange.getResponseHeaders.add("Content-Type", "image/jpeg; charset=UTF-8")
            exchange.sendResponseHeaders(status, if chunked then 0 else body.length.toLong)
            exchange.getResponseBody.write(body)
          finally exchange.close()
        })
      register("/photo", 200, Array[Byte](9, 7, 5))
      register("/large", 200, Array.fill[Byte](20)(1), chunked = true)
      register("/missing", 404, Array[Byte](0))
      def redirect(path: String, location: String): Unit =
        source.createContext(path, exchange => {
          try
            exchange.getResponseHeaders.add("Location", location)
            exchange.sendResponseHeaders(302, -1)
          finally exchange.close()
        })
      redirect("/redirect", "/photo")
      redirect("/other", s"http://localhost:${source.getAddress.getPort}/photo")
      source.start()

      try
        val denied = intercept[IllegalArgumentException] {
          new BlobLoader(BlobSources()).load(origin + "/photo", 8)
        }
        assert(denied.getMessage.contains(s"BLOB HTTP origin '$origin' resolves to a non-public address"))

        val config = BlobSources(httpOrigins = Set(BlobOrigin.parse(origin)))
        val engine = new QueryEngine(new DerivedRelations(Vector.empty, None), config)
        Using.resource(new Storage(directory, 8)) { storage =>
          Using.resource(new BoltServer(local, storage, engine)) { server =>
            Using.resource(GraphDatabase.driver(s"bolt://127.0.0.1:${server.port}", AuthTokens.none())) { driver =>
              Using.resource(driver.session()) { session =>
                session.run("CREATE (:Photo {id:'photo'})").consume()
                val reply = session.run(
                  "MATCH (p:Photo {id:'photo'}) SET p.image = blob($url) RETURN p.image AS image",
                  Map[String, Object]("url" -> (origin + "/redirect")).asJava
                ).single().get("image")
                assertEquals(reply.get("mimeType").asString(), "image/jpeg")
                assertEquals(reply.get("content").asByteArray().toVector, Vector[Byte](9, 7, 5))

                for (path, message) <- Vector(
                  "/large" -> "size limit",
                  "/missing" -> "status 404",
                  "/other" -> s"BLOB HTTP origin 'http://localhost:${source.getAddress.getPort}' resolves to a non-public address"
                ) do
                  val error = intercept[ClientException] {
                    session.run("CREATE (:Photo {id:'should-rollback'}), (:Photo {image:blob($url)})",
                      Map[String, Object]("url" -> (origin + path)).asJava).consume()
                  }
                  assert(error.getMessage.contains(message), error.getMessage)
                assertEquals(session.run("MATCH (p:Photo) RETURN count(p) AS n").single().get("n").asLong(), 1L)
              }
            }
          }
        }
      finally source.stop(0)
    }
  }

  test("Scala BlobValue writes URL and byte values over Bolt") {
    temp { directory =>
      val imports = Files.createDirectory(directory.resolve("imports"))
      Files.write(imports.resolve("reference.png"), Array[Byte](1, 2))
      val sources = BlobSources(importDirectory = imports, allowedFilePaths = Vector(imports))
      val engine = new QueryEngine(new DerivedRelations(Vector.empty, None), sources)
      Using.resource(new Storage(directory.resolve("data"), 8)) { storage =>
        Using.resource(new BoltServer(local, storage, engine)) { server =>
          Using.resource(GraphDatabase.driver(s"bolt://127.0.0.1:${server.port}", AuthTokens.none())) { driver =>
            Using.resource(driver.session()) { session =>
              val created = session.run(PandaDB.query(
                "CREATE (p:Person {id:$id, portrait:$portrait}) RETURN p.portrait AS portrait",
                Map("id" -> "P1", "portrait" -> BlobValue("file://./reference.png"))
              )).single().get("portrait")
              assertEquals(created.get("content").asByteArray().toVector, Vector[Byte](1, 2))
              assertEquals(created.get("mimeType").asString(), "image/png")

              val bytes = Array[Byte](3, 4, 5)
              val portrait = BlobValue("image/jpeg", bytes)
              bytes(0) = 99.toByte
              val query =
                """// $portrait and $`new-photo` are only comments here.
                  |MATCH (p:Person {id:$id})
                  |SET p.portrait = $ /* imported reference */ `new-photo`
                  |RETURN p.portrait AS portrait, $`new-photo`.size AS size,
                  |       '$`new-photo`' AS literal, $pandadbBlobMimeType0 AS existing
                  |""".stripMargin
              val updated = session.run(PandaDB.query(query, Map(
                "id" -> "P1", "new-photo" -> portrait, "pandadbBlobMimeType0" -> "kept"
              ))).single()
              assertEquals(updated.get("portrait").get("content").asByteArray().toVector, Vector[Byte](3, 4, 5))
              assertEquals(updated.get("portrait").get("mimeType").asString(), "image/jpeg")
              assertEquals(updated.get("size").asLong(), 3L)
              assertEquals(updated.get("literal").asString(), "$`new-photo`")
              assertEquals(updated.get("existing").asString(), "kept")
              assertEquals(ShellTable.formatValue(updated.get("portrait")), "BLOB (image/jpeg, 3 bytes)")
              val nested = session.run(
                "MATCH (p:Person {id:'P1'}) RETURN {items: [p.portrait, 7]} AS result"
              ).single().get("result")
              assertEquals(ShellTable.formatValue(nested), "{items: [BLOB (image/jpeg, 3 bytes), 7]}")
              val ordinary = session.run("RETURN {content: [1, 'text', null]} AS result").single().get("result")
              assertEquals(ShellTable.formatValue(ordinary), ordinary.toString)

              val oversized = intercept[ClientException] {
                session.run(PandaDB.query("RETURN $content AS image",
                  Map("content" -> BlobValue("image/jpeg", new Array[Byte](9))))).consume()
              }
              assert(oversized.getMessage.contains("size limit"))
            }
          }
        }
      }
    }
  }

  test("shell scripts split only on semicolons outside strings, quoted names and comments") {
    val script =
      """// script; header
        |WITH 'it\'s; a value' AS `semi;``column`
        |RETURN `semi;``column`; /* comment; between statements */
        |RETURN "next; value" AS label; // done;
        |""".stripMargin
    val complete = CypherScript.parse(script)
    assertEquals(complete.statements.size, 2)
    assertEquals(complete.remainder, None)
    assertEquals(complete.statements.map(Cypher.parseStatement).map(_.clauses.size), Vector(2, 1))
    val partial = CypherScript.parse(script + "RETURN 42 AS answer")
    assertEquals(partial.statements, complete.statements)
    assertEquals(partial.remainder, Some("// done;\nRETURN 42 AS answer"))
    assertEquals(partial.atEnd.size, 3)
    assertEquals(CypherScript.parse("RETURN 1 /* unfinished;").statements, Vector.empty)
    assertEquals(CypherScript.parse("RETURN 'unfinished;").statements, Vector.empty)
    assertEquals(CypherScript.parse(";; // no statements;").atEnd, Vector.empty)
  }

  test("shell tables align Unicode cells and wrap long values inside the border") {
    val table = ShellTable.render(Vector("id", "姓名"), Vector(Vector("1", "张敏")), 80)
    assertEquals(table, Vector(
      "+----+------+",
      "| id | 姓名 |",
      "+----+------+",
      "| 1  | 张敏 |",
      "+----+------+"
    ).mkString("\n"))
    val wrapped = ShellTable.render(Vector("值"), Vector(Vector("abcdef\n12345")), 10)
    assertEquals(wrapped, Vector(
      "+--------+",
      "| 值     |",
      "+--------+",
      "| abcdef |",
      "| \\n1234 |",
      "| 5      |",
      "+--------+"
    ).mkString("\n"))
  }
