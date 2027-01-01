package pandadb

import java.nio.file.{Files, Path}
import pandadb.spi.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

class DerivedPropertySuite extends munit.FunSuite:
  private def temp(run: Path => Unit): Unit =
    val path = Files.createTempDirectory("pandadb-derive-")
    try run(path)
    finally Using.resource(Files.walk(path))(_.iterator().asScala.toVector.reverse.foreach(Files.delete))

  private val schema = """schema:
    |  extracted_properties:
    |    - name: plates
    |      from: TrafficEvent.photo
    |      extractor: plate_recognition
    |""".stripMargin

  private var calls = 0
  private def fixture(revision: String = "v1") = Plugins(Vector(new Plugin:
    override val extractors = Vector(new PropertyExtractor:
      val id = "plate_recognition"
      val description = "test data"
      val sourceTypes = Set("BLOB")
      val version = revision
      def bind(options: Map[String, Any]) = (input: Any, ctx: ValueContext) =>
        calls += 1
        val bytes = ctx.read(input.asInstanceOf[BinaryAsset])
        Vector(options.getOrElse("prefix", "").toString + new String(bytes, "UTF-8"))
    )
  ))

  private def run(db: Storage, engine: QueryEngine, text: String, params: Map[String, Any] = Map.empty) =
    val q = engine.parse(text)
    Using.resource(db.begin(q.writes)) { tx =>
      val result = engine.execute(tx, q, params)
      tx.commit()
      result.rows
    }

  test("lazy extraction, cache reuse across restarts, options, source and model invalidation") {
    temp { dir =>
      calls = 0
      val config = Configuration.load(Files.writeString(dir.resolve("test.yaml"), schema))
      def engine(version: String = "v1", prefix: String = "") =
        val rules = config.extracted.map(_.copy(options = Map("prefix" -> prefix)))
        val bindings = new DerivedRelations(Vector.empty, fixture(version), rules)
        assertEquals(BrowserServer.capabilities(bindings, Plugins.empty, false).properties.head.name, "plates")
        new QueryEngine(bindings)
      val e = engine()
      val query = "MATCH (e:TrafficEvent) RETURN e.plates"
      Using.resource(new Storage(dir.resolve("data"), 4096)) { db =>
        run(db, e, "CREATE (:TrafficEvent {photo:BLOB.bytes('image/png', $bytes)})", Map("bytes" -> "ABC".getBytes))
        run(db, e, "MATCH (e) RETURN e, properties(e), keys(e)")
        assertEquals(calls, 0)
        assertEquals(run(db,e,"MATCH (e) WHERE 'ABC' IN e.plates RETURN e['plates'], e.plates[0]"),
          Vector(Vector(Vector("ABC"),"ABC")))
        assertEquals(calls, 1)
      }
      Using.resource(new Storage(dir.resolve("data"), 4096)) { db =>
        assertEquals(run(db,e,query), Vector(Vector(Vector("ABC"))))
        assertEquals(calls, 1)
        run(db,engine("v2"),query)
        assertEquals(calls, 2)
        assertEquals(run(db,engine("v2","x"),query), Vector(Vector(Vector("xABC"))))
        assertEquals(calls, 3)
        run(db,e,"MATCH (e) SET e.photo=BLOB.bytes('image/png', $bytes)",Map("bytes" -> "DEF".getBytes))
        assertEquals(run(db,e,query), Vector(Vector(Vector("DEF"))))
        assertEquals(calls, 4)
        run(db,e,"MATCH (e) REMOVE e.photo")
        assertEquals(run(db,e,query), Vector(Vector[Any](null)))
      }
    }
  }

  test("read-only bindings, conflict detection, missing sources and unrelated labels") {
    temp { dir =>
      val config = Configuration.load(Files.writeString(dir.resolve("test.yaml"), schema))
      val rules = config.extracted
      val plugins = fixture()
      intercept[IllegalArgumentException](new DerivedRelations(Vector.empty, Plugins.empty, rules))
      intercept[IllegalArgumentException](new DerivedRelations(Vector.empty, plugins, rules ++ rules))
      intercept[IllegalArgumentException](new DerivedRelations(Vector.empty, plugins, rules.map(_.copy(name = "photo"))))
      val e = new QueryEngine(new DerivedRelations(Vector.empty, plugins, rules))
      Using.resource(new Storage(dir.resolve("data"), 4096)) { db =>
        run(db,e,"CREATE (:TrafficEvent {photo:1}), (:Other {plates:'stored'})")
        for q <- Vector("CREATE (:TrafficEvent {plates:1})", "MATCH (e:TrafficEvent) SET e.plates=[]",
          "MATCH (e:TrafficEvent) SET e += {plates:1}", "MATCH (e:TrafficEvent) REMOVE e.plates",
          "MATCH (e:Other) SET e:TrafficEvent") do intercept[IllegalArgumentException](run(db,e,q))
        assertEquals(run(db,e,"MATCH (e:Other) RETURN e.plates"),Vector(Vector("stored")))
        assertEquals(run(db,e,"MATCH (e:TrafficEvent) RETURN e.plates"),Vector(Vector[Any](null)))
      }
    }
  }

  test("scalar extraction in counts, patterns, and a source update in one statement") {
    temp { dir =>
      var extractions = 0
      val extractor = new PropertyExtractor:
        val id = "normalized"
        val description = "trim a string"
        val sourceTypes = Set("STRING")
        val version = "1"
        def bind(options: Map[String, Any]) = (input: Any, _: ValueContext) =>
          extractions += 1
          input.toString.trim
      val plugins = Plugins(Vector(new Plugin:
        override val extractors = Vector(extractor)
      ))
      val binding = ExtractedProperty("clean", Endpoint("Doc", "raw"), "normalized")
      val engine = new QueryEngine(new DerivedRelations(Vector.empty, plugins, Vector(binding)))
      Using.resource(new Storage(dir, 4096)) { db =>
        run(db,engine,"CREATE (:Doc {raw:' a '})")
        assertEquals(run(db,engine,"MATCH (n:Doc) WHERE n.clean='a' RETURN count(*)"),Vector(Vector(1L)))
        assertEquals(run(db,engine,"MATCH (n:Doc {clean:'a'}) UNWIND [1,2,3] AS i RETURN n.clean"),
          Vector.fill(3)(Vector("a")))
        assertEquals(extractions, 2)
        assertEquals(run(db,engine,"MATCH (n:Doc) WITH n, n.clean AS old SET n.raw=' b ' RETURN old,n.clean"),
          Vector(Vector("a","b")))
      }
    }
  }

  test("installed plate_recognition ZIP extracts an IMAGE and joins vehicles") {
    assume(sys.env.contains("PANDADB_PLATE_FIXTURE"), "provide the optional HyperLPR3 fixture")
    sys.env.get("PANDADB_PLATE_FIXTURE").foreach { root =>
      temp { dir =>
        val test = Path.of(root).toAbsolutePath
        val archive = Path.of("plugins/plate/target/pandadb-plate_recognition-0.1.0-SNAPSHOT.zip")
        new PluginPackages(dir.resolve("external-plugins")).install(archive.toString)
        val yaml = schema + s"""plugins:
          |  settings:
          |    plate_recognition:
          |      python: ${test.resolve("venv/bin/python")}
          |      home: $test
          |""".stripMargin
        val conf = Configuration.load(Files.writeString(dir.resolve("pandadb.yaml"), yaml))
        Using.resource(Plugins.load(conf.plugins, TestPluginClasspath)) { plugins =>
          val e = new QueryEngine(new DerivedRelations(Vector.empty,plugins,conf.extracted), conf.blobSources, plugins)
          Using.resource(new Storage(dir.resolve("db"), 1024*1024)) { db =>
            run(db,e,"CREATE (:TrafficEvent {photo:IMAGE.bytes($data)}), (:Vehicle {plate:'苏ED51712'}), (:Vehicle {plate:'other'})",
              Map("data" -> Files.readAllBytes(test.resolve("test.jpg"))))
            assertEquals(run(db,e,"MATCH (e:TrafficEvent), (v:Vehicle) WHERE v.plate IN e.plates RETURN v.plate"),
              Vector(Vector("苏ED51712")))
            assertEquals(run(db,e,"MATCH (e:TrafficEvent) UNWIND e.plates AS p MATCH (v:Vehicle {plate:p}) RETURN v.plate"),
              Vector(Vector("苏ED51712")))
          }
        }
      }
    }
  }
