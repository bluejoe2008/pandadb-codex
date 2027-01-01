package pandadb

import com.sun.net.httpserver.HttpServer
import java.net.{InetAddress, InetSocketAddress}
import java.nio.file.{Files, Path}
import java.time.{LocalDate, LocalDateTime, LocalTime}
import org.neo4j.driver.{AuthTokens, Config, GraphDatabase, Session, Values}
import org.neo4j.driver.exceptions.ClientException
import pandadb.plugins.face.{FaceMatchRule, FaceModel}
import pandadb.spi.Plugin
import scala.collection.immutable.VectorMap
import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*
import scala.util.Using

class PandaDbSuite extends munit.FunSuite:
  private val rule = RelationRule("CONTAINS", Endpoint("Photo", "image"), Endpoint("Person", "portrait"), "face_match",
    Map("threshold" -> 0.9))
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

  private def faceRelations(model: FaceModel): DerivedRelations =
    val plugin = new Plugin:
      override val relationships = Vector(new FaceMatchRule(model))
    new DerivedRelations(Vector(rule), Plugins(Vector(plugin)))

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
      "MATCH (a:Photo {id:'group'}), (p:Person {id:$person}) RETURN EXISTS { MATCH (a)-[:CONTAINS]->(p) } AS appears",
      Map("person" -> person)
    ).rows.head.head.asInstanceOf[Boolean]

  test("a stored property lookup skips earlier encoded values and preserves the full property map") {
    val data = Array.fill[Byte](70_000)(1)
    val nested = Vector.fill(20)(Map("value" -> PackStream.Structure(0x42, Vector("ref", "image/jpeg", 3L))))
    val properties = VectorMap[String, Any](
      "bytes" -> data, "nested" -> nested, "text" -> "é" * 300, "number" -> Long.MaxValue, "分组" -> 7L
    )
    val encoded = PackStream.encode(PackStream.Structure(0x4e, Vector(1L, Vector("Sample"), properties)))
    val (id, labels, offset) = PackStream.storedNodeHeader(encoded)
    assertEquals(id, 1L)
    assertEquals(labels, Vector("Sample"))
    assertEquals(PackStream.storedProperty(encoded, offset, "分组"), Some(7L))
    assertEquals(PackStream.storedProperty(encoded, offset, "missing"), None)
    val decoded = PackStream.storedProperties(encoded, offset)
    assert(decoded("bytes").asInstanceOf[Array[Byte]].sameElements(data))
    assertEquals(decoded - "bytes", properties - "bytes")
    intercept[java.io.EOFException] {
      PackStream.storedProperty(encoded.dropRight(1), offset, "分组")
    }
  }

  test("read-only queries reuse node properties from their snapshot and materialize full node results") {
    temp { directory =>
      val engine = new QueryEngine(new DerivedRelations(Vector.empty))
      Using.resource(new Storage(directory, maxBlob)) { storage =>
        call(storage, engine, "CREATE (:Sample {id:'sample', segment:7, title:$title, image:$image})",
          Map("title" -> ("label" * 300), "image" -> blob(Array[Byte](1, 2, 3))))
        val filter = "MATCH (p:Sample) WHERE p.segment = $segment RETURN count(p) AS n"
        Using.resource(storage.begin(writable = false)) { reader =>
          val updated = call(storage, engine,
            "MATCH (p:Sample {id:'sample'}) SET p.segment = 9 RETURN p.segment")
          assertEquals(updated.rows, Vector(Vector(9L)))
          val count = engine.execute(reader, engine.parse(filter), Map("segment" -> 7L))
          assertEquals(count.rows, Vector(Vector(1L)))
          val full = engine.execute(reader, engine.parse("MATCH (p:Sample) RETURN p.segment, p"), Map.empty)
          val node = full.rows.head(1).asInstanceOf[PackStream.Structure]
          val properties = node.fields(2).asInstanceOf[Map[String, Any]]
          assertEquals(full.rows.head.head, 7L)
          assertEquals(properties("segment"), 7L)
          assertEquals(properties("title"), "label" * 300)
          assertEquals(properties("image").asInstanceOf[Map[String, Any]]("mimeType"), "image/jpeg")
          reader.commit()
        }
        assertEquals(call(storage, engine, filter, Map("segment" -> 7L)).rows, Vector(Vector(0L)))
        assertEquals(call(storage, engine, filter, Map("segment" -> 9L)).rows, Vector(Vector(1L)))
      }
    }
  }

  test("a global index backfills an existing graph and tracks commits, rollbacks, deletion and reconfiguration") {
    temp { directory =>
      val engine = new QueryEngine(new DerivedRelations(Vector.empty))
      val indexed = Set("segment")
      val filter = "MATCH (p:Person) WHERE p.segment = $segment RETURN count(p) AS n"
      def count(storage: Storage, value: Long): Any =
        call(storage, engine, filter, Map("segment" -> value)).rows.head.head

      Using.resource(new Storage(directory, maxBlob)) { storage =>
        call(storage, engine, """
          CREATE (:Person:Member {id:'a', segment:7}), (:Other {segment:7}), (:Person {id:'b'})
        """)
        assertEquals(count(storage, 7), 1L)
      }
      Using.resource(new Storage(directory, maxBlob, indexed)) { storage =>
        assertEquals(count(storage, 7), 1L)
        assertEquals(call(storage, engine, "MATCH (p) WHERE p.segment = 7 RETURN count(*)").rows, Vector(Vector(2L)))
        assertEquals(call(storage, engine, "MATCH (p:Member) WHERE 7 = p.segment RETURN p.id").rows, Vector(Vector("a")))
        assertEquals(call(storage, engine, "MATCH (p:Person:Member {segment:7}) RETURN p.id").rows, Vector(Vector("a")))
        val explain = call(storage, engine, s"EXPLAIN $filter", Map("segment" -> 7L))
        assert(explain.plan.toString.contains("GlobalPropertyIndexSeek"))
        assert(!call(storage, engine, "EXPLAIN MATCH (p:Person {id:'a'}) RETURN p").plan.toString
          .contains("GlobalPropertyIndexSeek"))

        Using.resource(storage.begin(writable = false)) { reader =>
          call(storage, engine, "MATCH (p:Person {id:'a'}) SET p.segment = 9")
          call(storage, engine, "MATCH (p:Person {id:'b'}) SET p.segment = 7")
          assertEquals(count(storage, 9), 1L)
          assertEquals(count(storage, 7), 1L)
          assertEquals(engine.execute(reader, engine.parse(filter), Map("segment" -> 9L)).rows, Vector(Vector(0L)))
          assertEquals(engine.execute(reader, engine.parse(filter), Map("segment" -> 7L)).rows, Vector(Vector(1L)))
        }
        Using.resource(storage.begin(writable = true)) { writer =>
          engine.execute(writer, engine.parse("CREATE (:Person {segment:9})"), Map.empty)
          assertEquals(engine.execute(writer, engine.parse(filter), Map("segment" -> 9L)).rows, Vector(Vector(2L)))
        }
        assertEquals(count(storage, 9), 1L)
        call(storage, engine, "MATCH (p:Person {id:'a'}) SET p.segment = null")
        call(storage, engine, "MATCH (p:Person {id:'b'}) DELETE p")
        assertEquals(count(storage, 7), 0L)
        assertEquals(count(storage, 9), 0L)
      }
      Using.resource(new Storage(directory, maxBlob, indexed)) { storage =>
        assertEquals(count(storage, 7), 0L)
        assertEquals(count(storage, 9), 0L)
      }
      Using.resource(new Storage(directory, maxBlob)) { storage =>
        call(storage, engine, "MATCH (p:Person {id:'a'}) SET p.segment = 3")
      }
      Using.resource(new Storage(directory, maxBlob, indexed)) { storage =>
        assertEquals(count(storage, 3), 1L)
        assertEquals(count(storage, 7), 0L)
      }
    }
  }

  test("integer ID seeks work in graph patterns and see pending writable changes") {
    temp { directory =>
      val engine = new QueryEngine(new DerivedRelations(Vector.empty))
      val first = 1L << 53
      val second = first + 1L
      val seek = "MATCH (p:Person:Member {id:$id}) RETURN p.name"
      val traverse = "MATCH (:Person:Member {id:$id})-[:KNOWS]->(q:Person) RETURN q.name"
      Using.resource(new Storage(directory, maxBlob, Set("id"))) { storage =>
        call(storage, engine, """CREATE (p:Person:Member {id:$first, name:'first'}),
          (q:Person:Member {id:$second, name:'second'}), (:Other {id:$second}), (p)-[:KNOWS]->(q)""",
          Map("first" -> first, "second" -> second))
        assertEquals(call(storage, engine, seek, Map("id" -> second)).rows, Vector(Vector("second")))
        assertEquals(call(storage, engine, traverse, Map("id" -> first)).rows, Vector(Vector("second")))
        assert(call(storage, engine, s"EXPLAIN $traverse", Map("id" -> first))
          .plan.toString.contains("GlobalPropertyIndexSeek"))
        Using.resource(storage.begin(writable = true)) { tx =>
          def write(query: String, args: Map[String, Any] = Map.empty): QueryResult =
            engine.execute(tx, engine.parse(query), args)
          write("MATCH (p:Person {id:$id}) SET p.id = 17", Map("id" -> first))
          assertEquals(write(seek, Map("id" -> first)).rows, Vector.empty)
          assertEquals(write(traverse, Map("id" -> 17L)).rows, Vector(Vector("second")))
          write("CREATE (:Person:Member {id:41, name:'new'})")
          assertEquals(write(seek, Map("id" -> 41L)).rows, Vector(Vector("new")))
          write("MATCH (p:Person {id:41}) DELETE p")
          assertEquals(write(seek, Map("id" -> 41L)).rows, Vector.empty)
        }
        assertEquals(call(storage, engine, seek, Map("id" -> first)).rows, Vector(Vector("first")))
      }
    }
  }

  test("bounded ordered projections match a full sort with aliases, ties and nulls across neighbor batches") {
    temp { directory =>
      val engine = new QueryEngine(new DerivedRelations(Vector.empty))
      Using.resource(new Storage(directory, maxBlob)) { storage =>
        call(storage, engine, """CREATE (:Root {id:'root'})
          WITH 1 AS seed UNWIND $data AS item MATCH (r:Root {id:'root'})
          CREATE (r)-[:HAS]->(:Sample {rank:item.rank, title:item.title, number:item.number})""",
          Map("data" -> (0 until 277).map(i => Map("rank" -> (if i % 13 == 0 then null else (i % 8).toLong),
            "title" -> s"item-$i", "number" -> i.toLong)).toVector))
        val query = """MATCH (:Root {id:'root'})-[:HAS]->(p:Sample)
          RETURN p.rank AS rank, coalesce(p.title, 'untitled') AS title, p.number AS n
          ORDER BY rank DESC, p.number ASC"""
        val sorted = call(storage, engine, query).rows
        assertEquals(sorted.size, 277)
        assertEquals(call(storage, engine, s"$query LIMIT 20").rows, sorted.take(20))
        assertEquals(call(storage, engine, s"$query LIMIT 0").rows, Vector.empty)
        val ties = query.replace("ORDER BY rank DESC, p.number ASC", "ORDER BY rank ASC")
        assertEquals(call(storage, engine, s"$ties LIMIT 59").rows, call(storage, engine, ties).rows.take(59))
        val viaWith = query.replace("RETURN p.rank", "WITH p.rank") + " LIMIT 20 RETURN rank, title, n"
        assertEquals(call(storage, engine, viaWith).rows, sorted.take(20))
      }
    }
  }

  test("indexed and unindexed equality agree across scalar types and numeric rounding boundaries") {
    temp { directory =>
      val engine = new QueryEngine(new DerivedRelations(Vector.empty))
      val boundary = 1L << 53
      val values = Vector[Any](boundary, boundary + 1, boundary.toDouble, Long.MaxValue, Long.MaxValue.toDouble,
        -0.0, 0L, 0.0, Double.NaN, Double.PositiveInfinity, true, "分组/甲", Vector(1L), Array[Byte](1, 2), null)
      val filter = "MATCH (p:Person) WHERE p.segment = $segment"
      def counts(storage: Storage): Vector[Any] = values.map { value =>
        val args = Map("segment" -> value)
        val count = call(storage, engine, s"$filter RETURN count(p)", args).rows.head.head
        val rows = call(storage, engine, s"$filter RETURN p.id", args).rows
        assertEquals(count, rows.size.toLong)
        count
      }
      val scan = Using.resource(new Storage(directory, maxBlob)) { storage =>
        values.zipWithIndex.foreach { (value, index) =>
          call(storage, engine, "CREATE (:Person {id:$id, segment:$segment})",
            Map("segment" -> value, "id" -> index.toString))
        }
        counts(storage)
      }
      assertEquals(scan.take(5), Vector[Any](2L, 2L, 3L, 2L, 2L))
      Using.resource(new Storage(directory, maxBlob, Set("segment"))) { storage =>
        assertEquals(counts(storage), scan)
      }
    }
  }

  test("startup migrates inline graph properties and rebuilds an interrupted index") {
    import java.nio.charset.StandardCharsets.UTF_8
    import org.rocksdb.{ColumnFamilyDescriptor, ColumnFamilyHandle, DBOptions, Options, RocksDB}

    temp { directory =>
      val engine = new QueryEngine(new DerivedRelations(Vector.empty))
      def editStore(edit: (RocksDB, Map[String, ColumnFamilyHandle]) => Unit): Unit =
        val names = Using.resource(new Options())(RocksDB.listColumnFamilies(_, directory.toString)).asScala.toVector
        val descriptors = names.map(new ColumnFamilyDescriptor(_))
        val handles = new java.util.ArrayList[ColumnFamilyHandle]()
        Using.resource(new DBOptions()) { options =>
          Using.resource(RocksDB.open(options, directory.toString, descriptors.asJava, handles)) { database =>
            try edit(database, names.map(new String(_, UTF_8)).zip(handles.asScala).toMap)
            finally handles.asScala.reverseIterator.foreach(_.close())
          }
        }

      Using.resource(new Storage(directory, maxBlob))(_ => ())
      editStore { (database, columns) =>
        def bytes(value: String): Array[Byte] = value.getBytes(UTF_8)
        database.delete(columns("default"), bytes("graph-format"))
        database.delete(columns("default"), bytes("property-index-v3-ready"))
        database.put(columns("default"), bytes("last-id"), PackStream.encode(3L))
        database.put(columns("nodes"), bytes("0000000000000001"),
          PackStream.encode(PackStream.Structure(0x4e, Vector(1L, Vector("Person"), Map("segment" -> 7L)))))
        database.put(columns("nodes"), bytes("0000000000000002"),
          PackStream.encode(PackStream.Structure(0x4e, Vector(2L, Vector("Person"), Map("segment" -> 9L)))))
        database.put(columns("edges"), bytes("0000000000000003"),
          PackStream.encode(PackStream.Structure(0x52, Vector(3L, 1L, 2L, "LINK", Map("weight" -> 11L)))))
        database.put(columns("labels"), bytes("l/UGVyc29u/0000000000000001"), PackStream.encode(1L))
        database.put(columns("adjacency"), bytes("o/0000000000000001/TElOSw/0000000000000003"),
          PackStream.encode(3L))
        database.dropColumnFamily(columns("property-index"))
      }
      Using.resource(new Storage(directory, maxBlob, Set("segment"))) { storage =>
        assertEquals(call(storage, engine, "MATCH (p:Person {segment:7}) RETURN count(p)").rows, Vector(Vector(1L)))
        assertEquals(call(storage, engine, "MATCH (a)-[r:LINK]->(b) RETURN a.segment, r.weight, b.segment").rows,
          Vector(Vector(7L, 11L, 9L)))
        call(storage, engine, "CREATE (:Person {segment:17})")
      }
      editStore { (database, columns) =>
        database.delete(columns("default"), "property-index-v3-ready".getBytes(UTF_8))
        val partial = StorageKeys.withId(StorageKeys.indexedValue(1, 2L).get, 1L)
        database.put(columns("property-index"), partial, Array.emptyByteArray)
      }
      Using.resource(new Storage(directory, maxBlob, Set("segment"))) { storage =>
        assertEquals(call(storage, engine, "MATCH (p:Person {segment:7}) RETURN count(p)").rows, Vector(Vector(1L)))
        assertEquals(call(storage, engine, "MATCH (p:Person {segment:2}) RETURN count(p)").rows, Vector(Vector(0L)))
        assertEquals(call(storage, engine, "MATCH (p:Person {segment:17}) RETURN count(p)").rows, Vector(Vector(1L)))
      }
    }
  }

  test("split attributes and ranked adjacency preserve parallel edges, snapshots and large values") {
    temp { directory =>
      val engine = new QueryEngine(new DerivedRelations(Vector.empty))
      val payload = Array.tabulate[Byte](8192)(_.toByte)
      Using.resource(new Storage(directory, maxBlob)) { storage =>
        call(storage, engine, """
          CREATE (a:Sample {id:'a', value:127}), (b:Sample {id:'b'}),
            (a)-[:LINK {weight:4}]->(b), (a)-[:LINK {weight:5}]->(b), (a)-[:LINK {weight:8}]->(a)
        """)
        val query = "MATCH (a:Sample {id:'a'}), (b:Sample {id:'b'}) MATCH (b)<-[r:LINK]-(a) RETURN r.weight ORDER BY r.weight"
        Using.resource(storage.begin(writable = false)) { snapshot =>
          assertEquals(engine.execute(snapshot, engine.parse(query), Map.empty).rows, Vector(Vector(4L), Vector(5L)))
          call(storage, engine, "MATCH (a:Sample {id:'a'}) SET a.blob = $payload, a.value = null",
            Map("payload" -> payload))
          call(storage, engine, "MATCH (:Sample {id:'a'})-[r:LINK]->() WHERE r.weight = 4 DELETE r")
          assertEquals(engine.execute(snapshot, engine.parse(query), Map.empty).rows, Vector(Vector(4L), Vector(5L)))
          assertEquals(call(storage, engine, query).rows, Vector(Vector(5L)))
          val result = call(storage, engine, "MATCH (a:Sample {id:'a'}) RETURN a.blob, a.value").rows.head
          assert(result.head.asInstanceOf[Array[Byte]].sameElements(payload))
          assertEquals(result(1), null)
        }
      }
      Using.resource(new Storage(directory, maxBlob)) { storage =>
        Using.resource(new BoltServer(local, storage, engine)) { server =>
          Using.resource(GraphDatabase.driver(s"bolt://127.0.0.1:${server.port}", AuthTokens.none())) { driver =>
            Using.resource(driver.session()) { client =>
              val body = Array.tabulate[Byte](1024 * 1024 + 3)(i => (i * 13).toByte)
              client.run("MATCH (a:Sample {id:'a'}) SET a.blob = $payload",
                Map[String, Object]("payload" -> body).asJava).consume()
              val returned = client.run("MATCH (a:Sample {id:'a'}) RETURN a.blob AS payload, a.id AS id").single()
              assert(returned.get("payload").asByteArray().sameElements(body))
              assertEquals(returned.get("id").asString(), "a")
              assertEquals(client.run("RETURN 17 AS n").single().get("n").asInt(), 17)
            }
          }
        }
      }
    }
  }

  test("schema property index declarations are opt-in and reject duplicates and label-specific syntax") {
    temp { directory =>
      val file = directory.resolve("pandadb.yaml")
      def load(yaml: String): Configuration = Configuration.load(Files.writeString(file, yaml))
      assertEquals(load("{}").indexedProperties, Set.empty[String])
      assertEquals(load("schema:\n  indexes: [{property: segment}, {property: 姓名}]").indexedProperties,
        Set("segment", "姓名"))
      intercept[IllegalArgumentException](load("schema:\n  indexes: [{property: segment}, {property: segment}]"))
      intercept[IllegalArgumentException](load("schema:\n  indexes: [{label: Person, property: segment}]"))
    }
  }

  test("local temporal and point values round trip over Bolt and persist on nodes and relationships") {
    temp { directory =>
      def session[A](run: Session => A): A =
        val engine = new QueryEngine(new DerivedRelations(Vector.empty, Plugins.empty))
        Using.resource(new Storage(directory, maxBlob)) { storage =>
          Using.resource(new BoltServer(local, storage, engine)) { server =>
            Using.resource(GraphDatabase.driver(s"bolt://127.0.0.1:${server.port}", AuthTokens.none())) { driver =>
              Using.resource(driver.session())(run)
            }
          }
        }

      val date = LocalDate.of(1969, 12, 31)
      val time = LocalTime.of(8, 15, 30, 123456789)
      val dateTime = date.atTime(time)
      val zoned = java.time.ZonedDateTime.parse("2024-07-21T09:15:30.123456789+02:00[Europe/Stockholm]")
      val offset = zoned.toOffsetDateTime.toOffsetTime
      val span = Values.isoDuration(5, 2, -1, 750000000)
      val point = Values.point(4326, 116.4, 39.9)
      val point3d = Values.point(9157, 1.0, 2.0, 3.0)
      session { client =>
        val row = client.run(PandaDB.query(
          """CREATE (n:Sample {id:'sample', day:$date, start:$time, observed:$dateTime, location:$point, dates:$dates,
            |                  zoned:$zoned, offset:$offset, span:$span})
            |       -[r:RECORDED_AT {observed:$dateTime, points:$points}]->(:Station)
            |RETURN n.location AS stored, $nested AS nested""".stripMargin,
          Map("date" -> date, "time" -> time, "dateTime" -> dateTime, "point" -> point,
            "zoned" -> zoned, "offset" -> offset, "span" -> span,
            "dates" -> Vector(date, date.plusDays(1)), "points" -> Vector(point3d),
            "nested" -> Map("point" -> point3d, "time" -> time))
        )).single()
        assertEquals(row.get("stored").asPoint(), point.asPoint())
        assertEquals(row.get("nested").get("point").asPoint(), point3d.asPoint())
        assertEquals(row.get("nested").get("time").asLocalTime(), time)
      }

      session { client =>
        val row = client.run(
          """MATCH (n:Sample)-[r:RECORDED_AT]->(:Station)
            |WHERE n.location = point({longitude:116.4, latitude:39.9}) AND n.day < date('1970-01-01')
            |RETURN n, r""".stripMargin).single()
        val node = row.get("n").asNode()
        val relationship = row.get("r").asRelationship()
        assertEquals(node.get("zoned").asZonedDateTime(), zoned)
        assertEquals(node.get("offset").asOffsetTime(), offset)
        assertEquals(node.get("span").asIsoDuration(), span.asIsoDuration())
        assertEquals(node.get("day").asLocalDate(), date)
        assertEquals(node.get("start").asLocalTime(), time)
        assertEquals(node.get("observed").asLocalDateTime(), dateTime)
        assertEquals(node.get("location").asPoint(), point.asPoint())
        assertEquals(node.get("dates").asList(_.asLocalDate()).asScala.toVector, Vector(date, date.plusDays(1)))
        assertEquals(relationship.get("observed").asLocalDateTime(), dateTime)
        assertEquals(relationship.get("points").asList(_.asPoint()).asScala.toVector, Vector(point3d.asPoint()))
        val updated = client.run("MATCH ()-[r:RECORDED_AT]->() SET r.at = localtime('19:01') RETURN r.at AS at").single()
        assertEquals(updated.get("at").asLocalTime(), LocalTime.of(19, 1))
        val invalid = intercept[ClientException] {
          client.run("RETURN $point", Map[String, Object]("point" -> Values.point(9999, 0.0, 0.0)).asJava).consume()
        }
        assert(invalid.getMessage.contains("unknown point SRID"))
        assertEquals(client.run("RETURN 1").single().get(0).asLong(), 1L)
      }
    }
  }

  test("native constructors validate and compare local instants and spatial points") {
    temp { directory =>
      val engine = new QueryEngine(new DerivedRelations(Vector.empty, Plugins.empty))
      Using.resource(new Storage(directory, maxBlob)) { storage =>
        val constructed = call(storage, engine,
          """WITH date({year:2024, month:2, day:29}) AS d,
            |     localtime({hour:9, minute:15, second:30, nanosecond:123456789}) AS t,
            |     point({longitude:190, latitude:39.9, height:42}) AS p
            |RETURN d.day, t.nanosecond, localdatetime({date:d, time:t}),
            |       p.srid, p.longitude, p.height, point({x:1, y:2}).srid,
            |       point({x:1, y:2, crs:'wgs-84'}).srid, p < p,
            |       localdatetime() = localdatetime(), point({x:null, y:0})""".stripMargin)
        assertEquals(constructed.rows, Vector(Vector(29L, 123456789L,
          LocalDateTime.of(2024, 2, 29, 9, 15, 30, 123456789),
          4979L, -170.0, 42.0, 7203L, 4326L, null, true, null)))
        val dates = call(storage, engine,
          "UNWIND [date('2026-01-01'), date('2024-02-29')] AS d RETURN d ORDER BY d")
        assertEquals(dates.rows.flatten, Vector(LocalDate.of(2024, 2, 29), LocalDate.of(2026, 1, 1)))
        val points = call(storage, engine,
          "UNWIND [point({x:3, y:0}), point({x:1, y:0})] AS p RETURN p.x AS x ORDER BY p")
        assertEquals(points.rows.flatten, Vector(1.0, 3.0))
        for query <- Vector(
          "RETURN date('2025-02-29')",
          "RETURN localtime('12:01:02+08:00')",
          "RETURN localdatetime('2024-01-01T12:01:02+08:00')",
          "RETURN point({longitude:1, latitude:91})",
          "RETURN point({x:1, y:2, srid:9157})",
          "CREATE (:Invalid {values:[date('2024-01-01'), localtime('01:01')]})",
          "CREATE (:Invalid {values:[point({x:1,y:2}), point({longitude:1,latitude:2})]})"
        ) do intercept[IllegalArgumentException](call(storage, engine, query))
      }
    }
  }

  test("BLOB properties, graph-restricted inference, changes and durable feature reuse") {
    temp { directory =>
      val firstModel = new TestFaces()
      val engine = new QueryEngine(faceRelations(firstModel))
      Using.resource(new Storage(directory, maxBlob)) { storage =>
        call(storage, engine,
          "CREATE (o:Organization {id:'office'}), (p:Person {id:'target', portrait:$one})" +
            "-[:WORKS_AT]->(o), (:Person {id:'other', portrait:$two}), (:Photo {id:'group', image:$group})",
          Map("one" -> blob(Array[Byte](1)), "two" -> blob(Array[Byte](2)), "group" -> blob(Array[Byte](3))))
        assert(firstModel.calls.isEmpty)
        val scoped = call(storage, engine,
          "MATCH (a:Photo {id:'group'})-[:CONTAINS]->(p:Person)-[:WORKS_AT]->(:Organization {id:'office'}) RETURN p.id"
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
        val reopened = new QueryEngine(faceRelations(secondModel))
        assert(!occurs(storage, reopened, "target"))
        assert(secondModel.calls.isEmpty)
      }
    }
  }

  test("1,000 people and 1,000 photos with the organization filter before inference") {
    temp { directory =>
      val model = new TestFaces()
      val engine = new QueryEngine(faceRelations(model))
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
          "MATCH (a:Photo {id:'M999'})-[:CONTAINS]->(p:Person)-[:WORKS_AT]->(:Organization {id:'office'}) RETURN p.id")
        assertEquals(matches.rows, Vector(Vector("P999")))
        assertEquals(model.calls.toVector, Vector(3, 1))
        val unscopedSyntax = call(storage, engine,
          "MATCH (a:Photo {id:'M998'})-[:CONTAINS]->(p:Person) WHERE p.id = 'P999' RETURN p.id")
        assertEquals(unscopedSyntax.rows, Vector(Vector("P999")))
        assertEquals(model.calls.toVector, Vector(3, 1, 3))
      }
    }
  }

  test("shared BLOB references survive updates and open snapshots survive reclamation") {
    temp { directory =>
      val engine = new QueryEngine(new DerivedRelations(Vector.empty))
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

  test("Neo4j Java driver imports a large BLOB by relative path, rejects a BLOB map and supports rollback") {
    temp { directory =>
      val imports = Files.createDirectory(directory.resolve("imports"))
      val engine = new QueryEngine(new DerivedRelations(Vector.empty), BlobSources(importDirectory = imports))
      Using.resource(new Storage(directory.resolve("data"), maxBlob)) { storage =>
        Using.resource(new BoltServer(local, storage, engine)) { server =>
          def connect[A](scheme: String)(run: Session => A): A =
            val config = Config.builder().withFetchSize(1).build()
            Using.resource(GraphDatabase.driver(s"$scheme://127.0.0.1:${server.port}", AuthTokens.none(), config)) { driver =>
              driver.verifyConnectivity()
              Using.resource(driver.session())(run)
            }

          val raw = Array.tabulate[Byte](2 * 1024 * 1024 + 17)(_.toByte)
          val url = Files.write(imports.resolve("portrait.jpg"), raw).getFileName.toString
          connect("bolt") { session =>
            session.run("CREATE (:Person {id:'p', portrait:BLOB.load($url)})", Map[String, Object]("url" -> url).asJava)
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

  test("BLOB.load() with a file URL stores the bytes and MIME type and supports derived relationships") {
    temp { directory =>
      val imports = Files.createDirectory(directory.resolve("imports"))
      val portrait = Files.write(imports.resolve("reference portrait.jpg"), Array[Byte](1))
      val photo = Files.write(imports.resolve("group.png"), Array[Byte](3))
      val outside = Files.write(directory.resolve("outside.png"), Array[Byte](1))
      val linked = Files.createSymbolicLink(imports.resolve("outside.png"), outside)
      val config = Files.writeString(directory.resolve("pandadb.yaml"),
        "storage:\n  max_blob_bytes: 8\nblob_sources:\n  import_dir: imports\n")
      val options = Configuration.load(config)
      val engine = new QueryEngine(faceRelations(new TestFaces()), options.blobSources)
      val urls = Map("portrait" -> "file://./reference%20portrait.jpg", "photo" -> "file://./group.png")

      Using.resource(new Storage(options.directory, options.maxBlobBytes)) { storage =>
        val callResult = call(storage, engine,
          "WITH BLOB.load($portrait) AS portrait CREATE (:Person {id:'target', portrait:portrait}), " +
            "(:Photo {id:'group', image:BLOB.load($photo)})",
          urls)
        assertEquals(callResult.stats("nodes-created"), 2)
        assert(occurs(storage, engine, "target"))
        val result = call(storage, engine, "RETURN BLOB.load($photo).mimeType AS mime", urls)
        assertEquals(result.rows, Vector(Vector("image/png")))

        val error = intercept[IllegalArgumentException] {
          call(storage, engine, "MATCH (p:Person {id:'target'}) SET p.portrait = BLOB.load($url)",
            Map("url" -> linked.getFileName.toString))
        }
        assert(error.getMessage.contains("regular file"))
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

  test("local BLOB paths are relative to the configured import directory and cannot follow links") {
    temp { directory =>
      val imports = Files.createDirectory(directory.resolve("blob-import"))
      val config = directory.resolve("pandadb.yaml")
      val defaults = Configuration.load(Files.writeString(config, "{}"))
      assertEquals(defaults.blobSources.importDirectory, imports)
      assertEquals(defaults.directory, directory.resolve("data"))
      Files.createDirectory(defaults.directory)
      val photo = Files.write(imports.resolve("abc.jpg"), Array[Byte](9))
      val nested = Files.createDirectory(imports.resolve("nested"))
      Files.write(nested.resolve("a #%.jpg"), Array[Byte](8))
      val outside = Files.write(directory.resolve("outside.jpg"), Array[Byte](7))
      Files.createSymbolicLink(imports.resolve("external.jpg"), outside)
      Files.createSymbolicLink(imports.resolve("external"), directory)
      Files.createSymbolicLink(imports.resolve("internal.jpg"), photo)
      val loader = new BlobLoader(defaults.blobSources)

      for path <- Vector("abc.jpg", "./abc.jpg", "file://./abc.jpg") do
        assertEquals(loader.load(path, 8).content.toVector, Vector[Byte](9), path)
      for path <- Vector("nested/a #%.jpg", "file://./nested/a%20%23%25.jpg") do
        assertEquals(loader.load(path, 8).content.toVector, Vector[Byte](8), path)

      val invalid = Vector(
        photo.toString, outside.toString, photo.toUri.toString, "file://localhost/abc.jpg",
        "file://./%2Fabc.jpg", "C:/abc.jpg", "//server/share/photo.jpg",
        "../outside.jpg", "file://./%2e%2e/outside.jpg", "nested/../abc.jpg",
        "external/outside.jpg", "external.jpg", "internal.jpg", ".", "nested",
        "file://./abc.jpg?arg=1", "file://./abc.jpg#photo"
      )
      invalid.foreach { path =>
        val failure = intercept[IllegalArgumentException](loader.load(path, 8))
        assert(failure.getMessage.nonEmpty, path)
      }

      val customized = Files.createDirectory(directory.resolve("media"))
      val graph = Files.createDirectory(customized.resolve("graph"))
      Files.writeString(graph.resolve("CURRENT"), "metadata")
      Files.write(customized.resolve("abc.jpg"), Array[Byte](5))
      val options = Configuration.load(Files.writeString(config,
        "storage:\n  path: media/graph\nblob_sources:\n  import_dir: media\n"))
      val configured = new BlobLoader(options.blobSources)
      assertEquals(configured.load("abc.jpg", 8).content.toVector, Vector[Byte](5))
      val failure = intercept[IllegalArgumentException](configured.load("graph/CURRENT", 8))
      assert(failure.getMessage.contains("cannot read PandaDB graph storage"))
      val removed = intercept[IllegalArgumentException] {
        Configuration.load(Files.writeString(config, "blob_sources:\n  allowed_file_paths: [media]\n"))
      }
      assert(removed.getMessage.contains("unknown blob_sources setting"))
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

  test("BLOB.load() with an HTTP URL supports redirects and oversized or failed imports leave the database unchanged") {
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
        val engine = new QueryEngine(new DerivedRelations(Vector.empty), config)
        Using.resource(new Storage(directory, 8)) { storage =>
          Using.resource(new BoltServer(local, storage, engine)) { server =>
            Using.resource(GraphDatabase.driver(s"bolt://127.0.0.1:${server.port}", AuthTokens.none())) { driver =>
              Using.resource(driver.session()) { session =>
                session.run("CREATE (:Photo {id:'photo'})").consume()
                val reply = session.run(
                  "MATCH (p:Photo {id:'photo'}) SET p.image = BLOB.load($url) RETURN p.image AS image",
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
                    session.run("CREATE (:Photo {id:'should-rollback'}), (:Photo {image:BLOB.load($url)})",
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
      val sources = BlobSources(importDirectory = imports)
      val engine = new QueryEngine(new DerivedRelations(Vector.empty), sources)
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
