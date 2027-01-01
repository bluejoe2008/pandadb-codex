package pandadb

import java.nio.file.Files
import org.opencypher.tools.tck.api.*
import org.opencypher.tools.tck.SideEffectOps
import org.opencypher.tools.tck.values.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

class OpenCypherAuditSuite extends munit.FunSuite:
  private def database[A](run: Storage => A): A =
    val directory = Files.createTempDirectory("pandadb-tck-test-")
    try Using.resource(new Storage(directory, 1024 * 1024))(run)
    finally Using.resource(Files.walk(directory))(_.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists))

  test("TCK adapter measures stored graph changes and isolates scenarios") {
    database { storage =>
      val first = new OpenCypherAudit.Adapter(storage)
      try
        assert(first.cypher("CREATE (:A {x:1})-[:LINK {y:2}]->(:B)", Map.empty, InitQuery).isRight)
        val state = SideEffectOps.measureState(first)
        assertEquals(state.nodes.size, 2)
        assertEquals(state.rels.size, 1)
        assertEquals(state.props.size, 2)
        assertEquals(state.labels.size, 2)
        val result = first.cypher("MATCH (n:A) RETURN n", Map.empty, ExecQuery).toOption.get
        assertEquals(result.rows.head("n"), CypherNode(Set("A"), CypherPropertyMap(Map("x" -> CypherInteger(1)))))
      finally first.close()
      val second = new OpenCypherAudit.Adapter(storage)
      try assertEquals(SideEffectOps.measureState(second).nodes.size, 0)
      finally second.close()
    }
  }

  test("unclassified errors cannot match the TCK wildcard error categories") {
    database { storage =>
      val graph = new OpenCypherAudit.Adapter(storage)
      try
        val missing = graph.cypher("RETURN missing(1)", Map.empty, ExecQuery).left.toOption.get
        assertEquals(missing.detail, "UnknownFunction")
        val failure = graph.cypher("RETURN date('invalid')", Map.empty, ExecQuery).left.toOption.get
        assertEquals(failure.errorType, "PandaDbExecutionError")
        assertEquals(failure.phase, "runtime")
        assertEquals(failure.detail, "Unclassified")
      finally graph.close()
    }
  }

  test("failed writes roll back only the current statement and preserve earlier pending changes") {
    database { storage =>
      val engine = new QueryEngine(new DerivedRelations(Vector.empty))
      Using.resource(storage.begin(writable = true)) { tx =>
        def run(text: String) = engine.execute(tx, engine.parse(text), Map.empty)
        run("CREATE (:Keep {n: 7})")
        val error = intercept[CypherFailure] {
          run("MATCH (k:Keep) SET k.n = 8 CREATE (:Discard {v: 1}) MERGE (:Bad {n:null})")
        }
        assertEquals(error.detail, "MergeReadOwnWrites")
        assertEquals(run("MATCH (k) RETURN k.n").rows, Vector(Vector(7L)))
        tx.commit()
      }
      Using.resource(storage.begin(writable = false)) { tx =>
        assertEquals(tx.nodes(None).map(_.properties("n")).toVector, Vector(7L))
      }
    }
  }
