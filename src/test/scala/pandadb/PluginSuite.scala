package pandadb

import com.fasterxml.jackson.databind.ObjectMapper
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.net.{InetAddress, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.US_ASCII
import java.nio.file.{Files, Path}
import javax.imageio.ImageIO
import org.neo4j.driver.{AuthTokens, GraphDatabase, Session}
import org.neo4j.driver.exceptions.ClientException
import pandadb.spi.{Plugin, PropertyConstructor, PropertyType, TypedValue, ValueContext}
import scala.jdk.CollectionConverters.*
import scala.util.Using

class PluginSuite extends munit.FunSuite:
  private val config = BoltConfig(InetAddress.getByName("127.0.0.1"), 0)

  test("packaged plugin discovery, namespaced constructors, CONTAINS overloads and Browser preview") {
    val directory = Files.createTempDirectory("pandadb-plugins-")
    try
      val configuration = Configuration.load(Path.of("pandadb.yaml"))
      val photo = Files.copy(Path.of("examples/photo1.jpg"), directory.resolve("event.jpg"))
      val portrait = Files.copy(Path.of("examples/photo4.jpg"), directory.resolve("portrait.jpg"))
      assert(ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png", directory.resolve("logo.png").toFile))
      val original = Files.readAllBytes(photo)
      val openCvReady = Files.isExecutable(Path.of(".venv/bin/python")) &&
        Files.isRegularFile(Path.of("models/face_detection_yunet_2023mar.onnx")) &&
        Files.isRegularFile(Path.of("models/face_recognition_sface_2021dec.onnx"))
      val pluginsConfig = if openCvReady then configuration.plugins else
        configuration.plugins.copy(disabled = configuration.plugins.disabled + "face_match")
      val rules = configuration.rules.filter(rule => openCvReady || rule.provider != "face_match")

      def withDatabase[A](run: (Session, BrowserServer) => A): A =
        Using.resource(Plugins.load(pluginsConfig)) { plugins =>
          assertEquals(plugins.propertyTypes.map(_.name).toSet, Set("IMAGE", "CHEM", "DNA"))
          val relations = new DerivedRelations(rules, plugins)
          val engine = new QueryEngine(relations, BlobSources(directory), plugins)
          Using.resource(new Storage(directory.resolve("db"), 4 * 1024 * 1024)) { storage =>
            Using.resource(new BoltServer(config, storage, engine)) { server =>
              Using.resource(GraphDatabase.driver(s"bolt://127.0.0.1:${server.port}", AuthTokens.none())) { driver =>
                Using.resource(new BrowserServer(driver, 0,
                  capabilities = Some(BrowserServer.capabilities(relations, plugins, readOnly = false)),
                  previewImages = plugins.previewImages)) { browser =>
                  Using.resource(driver.session())(run(_, browser))
                }
              }
            }
          }
        }

      withDatabase { (session, browser) =>
        session.run("""CREATE (:Event {id:'event', image:IMAGE.load('event.jpg')}),
                      |(:Person {id:'person', portrait:IMAGE.load('portrait.jpg')}),
                      |(:Molecule {id:'ethanol', structure:CHEM.smiles('CCO')}),
                      |(:Fragment {id:'fragment', pattern:'CO'}),
                      |(:SequenceFragment {id:'sample', sequence:DNA.text('ACGTTACG')}),
                      |(:Motif {id:'motif', bases:DNA.text('GTT')}),
                      |(:Motif {id:'absent', bases:DNA.text('GGG')})""".stripMargin).consume()

        val molfile = """Methanol
                        |  PandaDB
                        |
                        |  2  1  0  0  0  0  0  0  0  0999 V2000
                        |    0.0000    0.0000    0.0000 C   0  0  0  0  0  0  0  0  0  0  0  0
                        |    1.0000    0.0000    0.0000 O   0  0  0  0  0  0  0  0  0  0  0  0
                        |  1  2  1  0  0  0  0
                        |M  END
                        |""".stripMargin
        val values = session.run(
          """WITH {smiles:'property'} AS CHEM
            |RETURN CHEM.smiles AS field, chem . SMILES('CO') AS smiles, CHEM.molfile($ctab) AS molfile,
            |  CHEM.molecule({atoms:['C','O'], bonds:[{from:0,to:1,order:1}]}) AS molecule,
            |  IMAGE.bytes($image) AS bytes, IMAGE.fromBlob(BLOB.load('event.jpg')) AS fromBlob,
            |  DNA.ascii($ascii) AS dna""".stripMargin,
          Map[String, Object]("ctab" -> molfile, "image" -> original, "ascii" -> "ACGT".getBytes(US_ASCII)).asJava
        ).single()
        assertEquals(values.get("field").asString(), "property")
        for key <- Vector("smiles", "molfile", "molecule") do
          assertEquals(values.get(key).get("$type").asString(), "CHEM")
          assertEquals(values.get(key).get("preview").get("summary").asString(), "CO")
        for key <- Vector("bytes", "fromBlob") do
          val image = values.get(key)
          assertEquals(image.get("$type").asString(), "IMAGE")
          assert(java.util.Arrays.equals(image.get("original").get("content").asByteArray(), original))
        assertEquals(values.get("dna").get("$type").asString(), "DNA")

        for call <- Vector("smiles('CO')", "molfile('')", "molecule({})", "image('event.jpg')", "dna('ACGT')", "dnaAscii('ACGT')") do
          val error = intercept[ClientException](session.run(s"RETURN $call").consume())
          assert(error.getMessage.contains("unsupported expression"), error.getMessage)
        val badInput = intercept[ClientException](session.run("RETURN IMAGE.bytes('event.jpg')").consume())
        assert(badInput.getMessage.contains("IMAGE.bytes does not accept"), badInput.getMessage)

        val client = HttpClient.newHttpClient()
        val page = client.send(HttpRequest.newBuilder(URI.create(browser.origin + "/")).build(),
          HttpResponse.BodyHandlers.ofString()).body()
        assert(page.contains(">CHEM</button>"))
        assert(page.contains("RETURN CHEM.smiles(&#39;CCO&#39;);"))
        assert(page.contains("RETURN IMAGE.fromBlob(BLOB.bytes(&#39;image/png&#39;, $data));"))
      }
      Files.delete(photo)
      Files.delete(portrait)

      withDatabase { (session, browser) =>
        def ids(cypher: String) = session.run(cypher).list(_.get("id").asString()).asScala.toVector
        assertEquals(ids("MATCH (m:Molecule)-[:CONTAINS]->(f:Fragment) RETURN m.id AS id"), Vector("ethanol"))
        assertEquals(ids("MATCH (:SequenceFragment)-[:CONTAINS]->(m:Motif) RETURN m.id AS id"), Vector("motif"))
        assertEquals(ids("MATCH (m:Molecule) WHERE m.structure =~ 'CO' RETURN m.id AS id"), Vector("ethanol"))
        assertEquals(ids("MATCH (s:SequenceFragment) WHERE s.sequence =~ 'GGG' RETURN s.id AS id"), Vector.empty)
        assertEquals(ids("MATCH (s:SequenceFragment) WHERE s.sequence=~DNA.text('GTT') RETURN s.id AS id"), Vector("sample"))
        assertEquals(ids("MATCH (e:Event) WHERE e.image =~ e.image RETURN e.id AS id"), Vector("event"))
        val regex = session.run(
          """RETURN 'PandaDB' =~ $pattern AS found, 'PandaDB' =~ 'Panda' AS prefix,
            |       'Panda.DB' =~ 'Panda\\.DB' AS escaped, 'PandaDB' =~ NULL AS missing,
            |       42 =~ '42' AS nonString, 'PandaDB' =~ 42 AS nonPattern""".stripMargin,
          Map[String, Object]("pattern" -> "(?i)panda.*").asJava
        ).single()
        assert(regex.get("found").asBoolean())
        assert(!regex.get("prefix").asBoolean())
        assert(regex.get("escaped").asBoolean())
        assert(regex.get("missing").isNull)
        assert(regex.get("nonString").isNull)
        assert(regex.get("nonPattern").isNull)
        val oldOperator = intercept[ClientException] {
          session.run("RETURN DNA.text('ACGT') MATCHES 'CG'").consume()
        }
        assertEquals(oldOperator.code(), "Neo.ClientError.Statement.SyntaxError")
        assertEquals(ids("MATCH (:Event)-[:DEPICTS]->(p:Person) RETURN p.id AS id"), Vector.empty)
        if openCvReady then
          assertEquals(ids("MATCH (:Event)-[:CONTAINS]->(p:Person) RETURN p.id AS id"), Vector("person"))
        val plan = session.run("EXPLAIN MATCH (:Molecule)-[:CONTAINS]->(:Fragment) RETURN 1").consume().plan().toString
        assert(plan.contains("chem_substructure"), plan)
        val image = session.run("MATCH (e:Event) RETURN e.image AS image").single().get("image")
        assertEquals(image.get("$type").asString(), "IMAGE")
        assertEquals(image.get("typeName").asString(), "IMAGE")
        assertEquals(image.get("original").get("content").asByteArray().toVector, original.toVector)
        val result = session.run("MATCH (m:Molecule), (s:SequenceFragment) RETURN m.structure, s.sequence").single()
        assertEquals(result.get(0).get("typeName").asString(), "CHEM")
        assertEquals(result.get(1).get("typeName").asString(), "DNA")

        val client = HttpClient.newHttpClient()
        val json = new ObjectMapper()
        def query(target: BrowserServer, cypher: String, example: Option[String] = None) =
          val request = HttpRequest.newBuilder(URI.create(target.origin + "/api/query"))
            .header("Origin", target.origin).header("Content-Type", "text/plain; charset=utf-8")
          example.foreach(id => request.header("X-PandaDB-Example", id))
          val response = client.send(request.POST(HttpRequest.BodyPublishers.ofString(cypher)).build(),
            HttpResponse.BodyHandlers.ofString())
          assertEquals(response.statusCode(), 200, s"$cypher\n${response.body()}")
          json.readTree(response.body()).path("rows").get(0)

        def bytes(target: BrowserServer, url: String) =
          client.send(HttpRequest.newBuilder(URI.create(target.origin + url)).build(), HttpResponse.BodyHandlers.ofByteArray())

        assert(query(browser, "RETURN DNA.text('ACGT') =~ 'CG'").get(0).asBoolean())
        val row = query(browser, "MATCH (e:Event), (m:Molecule) RETURN e.image, m.structure, m")
        val value = row.get(0)
        assertEquals(value.path("typeName").asText(), "IMAGE")
        val imageUrl = value.path("url").asText()
        val asset = bytes(browser, imageUrl)
        assertEquals(asset.statusCode(), 200)
        assertEquals(asset.body().toVector, original.toVector)

        for structure <- Vector(row.get(1), row.get(2).path("properties").path("structure")) do
          assertEquals(structure.path("typeName").asText(), "CHEM")
          assertEquals(structure.path("preview").path("summary").asText(), "CCO")
          assert(!structure.has("payload"))
          val diagram = bytes(browser, structure.path("graphicUrl").asText())
          assertEquals(diagram.statusCode(), 200)
          assertEquals(diagram.headers().firstValue("Content-Type").orElse(""), "image/png")
          val graphic = ImageIO.read(new ByteArrayInputStream(diagram.body()))
          assert(graphic != null && graphic.getWidth > 100 && graphic.getHeight > 60)
          val pixels = graphic.getRGB(0, 0, graphic.getWidth, graphic.getHeight, null, 0, graphic.getWidth)
          assert(pixels.exists(_ != pixels.head), "the molecular preview must contain visible bonds or labels")

        val dna = query(browser, "MATCH (s:SequenceFragment) RETURN s.sequence").get(0)
        assertEquals(dna.path("typeName").asText(), "DNA")
        assertEquals(dna.path("preview").path("summary").asText(), "ACGTTACG")
        assert(!dna.has("graphicUrl"))

        val html = client.send(HttpRequest.newBuilder(URI.create(browser.origin + "/")).build(),
          HttpResponse.BodyHandlers.ofString()).body()
        val actionable = """(?s)<code class="capability-example">((?:(?!</code>).)*)</code></pre><button type="button" class="use-capability-example"(?: data-example="(\d+)"[^>]*)?>""".r
        val examples = actionable.findAllMatchIn(html).map { example =>
          val cypher = example.group(1).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&#39;", "'").replace("&amp;", "&")
          cypher -> Option(example.group(2))
        }.toVector
        val logoExample = "RETURN BLOB.load('logo.png') AS logo;"
        assertEquals(examples.size, 9 + rules.size)
        assert(html.contains("放入服务器配置的 BLOB 导入目录后运行"))
        assert(!examples.exists((example, _) => example.contains("IMAGE.load")))
        assertEquals(examples.map(_._1).filter(_.contains("BLOB.load")), Vector(logoExample))
        assertEquals(examples.count(_._2.nonEmpty), 4)
        for (example, binding) <- examples do
          val row = query(browser, example, binding)
          if example.startsWith("RETURN ") then assert(row != null && row.size() == 1, example)
          if example == logoExample then assertEquals(row.get(0).path("mimeType").asText(), "image/png")
      }

      val discovery = configuration.plugins.copy(disabled = Set("image", "dna", "face_match"))
      Using.resource(Plugins.load(discovery)) { plugins =>
        val binding = rules.find(_.provider == "chem_substructure").get
        val error = intercept[IllegalArgumentException] {
          new DerivedRelations(Vector(binding, binding.copy(description = Some("duplicate"))), plugins)
        }
        assert(error.getMessage.contains("ambiguous relationship binding"))
      }
    finally
      Using.resource(Files.walk(directory))(_.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists))
  }

  test("constructor method names are independent per type and unique within a type") {
    def propertyType(typeName: String, storageId: String, methods: String*): PropertyType = new PropertyType:
      override val id = storageId
      override val name = typeName
      override val description = "test type"
      override val codecVersion = 1
      override val constructors = methods.toVector.map { method =>
        PropertyConstructor(method, Vector(Vector.empty), "", (_, _) => TypedValue(id, codecVersion, Array.emptyByteArray))
      }
      override def preview(value: TypedValue): Map[String, Any] = Map.empty
      override def prepareMatch(pattern: Any, context: ValueContext): TypedValue => Boolean = _ => false

    def registry(types: PropertyType*) = Plugins(Vector(new Plugin:
      override val propertyTypes = types.toVector
    ))

    Using.resource(registry(propertyType("FIRST", "test.first", "create"), propertyType("SECOND", "test.second", "create"))) {
      plugins => assertEquals(plugins.propertyTypes.map(_.name), Vector("FIRST", "SECOND"))
    }
    val duplicateType = intercept[IllegalArgumentException] {
      registry(propertyType("FIRST", "test.first", "create"), propertyType("FIRST", "test.second", "read"))
    }
    assert(duplicateType.getMessage.contains("duplicate property type name"))
    val duplicateMethod = intercept[IllegalArgumentException](registry(propertyType("FIRST", "test.first", "fromBlob", "fromblob")))
    assert(duplicateMethod.getMessage.contains("duplicate constructor method on FIRST"))
  }
