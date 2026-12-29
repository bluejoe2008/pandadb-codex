package pandadb

import java.net.InetAddress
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

  private def blob(data: Array[Byte]): Map[String, Any] =
    Map("$type" -> "BLOB", "content" -> data, "mimeType" -> "image/jpeg")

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

  test("BLOB parameter, graph-restricted inference, changes and durable feature reuse") {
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

  test("Neo4j Java driver can bind a large BLOB, browse the graph and roll back") {
    temp { directory =>
      val engine = new QueryEngine(new DerivedRelations(Vector.empty, None))
      Using.resource(new Storage(directory, maxBlob)) { storage =>
        Using.resource(new BoltServer(local, storage, engine)) { server =>
          def connect[A](scheme: String)(run: Session => A): A =
            val config = Config.builder().withFetchSize(1).build()
            Using.resource(GraphDatabase.driver(s"$scheme://127.0.0.1:${server.port}", AuthTokens.none(), config)) { driver =>
              driver.verifyConnectivity()
              Using.resource(driver.session())(run)
            }

          val raw = Array.tabulate[Byte](2 * 1024 * 1024 + 17)(_.toByte)
          connect("bolt") { session =>
            val wire = blob(raw).asInstanceOf[Map[String, Object]].asJava
            session.run("CREATE (:Person {id:'p', portrait:$portrait})", Map[String, Object]("portrait" -> wire).asJava)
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
            intercept[ClientException] {
              session.run("CREATE (:Person {bad:$bad})", Map[String, Object]("bad" -> Map("$type" -> "BLOB").asJava).asJava)
                .consume()
            }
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
