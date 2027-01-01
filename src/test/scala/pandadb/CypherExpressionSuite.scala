package pandadb

import java.nio.file.Files
import scala.jdk.CollectionConverters.*
import scala.util.Using

class CypherExpressionSuite extends munit.FunSuite:
  private def check(run: ((String, Map[String, Any]) => QueryResult) => Unit): Unit =
    val directory = Files.createTempDirectory("pandadb-expressions-")
    try Using.resource(new Storage(directory, 1024 * 1024)) { storage =>
      val engine = new QueryEngine(new DerivedRelations(Vector.empty))
      run { (text, parameters) =>
        val query = engine.parse(text)
        Using.resource(storage.begin(query.writes)) { tx =>
          val result = engine.execute(tx, query, parameters)
          tx.commit()
          result
        }
      }
    }
    finally Using.resource(Files.walk(directory))(_.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists))

  test("quantifiers preserve three-valued logic, including empty lists and multiple matches") {
    check { query =>
      val values = Vector[Any](true, false, null)
      val lists = (0 to 4).flatMap(n => (0 until n).foldLeft(Vector(Vector.empty[Any])) { (rows, _) =>
        rows.flatMap(row => values.map(row :+ _))
      })
      for list <- lists do
        val yes = list.count(_ == true)
        val no = list.count(_ == false)
        val unknown = list.contains(null)
        val expected: Vector[Any] = Vector(
          if no > 0 then false else if unknown then null else true,
          if yes > 0 then true else if unknown then null else false,
          if yes > 0 then false else if unknown then null else true,
          if yes > 1 then false else if unknown then null else yes == 1
        )
        assertEquals(query("RETURN all(x IN $xs WHERE x), any(x IN $xs WHERE x), " +
          "none(x IN $xs WHERE x), single(x IN $xs WHERE x)", Map("xs" -> list)).rows, Vector(expected))
      assertEquals(query("RETURN all(x IN null WHERE x) AS v", Map.empty).rows, Vector(Vector(null)))
    }
  }

  test("list bindings shadow outer variables without leaking into the next projection") {
    check { query =>
      val result = query("WITH 99 AS x RETURN [x IN [1,2,3] WHERE x > 1 | x * 10] AS ys, " +
        "all(x IN [[1,2],[3]] WHERE all(x IN x WHERE x > 0)) AS ok, x", Map.empty)
      assertEquals(result.rows, Vector(Vector(Vector(20L, 30L), true, 99L)))
    }
  }

  test("arithmetic precedence, integer division and unary signs") {
    check { query =>
      val result = query("RETURN 2+3*4 AS a, (2+3)*4 AS b, 7/2 AS c, 7/2.0 AS d, " +
        "2^3^2 AS e, -$x AS f, +$x AS g, 11%3 AS h, -9223372036854775808 AS i", Map("x" -> 4L))
      assertEquals(result.rows, Vector(Vector(14L, 20L, 3L, 3.5, 64.0, -4L, 4L, 2L, Long.MinValue)))
      intercept[ArithmeticException] { query("RETURN 1/0", Map.empty) }
      intercept[ArithmeticException] { query("RETURN 9223372036854775807+1", Map.empty) }
    }
  }

  test("nested equality and IN distinguish unknown from definite mismatch") {
    check { query =>
      val result = query("RETURN null IN [] AS a, [null] IN [[null]] AS b, " +
        "[1,2] IN [[null,'x']] AS c, [1,2] IN [[null,2]] AS d, " +
        "[null,1]=[null,2] AS e, {a:null}={a:null} AS f, 2 IN [null,2] AS g", Map.empty)
      assertEquals(result.rows, Vector(Vector(false, null, false, null, false, null, true)))
    }
  }

  test("list access and slicing support negative, missing, null and extreme bounds") {
    check { query =>
      val result = query("WITH [10,20,30,40] AS xs RETURN xs[-1], xs[99], xs[1..-1], xs[..2], " +
        "xs[-2..], xs[null..], xs[9223372036854775807..], {a:[7]}['a'][0]", Map.empty)
      assertEquals(result.rows, Vector(Vector(40L, null, Vector(20L,30L), Vector(10L,20L),
        Vector(30L,40L), null, Vector.empty, 7L)))
      intercept[IllegalArgumentException] { query("RETURN [1][1.2]", Map.empty) }
    }
  }

  test("CASE evaluates only the selected branch and treats null as unknown") {
    check { query =>
      val result = query("RETURN CASE WHEN false THEN 1/0 WHEN true THEN 2 ELSE 3 END AS a, " +
        "CASE null WHEN null THEN 1 ELSE 2 END AS b, CASE 2 WHEN 1 THEN 1 WHEN 2 THEN 4 END AS c, " +
        "CASE WHEN null THEN 1 END AS d", Map.empty)
      assertEquals(result.rows, Vector(Vector(2L, 2L, 4L, null)))
    }
  }

  test("dynamic properties and keys use the current transaction contents") {
    check { query =>
      query("CREATE (:Person {name:'Ada', score:7})-[:KNOWS {since:2020}]->(:Person)", Map.empty)
      val result = query("MATCH (n:Person)-[r]->() SET n.score=8 " +
        "RETURN n[$key] AS score, properties(r)['since'] AS since, size(keys(n)) AS keys", Map("key" -> "score"))
      assertEquals(result.rows, Vector(Vector(8L, 2020L, 2L)))
    }
  }

  test("list functions, Unicode string size and XOR") {
    check { query =>
      val result = query("RETURN range(3,-1,-2) AS a, reverse('A😀') AS b, size('A😀') AS c, " +
        "head([]) AS d, tail([1,2]) AS e, last([1,2]) AS f, true XOR false AS g, " +
        "true XOR null AS h, 'abcd' STARTS WITH 'ab' AS i, 'abcd' CONTAINS 'bc' AS j", Map.empty)
      assertEquals(result.rows, Vector(Vector(Vector(3L,1L,-1L), "😀A", 2L, null, Vector(2L), 2L, true, null, true, true)))
      intercept[IllegalArgumentException] { query("RETURN range(1,3,0)", Map.empty) }
    }
  }

  test("unaliased expression headers preserve query spelling") {
    check { query =>
      val result = query("RETURN 1+2, Coalesce(null, 3), TRUE, [x IN [1] | x+1]", Map.empty)
      assertEquals(result.fields, Vector("1+2", "Coalesce(null, 3)", "TRUE", "[x IN [1] | x+1]"))
      assertEquals(result.rows, Vector(Vector(3L, 3L, true, Vector(2L))))
    }
  }

  test("comparison chains and null predicates obey Cypher precedence") {
    check { query =>
      val result = query("RETURN 1<2<3 AS a, 1<3<2 AS b, false = true IN [true,false] AS c, " +
        "(false AND null) IS NULL = (null AND false) IS NULL AS d, null<1>2 AS e", Map.empty)
      assertEquals(result.rows, Vector(Vector(true, false, false, true, false)))
    }
  }

  test("aggregates compose with expressions and preserve implicit grouping") {
    check { query =>
      val result = query("UNWIND [{k:'a',v:1},{k:'a',v:3},{k:'b',v:2},{k:'b',v:null}] AS x " +
        "RETURN x.k AS k, count(*) AS n, sum(x.v) AS total, avg(x.v) AS mean, " +
        "[v IN collect(x.v) | v*2] AS doubled, min(x.v) AS lo, max(x.v) AS hi ORDER BY k", Map.empty)
      assertEquals(result.rows, Vector(Vector("a", 2L, 4L, 2.0, Vector(2L,6L), 1L, 3L),
        Vector("b", 2L, 2L, 2.0, Vector(4L), 2L, 2L)))
      intercept[CypherFailure](query("UNWIND [1,1,2] AS x RETURN x+count(*) AS result ORDER BY result", Map.empty))
      assertEquals(query("UNWIND [1,1,2] AS x RETURN x, x+count(*) AS result ORDER BY x", Map.empty).rows,
        Vector(Vector(1L,3L), Vector(2L,3L)))
      assertEquals(query("UNWIND [1,2,2,null] AS x RETURN count(DISTINCT x), collect(DISTINCT x), sum(DISTINCT x)",
        Map.empty).rows, Vector(Vector(2L, Vector(1L,2L), 3L)))
      intercept[IllegalArgumentException] { query("UNWIND [1,2] AS x RETURN sum(count(x))", Map.empty) }
    }
  }

  test("empty aggregate input produces the specified identities") {
    check { query =>
      val result = query("UNWIND [] AS x RETURN count(*), collect(x), sum(x), avg(x), min(x), max(x), " +
        "size(collect(x)), 'fixed'", Map.empty)
      assertEquals(result.rows, Vector(Vector(0L, Vector.empty, 0L, null, null, null, 0L, "fixed")))
      assertEquals(query("UNWIND [] AS x RETURN x, count(*)", Map.empty).rows, Vector.empty)
    }
  }

  test("statistics and ordered aggregate limits operate on groups") {
    check { query =>
      val result = query("UNWIND [1,2,3,4] AS x RETURN percentileCont(x,0.5) AS a, " +
        "percentileDisc(x,0.5) AS b, stdevP(x) AS c", Map.empty)
      assertEquals(result.rows, Vector(Vector(2.5, 2.0, math.sqrt(1.25))))
      assertEquals(query("UNWIND [1,2,3] AS x RETURN sum(x) AS total ORDER BY total LIMIT 1", Map.empty).rows,
        Vector(Vector(6L)))
    }
  }

  test("scalar conversions and string functions preserve Unicode boundaries") {
    check { query =>
      val result = query("RETURN toInteger('9223372036854775807') AS a, toInteger('2.9') AS b, " +
        "toFloat('bad') AS c, toBoolean('TRUE') AS d, abs(-4) AS e, " +
        "substring('A😀B',1,1) AS f, right('A😀B',2) AS g, split('a|b|','|') AS h, " +
        "0xFF AS i, 0o10 AS j, .5 AS k", Map.empty)
      assertEquals(result.rows, Vector(Vector(Long.MaxValue, 2L, null, true, 4L, "😀", "😀B", Vector("a","b",""),
        255L, 8L, 0.5)))
    }
  }

  test("empty projections retain columns and mixed star projections retain scope") {
    check { query =>
      val empty = query("MATCH (a:Absent), (b:Absent) WITH * RETURN *", Map.empty)
      assertEquals(empty.fields, Vector("a", "b"))
      assertEquals(empty.rows, Vector.empty)
      assertEquals(query("WITH 1 AS a WITH *, 2 AS b RETURN *", Map.empty).rows, Vector(Vector(1L, 2L)))
    }
  }

  test("label predicates and paginated ordering work together") {
    check { query =>
      query("CREATE (:A:B {x:3}), (:A {x:1}), (:A:B {x:2})", Map.empty)
      assertEquals(query("MATCH (n) WHERE n:A:B RETURN n.x ORDER BY n.x SKIP 1 LIMIT 1", Map.empty).rows,
        Vector(Vector(3L)))
      assertEquals(query("RETURN null:A AS missing", Map.empty).rows, Vector(Vector(null)))
    }
  }

  test("heterogeneous sorting differs from partial relational comparisons") {
    check { query =>
      assertEquals(query("UNWIND [1,'x',[1,2],[1]] AS x RETURN min(x), max(x)", Map.empty).rows,
        Vector(Vector(Vector(1L), 1L)))
      assertEquals(query("RETURN 'x'<1 AS a, [1,2]<[1,3] AS b, [1,null]<[1,3] AS c, " +
        "$nan<1 AS d, $nan=$nan AS e, -0.0=0.0 AS f", Map("nan" -> Double.NaN)).rows,
        Vector(Vector(null, true, null, false, false, true)))
    }
  }

  test("MERGE creates once, sees prior writes and applies its matching action") {
    check { query =>
      val result = query("UNWIND [1,1,2] AS id MERGE (n:Person {id:id}) " +
        "ON CREATE SET n.visits=1 ON MATCH SET n.visits=n.visits+1 " +
        "RETURN DISTINCT n.id AS id, n.visits AS visits ORDER BY id", Map.empty)
      assertEquals(result.rows, Vector(Vector(1L,2L), Vector(2L,1L)))
      assertEquals(result.stats("nodes-created"), 2)
      assertEquals(query("MATCH (n:Person) RETURN count(*)", Map.empty).rows, Vector(Vector(2L)))
      query("MATCH (a:Person {id:1}), (b:Person {id:2}) MERGE (a)-[r:KNOWS]-(b) ON CREATE SET r.since=2026", Map.empty)
      query("MATCH (a:Person {id:1}), (b:Person {id:2}) MERGE (a)-[r:KNOWS]-(b) ON MATCH SET r.since=2027", Map.empty)
      assertEquals(query("MATCH ()-[r:KNOWS]->() RETURN r.since", Map.empty).rows, Vector(Vector(2027L)))
      intercept[IllegalArgumentException] { query("MERGE (:Person {id:null})", Map.empty) }
    }
  }

  test("scope checks run before evaluating empty inputs") {
    check { query =>
      val undefined = intercept[CypherFailure] { query("UNWIND [] AS x RETURN missing", Map.empty) }
      assertEquals(undefined.detail, "UndefinedVariable")
      assertEquals(undefined.phase, "compile time")
      val nested = intercept[CypherFailure] { query("UNWIND [] AS x RETURN sum(count(x))", Map.empty) }
      assertEquals(nested.detail, "NestedAggregation")
      val alias = intercept[CypherFailure] { query("WITH 1+2 RETURN 3", Map.empty) }
      assertEquals(alias.detail, "NoExpressionAlias")
      val collision = intercept[CypherFailure] { query("RETURN 1 AS x, 2 AS x", Map.empty) }
      assertEquals(collision.detail, "ColumnNameConflict")
      val overflow = intercept[CypherFailure] { query("RETURN 9223372036854775808", Map.empty) }
      assertEquals(overflow.detail, "IntegerOverflow")
    }
  }

  test("ordering can reference projected expressions after DISTINCT or aggregation") {
    check { query =>
      query("CREATE (:A {v:2}), (:A {v:1}), (:A {v:1})", Map.empty)
      assertEquals(query("MATCH (n:A) RETURN DISTINCT n.v ORDER BY n.v", Map.empty).rows,
        Vector(Vector(1L), Vector(2L)))
      assertEquals(query("MATCH (n:A) RETURN n.v, count(*) ORDER BY count(*) DESC", Map.empty).rows,
        Vector(Vector(1L, 2L), Vector(2L, 1L)))
    }
  }

  test("UNION scopes branches independently, aligns columns and distinguishes ALL") {
    check { query =>
      assertEquals(query("RETURN 1 AS a, 2 AS b UNION RETURN 2 AS b, 1 AS a", Map.empty).rows,
        Vector(Vector(1L, 2L)))
      assertEquals(query("RETURN null AS x UNION ALL RETURN null AS x", Map.empty).rows.size, 2)
      assertEquals(intercept[CypherFailure] {
        query("WITH 1 AS x RETURN x UNION RETURN x", Map.empty)
      }.detail, "UndefinedVariable")
      intercept[CypherFailure] { query("CREATE (:A) RETURN 1 AS a UNION RETURN 1 AS b", Map.empty) }
      assertEquals(query("MATCH (a:A) RETURN count(*)", Map.empty).rows, Vector(Vector(0L)))
    }
  }

  test("variable-length trails allow cycles but never reuse relationships") {
    check { query =>
      query("CREATE (a:A)-[:X]->(b:B)-[:Y]->(a), (a)-[:Z]->(a)", Map.empty)
      val result = query("MATCH p=(a:A)-[rs:X|Y*0..]->(b) RETURN length(p) AS n, " +
        "[r IN relationships(p) | type(r)] AS kinds, size(nodes(p)) AS k ORDER BY n", Map.empty)
      assertEquals(result.rows, Vector(Vector(0L, Vector.empty, 1L), Vector(1L, Vector("X"), 2L),
        Vector(2L, Vector("X","Y"), 3L)))
      assertEquals(query("MATCH (a:A)-[:Z*1..]-(a) RETURN count(*)", Map.empty).rows, Vector(Vector(1L)))
      assertEquals(query("MATCH (a:A)-[:X*1]->(b), (b)<-[:X]-(a) RETURN count(*)", Map.empty).rows, Vector(Vector(0L)))
      assertEquals(query("MATCH (a:A) RETURN [(a)-[r]->(b) WHERE b:B | type(r)] AS kinds", Map.empty).rows,
        Vector(Vector(Vector("X"))))
      assertEquals(query("MATCH (a:A) OPTIONAL MATCH p=(a)-[:MISSING*]->() RETURN p", Map.empty).rows, Vector(Vector(null)))
    }
  }

  test("Bolt driver decodes repeated nodes, reverse relationships and a zero-length path") {
    import org.neo4j.driver.{AuthTokens, GraphDatabase}
    val directory = Files.createTempDirectory("pandadb-driver-path-")
    try Using.resource(new Storage(directory, 1024 * 1024)) { storage =>
      val engine = new QueryEngine(new DerivedRelations(Vector.empty))
      Using.resource(new BoltServer(BoltConfig(java.net.InetAddress.getLoopbackAddress, 0), storage, engine)) { server =>
        Using.resource(GraphDatabase.driver(s"bolt://127.0.0.1:${server.port}", AuthTokens.none())) { driver =>
          Using.resource(driver.session()) { session =>
            val path = session.run("CREATE p=(a:A)<-[:X]-(b:B)-[:Y]->(a) RETURN p").single().get("p").asPath()
            assertEquals(path.length(), 2)
            assertEquals(path.start(), path.end())
            assertEquals(path.iterator().next().relationship().endNodeElementId(), path.start().elementId())
            val empty = session.run("MATCH p=(:A)-[*0]->() RETURN p").single().get("p").asPath()
            assertEquals(empty.length(), 0)
            assertEquals(empty.start(), empty.end())
          }
        }
      }
    }
    finally Using.resource(Files.walk(directory))(_.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists))
  }

  test("label and map updates maintain label lookups and clear replaced attributes") {
    check { query =>
      query("CREATE (:Old {id:'p',obsolete:1})", Map.empty)
      query("MATCH (n:Old) SET n:New, n += {score:1} REMOVE n:Old, n.obsolete", Map.empty)
      assertEquals(query("MATCH (n:Old {id:'p'}) RETURN n", Map.empty).rows.size, 0)
      assertEquals(query("MATCH (n:New {id:'p'}) RETURN n.score, n.obsolete", Map.empty).rows, Vector(Vector(1L,null)))
      query("MATCH (n:New) SET n = {id:'q', value:42}", Map.empty)
      assertEquals(query("MATCH (n:New {id:'p'}) RETURN n", Map.empty).rows.size, 0)
      assertEquals(query("MATCH (n:New {id:'q'}) RETURN n.score, n.value", Map.empty).rows, Vector(Vector(null,42L)))
    }
  }

  test("correlated subqueries, scoped filters and numeric parameters") {
    check { query =>
      query("CREATE (:A {id:1})-[:X]->(:B), (:A {id:2})", Map.empty)
      val result = query("MATCH (n:A) WHERE exists { MATCH (n)-->(b) WITH count(b) AS c WHERE c = $1 RETURN true } " +
        "WITH DISTINCT n.id AS id WHERE n.id = 1 RETURN id", Map("1" -> 1L))
      assertEquals(result.rows, Vector(Vector(1L)))
      intercept[CypherFailure] { query("MATCH (n) WHERE exists { MATCH (m) SET m.x=2 } RETURN n", Map.empty) }
      assertEquals(query("MATCH (n) RETURN count(n.x)", Map.empty).rows, Vector(Vector(0L)))
      assertEquals(query("MATCH (n:A) WHERE exists((n)-->(:Missing)) RETURN n", Map.empty).rows, Vector.empty)
      intercept[CypherFailure] { query("MATCH (n) RETURN (n)-->()", Map.empty) }
      intercept[CypherFailure] { query("RETURN false AND 1", Map.empty) }
    }
  }

  test("the demo rejects writes in UNION branches, calls and unbounded traversal") {
    Vector("RETURN 1 AS n UNION CREATE (a) RETURN a AS n", "CALL demo.rows()",
      "MATCH (a)-[*]->(b) RETURN b").foreach { text =>
      intercept[IllegalArgumentException] { BrowserQuery.forReadOnlyDemo(text) }
    }
  }

  test("long literals retain whitespace and embedded escapes") {
    check { query =>
      val value = " " + "xy" * 10000 + " "
      assertEquals(query("RETURN '" + value + "' AS v", Map.empty).rows, Vector(Vector(value)))
    }
  }

  test("graph argument types are checked before scanning even an empty graph") {
    check { query =>
      for text <- Vector("MATCH (n) RETURN type(n)", "MATCH p = (n) RETURN size(labels(p))",
          "RETURN properties([false])", "MATCH (n) WITH n AS x WHERE type(x) = 'T' RETURN x") do
        val error = intercept[CypherFailure](query(text, Map.empty))
        assertEquals((error.kind, error.phase, error.detail), ("SyntaxError", "compile time", "InvalidArgumentType"))
      val error = intercept[CypherFailure](query("WITH 123 AS x RETURN x.num", Map.empty))
      assertEquals((error.kind, error.phase, error.detail), ("TypeError", "compile time", "InvalidArgumentType"))
    }
  }

  test("dynamic graph arguments respect shadowing, maps and null propagation") {
    check { query =>
      val result = query("CREATE (x)-[r:T]->() WITH x, r, {a: 1} AS m " +
        "RETURN [x IN [r, null] | type(x)], properties(m).a, m.a, labels(null)", Map.empty)
      assertEquals(result.rows, Vector(Vector[Any](Vector("T", null), 1L, 1L, null)))
      val error = intercept[CypherFailure](query("RETURN labels($x)", Map("x" -> 1L)))
      assertEquals((error.kind, error.phase, error.detail), ("TypeError", "runtime", "InvalidArgumentValue"))
    }
  }

  test("time zones, calendar arithmetic and negative fractional durations") {
    check { query =>
      val row = query(
        """WITH datetime('2024-03-30T12:00+01:00[Europe/Stockholm]') AS t
          |RETURN duration.inSeconds(t, t + duration('P1D')).hours,
          |       (t + duration('PT24H')).hour,
          |       date.truncate('week', t),
          |       toString(duration({milliseconds:-250})),
          |       datetime.fromEpochMillis(-1).epochMillis""".stripMargin, Map.empty)
      assertEquals(row.rows, Vector(Vector(23L, 13L, java.time.LocalDate.of(2024, 3, 25), "PT-0.25S", -1L)))
      for expr <- Vector("date('2021-W53-1')", "duration('PT')", "duration({hours:'a'})",
        "datetime('2024-03-31T02:30+01:00[Europe/Stockholm]')") do
        intercept[IllegalArgumentException](query("RETURN " + expr, Map.empty))
    }
  }

  test("M23 whitespace cases checked directly against the original feature tables") {
    check { query =>
      def values(text: String): Vector[Any] = query(text, Map.empty).rows.map(_.head)
      val source = "UNWIND ['.*', '', ' ', 'one'] AS strings "
      val sorted = Vector[Any]("", " ", ".*", "one")
      assertEquals(values(source + "RETURN strings ORDER BY strings"), sorted)
      assertEquals(values(source + "RETURN strings ORDER BY strings DESC"), sorted.reverse)
      assertEquals(values(source + "WITH strings ORDER BY strings LIMIT 2 RETURN strings"), sorted.take(2))

      assertEquals(values("RETURN [null, [' a ', ' '], ' [ a ', ' [ ], ] ', ' [ ', [' '], ' ] '] AS literal"),
        Vector[Any](Vector(null, Vector(" a ", " "), " [ a ", " [ ], ] ", " [ ", Vector(" "), " ] ")))
      assertEquals(values("RETURN {a: ' { b : ', c: {d: ' '}, d: ' } '} AS literal"),
        Vector[Any](Map("a" -> " { b : ", "c" -> Map("d" -> " "), "d" -> " } ")))

      query("""CREATE (:TheLabel {name: 'ABCDEF'}), (:TheLabel {name: 'AB'}),
             |       (:TheLabel {name: 'abcdef'}), (:TheLabel {name: 'ab'}),
             |       (:TheLabel {name: ''}), (:TheLabel), (:TheLabel {name: ' Foo '}),
             |       (:TheLabel {name: '\nFoo\n'}), (:TheLabel {name: '\tFoo\t'})""".stripMargin, Map.empty)
      for op <- Vector("STARTS WITH", "ENDS WITH") do
        val prefix = s"MATCH (a) WHERE a.name $op "
        assertEquals(values(prefix + "' ' RETURN a.name AS name"), Vector[Any](" Foo "))
        assertEquals(values(prefix + "'\\n' RETURN a.name AS name"), Vector[Any]("\nFoo\n"))
    }
  }
