package pandadb

import java.nio.file.{Files, Path}
import org.opencypher.tools.tck.api.*
import org.opencypher.tools.tck.constants.TCKQueries
import org.opencypher.tools.tck.values.*
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

/** Executes the pinned official TCK, including result and side-effect assertions. */
object OpenCypherAudit:
  private[pandadb] def input(value: CypherValue): Any = value match
    case CypherNull => null
    case CypherString(s) => s
    case CypherInteger(n) => n
    case CypherFloat(n) => n
    case CypherBoolean(b) => b
    case CypherNaN => Double.NaN
    case list: CypherList => list.elements.map(input).toVector
    case CypherPropertyMap(properties) => properties.view.mapValues(input).toMap
    case other => throw IllegalArgumentException(s"unsupported TCK parameter: $other")

  private[pandadb] def output(value: Any): CypherValue = value match
    case null => CypherNull
    case s: String => CypherString(s)
    case b: Boolean => CypherBoolean(b)
    case n: Long => CypherInteger(n)
    case n: Int => CypherInteger(n.toLong)
    case n: Double if n.isNaN => CypherNaN
    case n: Double => CypherFloat(n)
    case n: Float => CypherFloat(n.toDouble)
    // The official TCK represents temporal results using their ISO text.
    case value: (LocalTemporal.Value | CypherDuration) => CypherString(value.toString)
    case values: Seq[?] => CypherOrderedList(values.map(output).toList)
    case properties: Map[?, ?] =>
      CypherPropertyMap(properties.asInstanceOf[Map[String, Any]].view.mapValues(output).toMap)
    case PackStream.Structure(0x50, Vector(ns: Vector[?], rs: Vector[?], sequence: Vector[?])) =>
      val nodes = ns.map(n => output(n).asInstanceOf[CypherNode])
      val edges = rs.map(r => output(r).asInstanceOf[CypherRelationship])
      val steps = sequence.grouped(2).map { pair =>
        val id = pair(0).asInstanceOf[Long].toInt
        val node = nodes(pair(1).asInstanceOf[Long].toInt)
        if id > 0 then Forward(edges(id - 1), node) else Backward(edges(-id - 1), node)
      }.toList
      CypherPath(nodes.head, steps)
    case PackStream.Structure(0x72, Vector(_, kind: String, properties: Map[?, ?])) =>
      CypherRelationship(kind, output(properties).asInstanceOf[CypherPropertyMap])
    case PackStream.Structure(0x4e, Vector(_, labels: Vector[?], properties: Map[?, ?])) =>
      CypherNode(labels.map(_.toString).toSet, output(properties).asInstanceOf[CypherPropertyMap])
    case PackStream.Structure(0x52, Vector(_, _, _, kind: String, properties: Map[?, ?])) =>
      CypherRelationship(kind, output(properties).asInstanceOf[CypherPropertyMap])
    case other => throw IllegalArgumentException(s"unsupported TCK result value: ${other.getClass.getName}")

  private[pandadb] final class Adapter(storage: Storage) extends Graph with ProcedureSupport:
    private val tx = storage.begin(writable = true)
    private var procedures = Map.empty[String, ReadProcedure]
    private lazy val relations = new DerivedRelations(Vector.empty)
    private var engine = new QueryEngine(relations, procedures = procedures)

    override def registerProcedure(signature: String, values: CypherValueRecords): Unit =
      val pattern = """([^()]+)\(([^()]*)\)\s*::\s*\(([^()]*)\)\s*""".r
      val pattern(name, inputs, outputs) = signature.trim: @unchecked
      def columns(text: String) = text.split(",").toVector.map(_.trim).filter(_.nonEmpty).map { column =>
        val parts = column.split("::")
        parts(0).trim -> parts(1).trim.stripSuffix("?")
      }
      val arguments = columns(inputs)
      val fields = columns(outputs).map(_._1)
      val rows = values.rows.map(_.view.mapValues(input).toMap)
      procedures += name.trim -> ReadProcedure(arguments, fields, args =>
        rows.iterator.filter(row => arguments.map(a => row(a._1)) == args))
      engine = new QueryEngine(relations, procedures = procedures)

    var lastStage = "setup"

    override def cypher(query: String, params: Map[String, CypherValue], meta: QueryType): Graph.Result =
      lastStage = meta.toString
      var phase = "compile time"
      try
        if meta == SideEffectQuery then Right(measure(query))
        else
          val statement = engine.parse(query)
          phase = "runtime"
          val result = engine.execute(tx, statement, params.view.mapValues(input).toMap)
          Right(CypherValueRecords(result.fields.toList,
            result.rows.map(row => result.fields.zip(row.map(output)).toMap).toList))
      catch
        case ex: CypherFailure => Left(ExecutionFailed(ex.kind, ex.phase, ex.detail, Some(ex)))
        case ex: StackOverflowError => Left(ExecutionFailed("PandaDbStackOverflow", phase, "Unclassified", Some(ex)))
        case NonFatal(ex) =>
          val kind = if phase == "compile time" then "SyntaxError" else "PandaDbExecutionError"
          // Do not use the TCK wildcard errors: unclassified failures must not count as compliance.
          Left(ExecutionFailed(kind, phase, "Unclassified", Some(ex)))

    private def measure(query: String): CypherValueRecords =
      val nodes = tx.nodes(None).toVector
      def edges = nodes.flatMap(node => tx.adjacency(node.id, true, None)).distinctBy(_.id)
      def records(header: List[String], rows: Seq[Seq[Any]]) =
        CypherValueRecords(header, rows.map(row => header.zip(row.map(output)).toMap).toList)
      query match
        case TCKQueries.NODES_QUERY => records(List("id(n)"), nodes.map(n => Seq(n.id)))
        case TCKQueries.RELS_QUERY => records(List("id(r)"), edges.map(r => Seq(r.id)))
        case TCKQueries.LABELS_QUERY => records(List("label"), nodes.flatMap(_.labels).distinct.map(Seq(_)))
        case TCKQueries.NODE_PROPS_QUERY =>
          records(List("nodeId", "key", "value"), nodes.flatMap(n => n.properties.toVector.map((k, v) => Seq(n.id, k, v))))
        case TCKQueries.REL_PROPS_QUERY =>
          records(List("relId", "key", "value"), edges.flatMap(r => r.properties.toVector.map((k, v) => Seq(r.id, k, v))))
        case _ => throw IllegalArgumentException(s"unknown TCK measurement query: $query")

    // Each scenario owns an uncommitted transaction. Setup and execution share its writes.
    override def close(): Unit = tx.close()

  private def clean(value: String): String = value.replaceAll("[\\t\\r\\n]+", " ")
  private def identity(s: Scenario): String =
    s"${s.categories.mkString("/")}/${s.featureName}/${s.number.getOrElse(0)}/${s.exampleIndex.getOrElse(-1)}/${s.name}"

  def main(args: Array[String]): Unit =
    require(args.length % 2 == 0, "expected --output, --filter or --check followed by a value")
    val options = args.grouped(2).map(pair => pair(0) -> pair(1)).toMap
    require(options.keySet.subsetOf(Set("--output", "--filter", "--check")), "unknown audit option")
    val destination = Path.of(options.getOrElse("--output", "target/opencypher"))
    val filter = options.getOrElse("--filter", "")
    val required = options.get("--check").map { file =>
      Files.readAllLines(Path.of(file)).asScala.filter(line => line.nonEmpty && !line.startsWith("#")).toSet
    }.getOrElse(Set.empty)
    Files.createDirectories(destination)
    val directory = Files.createTempDirectory("pandadb-tck-")
    val scenarios = CypherTCK.allTckScenarios.filter(s => identity(s).contains(filter)).sortBy(identity)
    require(scenarios.nonEmpty, "no TCK scenarios matched")
    val outcomes = scala.collection.mutable.ArrayBuffer.empty[(String, String, Boolean, Boolean)]
    val passing = scala.collection.mutable.Set.empty[String]
    try Using.resource(new Storage(directory, 1024 * 1024)) { storage =>
      Using.resource(Files.newBufferedWriter(destination.resolve("scenarios.tsv"))) { writer =>
        writer.write("scenario\tcategory\tkind\tparsed\tpassed\tlast_stage\tdetail\n")
        scenarios.zipWithIndex.foreach { (scenario, index) =>
          val negative = scenario.steps.exists(_.isInstanceOf[ExpectError])
          val kind = if negative then "negative" else "positive"
          val queries = scenario.steps.collect { case Execute(query, ExecQuery, _) => query }
          val parsed = queries.nonEmpty && queries.forall { query =>
            try { Cypher.parseStatement(query); true }
            catch
              case _: StackOverflowError => false
              case NonFatal(_) => false
          }
          val graph = new Adapter(storage)
          var detail = ""
          val passed = try { scenario(graph).run(); true }
          catch
            case ex: scenario.ScenarioFailedException => detail = ex.getMessage; false
            case ex: StackOverflowError => detail = ex.toString; false
            case NonFatal(ex) => detail = ex.toString; false
          finally graph.close()
          outcomes += ((scenario.categories.mkString("/"), kind, parsed, passed))
          if passed then passing += identity(scenario)
          writer.write(Seq(identity(scenario), scenario.categories.mkString("/"), kind,
            parsed.toString, passed.toString, graph.lastStage, detail).map(clean).mkString("\t") + "\n")
          if (index + 1) % 250 == 0 then
            writer.flush()
            println(s"TCK ${index + 1}/${scenarios.size}, passed ${outcomes.count(_._4)}")
        }
      }
    }
    finally Using.resource(Files.walk(directory))(_.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists))
    val summary = Vector("category\tkind\tscenarios\tparsed\tpassed") ++
      outcomes.groupBy(x => (x._1, x._2)).toVector.sortBy(_._1).map { case ((category, kind), rows) =>
        s"$category\t$kind\t${rows.size}\t${rows.count(_._3)}\t${rows.count(_._4)}"
      }
    Files.writeString(destination.resolve("summary.tsv"), summary.mkString("\n") + "\n")
    Files.writeString(destination.resolve("passing.txt"), passing.toVector.sorted.mkString("\n") + "\n")
    for kind <- Vector("positive", "negative") do
      val rows = outcomes.filter(_._2 == kind)
      println(s"TCK M23 $kind: ${rows.size} scenarios, ${rows.count(_._3)} parsed, ${rows.count(_._4)} passed")
    println(s"Reports: ${destination.toAbsolutePath}")
    if options.contains("--check") && filter.isEmpty then
      val positive = outcomes.filter(_._2 == "positive")
      require(positive.size == 3201 && outcomes.size == 3896, "unexpected M23 scenario count")
      require(positive.forall(_._3), "a positive M23 main query failed to parse, see scenarios.tsv")
    val regressions = required -- passing
    require(regressions.isEmpty, s"${regressions.size} previously passing TCK scenarios failed or were not selected:\n" +
      regressions.toVector.sorted.mkString("\n"))
