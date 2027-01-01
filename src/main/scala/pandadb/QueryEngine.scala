package pandadb

import java.time.ZonedDateTime
import java.util.Locale
import java.util.regex.Pattern
import pandadb.Cypher.*
import pandadb.spi.{BinaryAsset, TypedValue, ValueContext}
import scala.collection.mutable
import scala.math.Ordering

private[pandadb] final case class QueryResult(
    fields: Vector[String],
    rows: Vector[Vector[Any]],
    stats: Map[String, Int],
    plan: Option[Map[String, Any]] = None
)

private[pandadb] final case class ReadProcedure(
    inputs: Vector[(String, String)], outputs: Vector[String],
    invoke: Vector[Any] => Iterator[Map[String, Any]]
):
  def accepts(kind: String, value: Any): Boolean = value == null || (kind match
    case "INTEGER" => value.isInstanceOf[Long]
    case "FLOAT" | "NUMBER" => value.isInstanceOf[Number]
    case "STRING" => value.isInstanceOf[String]
    case "BOOLEAN" => value.isInstanceOf[Boolean]
    case "ANY" => true
    case _ => false)

private[pandadb] final class QueryEngine(
    relations: DerivedRelations, sources: BlobSources = BlobSources(), plugins: Plugins = Plugins.empty,
    procedures: Map[String, ReadProcedure] = Map.empty
):
  private val blobLoader = new BlobLoader(sources)
  def parse(query: String): Statement =
    val statement = Cypher.parseStatement(query)
    (statement +: statement.unions).foreach(_.clauses.foreach {
      case Clause.Call(name, args, outputs) =>
        val proc = procedures.getOrElse(name, throw CypherFailure("ProcedureError", "compile time", "ProcedureNotFound", s"unknown procedure: $name"))
        args.foreach { values =>
          if values.size != proc.inputs.size then throw CypherFailure("SyntaxError", "compile time", "InvalidNumberOfArguments", s"wrong argument count for $name")
          values.zip(proc.inputs).foreach {
            case (Expr.Literal(v, _), (key, kind)) if !proc.accepts(kind, v) =>
              throw CypherFailure("SyntaxError", "compile time", "InvalidArgumentType", s"$key requires $kind")
            case _ => ()
          }
        }
        outputs.toVector.flatten.foreach { (key, _) =>
          if !proc.outputs.contains(key) then throw CypherFailure("SyntaxError", "compile time", "UndefinedVariable", s"unknown output: $key")
        }
      case _ => ()
    })
    CypherValidation.validate(statement)
    statement

  def execute(tx: Storage#Tx, statement: Statement, params: Map[String, Any]): QueryResult =
    val execution = new Execution(tx, params)
    if statement.writes then tx.atomicStatement(execution.execute(statement)) else execution.execute(statement)

  private final case class Walk(nodes: Vector[Node], edges: Vector[Edge])
  private type Row = Map[String, Any]

  private final case class Vertex(
      key: String, labels: Vector[String], properties: Map[String, Expr]
  )
  private final case class Link(left: Vertex, direction: Direction, edge: EdgePattern, right: Vertex)

  private final class Execution(tx: Storage#Tx, params: Map[String, Any]):
    private val stats = mutable.Map.empty[String, Int].withDefaultValue(0)
    private val syntheticIds = mutable.Map.empty[(String, Long, Long), Long]
    private val constantPatterns = mutable.Map.empty[Expr, Any]
    private val regexPatterns = mutable.Map.empty[String, Pattern]
    private val matchers = mutable.Map.empty[(String, Int, Any), TypedValue => Boolean]
    private val queryTime = ZonedDateTime.now()
    private var anonymous = 0

    private val context = new ValueContext:
      def importBlob(location: String): BinaryAsset = blobLoader.load(location, tx.blobSizeLimit)
      def blob(bytes: Array[Byte], mimeType: String): BinaryAsset =
        require(bytes.length <= tx.blobSizeLimit, "BLOB exceeds configured size limit")
        BlobValue(mimeType, bytes).asInstanceOf[BinaryAsset]
      def read(asset: BinaryAsset): Array[Byte] = asset match
        case ref: BlobRef => tx.blob(ref)
        case content: BlobContent => content.content
        case _ => throw IllegalArgumentException("unknown plugin BLOB handle")
      def features(asset: BinaryAsset, signature: String)(compute: => Vector[Vector[Double]]): Vector[Vector[Double]] =
        asset match
          case ref: BlobRef => tx.features(ref, signature)(compute)
          case _: BlobContent => compute
          case _ => throw IllegalArgumentException("unknown plugin BLOB handle")

    private val derived = relations.properties
    private lazy val extracted = mutable.Map.empty[(Long, String), Any]

    private def property(node: Node, name: String): Any =
      if !derived.contains(name) then return nodeProps(node).getOrElse(name, null)
      def resolve(): Any =
        val current = if tx.writable then tx.node(node.id).getOrElse(deleted) else node
        val stored = current.properties
        derived.binding(current.labels, name) match
          case None => stored.getOrElse(name, null)
          case Some(binding) =>
            require(!stored.contains(name), s"stored property conflicts with derived property: $name")
            stored.get(binding.rule.from.property) match
              case None => null
              case Some(input) => binding.read(input, context, tx)
      // Read transactions have a fixed snapshot. Writes can replace a source or change its labels.
      if tx.writable then resolve() else extracted.getOrElseUpdate(node.id -> name, resolve())

    private def writable(value: GraphElement, name: String): Unit = value match
      case node: Node if derived.contains(name) => derived.writable(nodeLabels(node), name)
      case _ => ()

    private def stat(name: String, amount: Int = 1): Unit = stats.update(name, stats(name) + amount)

    def execute(statement: Statement, initial: Row = Map.empty): QueryResult =
      require(!statement.writes || tx.writable, "write in a read-only transaction")
      if statement.unions.nonEmpty then
        val results = (statement.copy(unions = Vector.empty) +: statement.unions).map { branch =>
          execute(branch.copy(explain = statement.explain))
        }
        val fields = results.head.fields
        val rows = results.flatMap { part =>
          val positions = fields.map(part.fields.indexOf(_))
          require(positions.forall(_ >= 0) && fields.size == part.fields.size, "UNION columns disagree")
          part.rows.map(row => positions.map(row))
        }
        val plan = Option.when(statement.explain)(Map("operatorType" -> (if statement.unionAll then "UnionAll" else "Union"),
          "children" -> results.flatMap(_.plan)))
        QueryResult(fields, if statement.unionAll then rows else rows.distinct, stats.toMap, plan)
      else if statement.explain then explain(statement)
      else (if initial.isEmpty then streamingCount(statement) else None).getOrElse {
        val writes = statement.writes
        var rows: IterableOnce[Row] = Vector(initial)
        var fields = Vector.empty[String]
        var scope = initial.keys.toVector
        var result = Vector.empty[Vector[Any]]
        statement.clauses.foreach {
          case Clause.Call(name, args, outputs) =>
            val procedure = procedures(name)
            val standalone = statement.clauses.size == 1
            val selected = outputs.filter(_.nonEmpty).getOrElse {
              if standalone then procedure.outputs.map(k => k -> k) else Vector.empty
            }
            val called = rows.iterator.flatMap { row =>
              val values = args match
                case Some(expressions) => expressions.map(evaluate(_, row))
                case None => procedure.inputs.map { (key, _) =>
                  params.getOrElse(key, throw CypherFailure("ParameterMissing", "compile time", "MissingParameter", s"missing parameter: $key"))
                }
              procedure.inputs.zip(values).foreach { case ((key, kind), value) =>
                if !procedure.accepts(kind, value) then throw CypherFailure("TypeError", "runtime", "InvalidArgumentType", s"$key requires $kind")
              }
              val records = procedure.invoke(values)
              if procedure.outputs.isEmpty then
                records.foreach(_ => ())
                Iterator.single(row)
              else records.map(record => row ++ selected.map((key, alias) => alias -> record(key)))
            }.toVector
            scope ++= selected.map(_._2)
            rows = called
            if standalone && selected.nonEmpty then
              fields = scope
              result = called.map(row => fields.map(key => external(row(key))))
          case Clause.Match(paths, where, optional) =>
            val plan = compile(paths)
            val names = variables(paths)
            scope = (scope ++ names).distinct
            val matched = rows.iterator.flatMap { row =>
              val matches = runMatch(row, plan, where)
              if optional && !matches.hasNext then Iterator.single(names.foldLeft(row) { (r, name) =>
                if r.contains(name) then r else r.updated(name, null)
              })
              else matches
            }
            rows = if writes then tx.measureMatch(matched.toVector) else matched
          case Clause.Create(paths) =>
            scope = (scope ++ variables(paths)).distinct
            rows = rows.iterator.map(row => paths.foldLeft(row)(createPath)).toVector
          case Clause.Merge(path, onCreate, onMatch) =>
            scope = (scope ++ variables(Vector(path))).distinct
            val plan = compile(Vector(path))
            rows = rows.iterator.flatMap { row =>
              val properties = path.first.properties.values.toVector ++ path.tail.flatMap { (_, edge, node) =>
                edge.properties.values.toVector ++ node.properties.values
              }
              if properties.exists(evaluate(_, row) == null) then
                throw CypherFailure("SemanticError", "runtime", "MergeReadOwnWrites", "MERGE properties cannot be null")
              val matches = runMatch(row, plan, None).toVector
              if matches.nonEmpty then matches.map(setProperties(_, onMatch))
              else
                val directed = path.copy(tail = path.tail.map { (direction, edge, node) =>
                  (if direction == Direction.Either then Direction.Out else direction, edge, node)
                })
                Vector(setProperties(createPath(row, directed), onCreate))
            }.toVector
          case Clause.SetProperties(items) =>
            rows = rows.iterator.map(setProperties(_, items)).toVector
          case Clause.Delete(items, detach) =>
            val current = rows.iterator.toVector
            val elements = current.flatMap(row => items.map(evaluate(_, row))).filter(_ != null)
            val graph = elements.flatMap {
              case element: GraphElement => Vector(element)
              case walk: Walk => walk.edges ++ walk.nodes
              case _ => throw IllegalArgumentException("DELETE requires a node, relationship or path")
            }.distinctBy(e => (e.getClass, e.id))
            graph.collect { case edge: Edge => edge }.foreach { edge =>
              tx.delete(edge, detach = false)
              stat("relationships-deleted")
            }
            graph.collect { case node: Node => node }.foreach { node =>
              if detach then
                val attached = (tx.adjacency(node.id, true, None) ++ tx.adjacency(node.id, false, None))
                  .map(_.id).toSet.size
                if attached > 0 then stat("relationships-deleted", attached)
              tx.delete(node, detach)
              stat("nodes-deleted")
            }
            rows = current
          case Clause.Unwind(value, variable) =>
            scope = (scope :+ variable).distinct
            val unwound = rows.iterator.flatMap { row =>
              evaluate(value, row) match
                case values: Vector[?] => values.map(item => row.updated(variable, item))
                case null => Vector.empty
                case scalar => Vector(row.updated(variable, scalar))
            }
            rows = if writes then unwound.toVector else unwound
          case Clause.With(projection, where) =>
            val (columns, projected) = project(rows.iterator, projection, scope, where)
            scope = columns
            rows = projected
          case Clause.Return(projection) =>
            val (columns, projected) = project(rows.iterator, projection, scope)
            fields = columns
            result = projected.map(row => columns.map(name => external(row(name))))
        }
        QueryResult(fields, result, stats.toMap)
      }

    private def setProperties(row: Row, items: Vector[(String, Update)]): Row =
      items.foldLeft(row) { case (current, (variable, update)) =>
        current(variable) match
          case value: GraphElement =>
            val updated = update match
              case Update.Property(key, expr) =>
                writable(value, key)
                val changed = tx.set(value, key, evaluate(expr, current))
                stat("properties-set")
                changed
              case Update.Labels(names, remove) => value match
                case n: Node =>
                  val before = nodeLabels(n)
                  val changed = tx.changeLabels(n.id, names, remove)
                  derived.checkLabels(changed.labels, changed.properties)
                  val delta = math.abs(changed.labels.size - before.size)
                  if delta > 0 then stat(if remove then "labels-removed" else "labels-added", delta)
                  changed
                case _ => throw IllegalArgumentException("labels require a node")
              case Update.Properties(expr, merge) =>
                def properties(element: GraphElement) = element match
                  case n: Node => nodeProps(n)
                  case r: Edge => edgeProps(r)
                val assignments = evaluate(expr, current) match
                  case source: GraphElement => properties(source).iterator.toMap
                  case m: Map[?, ?] => m.asInstanceOf[Map[String, Any]]
                  case _ => throw IllegalArgumentException("expected a property map, node or relationship")
                val removed = if merge then Set.empty[String] else properties(value).keySet.toSet -- assignments.keySet
                assignments.keysIterator.foreach(writable(value, _))
                removed.foreach(k => tx.set(value, k, null))
                assignments.foreach((k, v) => tx.set(value, k, v))
                val count = removed.size + assignments.size
                if count > 0 then stat("properties-set", count)
                value
            current.map {
              case (key, old: Node) if updated.isInstanceOf[Node] && old.id == updated.id => key -> updated
              case (key, old: Edge) if updated.isInstanceOf[Edge] && old.id == updated.id => key -> updated
              case pair => pair
            }
          case null => current
          case _ => throw IllegalArgumentException("SET requires a node or relationship")
      }

    private def equalityValue(expr: Expr): Option[Any] = expr match
      case Expr.Literal(value, _) => Some(value)
      case Expr.Parameter(name) => params.get(name)
      case _ => None

    private def nodeEquality(
        name: String, properties: Map[String, Expr], where: Option[Expr]
    ): Option[(String, Any)] =
      def lookup(side: Expr, value: Expr): Option[(String, Any)] = side match
        case Expr.Property(Expr.Variable(variable), property) if variable == name =>
          equalityValue(value).map(property -> _)
        case _ => None
      where match
        case Some(Expr.Binary(left, "=", right)) if properties.isEmpty =>
          lookup(left, right).orElse(lookup(right, left))
        case None if properties.size == 1 =>
          val (property, expr) = properties.head
          equalityValue(expr).map(property -> _)
        case _ => None

    private def streamingCount(statement: Statement): Option[QueryResult] = statement.clauses match
      case Vector(Clause.Match(Vector(Path(node, tail, None)), where, false),
          Clause.Return(Projection(Vector(item @ Item(Expr.Function("count", Vector(arg)), _, _)), false, order, None, None)))
          if !tx.writable && tail.isEmpty && node.labels.size <= 1 && order.isEmpty &&
            (arg == Expr.Star || node.variable.exists(name => arg == Expr.Variable(name))) =>
        nodeEquality(node.variable.getOrElse(""), node.properties, where)
          .filterNot { (property, value) =>
            derived.contains(property) || node.labels.nonEmpty && node.properties.contains(property) &&
              property == "id" && (value.isInstanceOf[String] || value.isInstanceOf[Boolean])
          }
          .map { (property, value) =>
            val count = if value == null || (value.isInstanceOf[Number] && value.asInstanceOf[Number].doubleValue().isNaN) then 0L else
              val exact = value match
                case n: Long => n > -(1L << 53) && n < (1L << 53)
                case _ => true
              tx.countProperty(node.labels.headOption, property, tx.propertyIndex(property, value), exact) {
                candidate => comparison(candidate, "=", value) == true
              }
            QueryResult(Vector(item.name), Vector(Vector(count)), Map.empty)
          }
      case _ => None

    private def explain(statement: Statement): QueryResult =
      def operator(name: String, args: Map[String, Any], children: Vector[Map[String, Any]]): Map[String, Any] =
        Map("operatorType" -> name, "args" -> args, "identifiers" -> Vector.empty[String], "children" -> children)
      def derived(name: String): Map[String, Any] =
        val rules = relations.named(name).map { binding =>
          Map("plugin" -> binding.provider.id, "from" -> s"${binding.from.label}.${binding.from.property}",
            "to" -> s"${binding.to.label}.${binding.to.property}")
        }
        operator("DerivedRelationship", Map("relationship" -> name, "rules" -> rules), Vector.empty)
      val operators = statement.clauses.zipWithIndex.flatMap {
        case (Clause.Match(paths, where, _), index) =>
          val plan = compile(paths)
          val vertices = plan.isolated ++ plan.stored.flatMap(link => Vector(link.left, link.right))
          val seeks = if index == 0 then vertices.distinct.flatMap { vertex =>
            indexLookup(vertex, where, Map.empty).map { (property, _) =>
              val args = Map("property" -> property) ++ vertex.labels.headOption.map("label" -> _)
              operator("GlobalPropertyIndexSeek", args, Vector.empty)
            }
          } else Vector.empty
          val graph = Option.when(plan.stored.nonEmpty || plan.isolated.nonEmpty)(operator("GraphMatch", Map.empty, seeks))
          graph.toVector ++ plan.derived.map(link => derived(link.edge.kind.get))
        case (Clause.Return(projection), _) =>
          val rules = projection.items.flatMap(item => nestedRules(item.expression)).distinct
          rules.map(derived) :+
            operator(if topKDependencies(projection).nonEmpty then "TopK" else "Projection", Map.empty, Vector.empty)
        case (clause, _) => Vector(operator(clause.productPrefix, Map.empty, Vector.empty))
      }
      val fields = statement.clauses.collectFirst {
        case Clause.Return(projection) => projection.items.filterNot(_.expression == Expr.Star).map(_.name)
      }.getOrElse(Vector.empty)
      QueryResult(fields, Vector.empty, Map.empty, Some(operator("PandaDB", Map.empty, operators)))

    private def nestedRules(expr: Expr): Vector[String] = expr match
      case Expr.Exists(paths, where) =>
        paths.flatMap(_.tail.flatMap(_._2.kind)).filter(kind => relations.named(kind).nonEmpty) ++
          where.toVector.flatMap(nestedRules)
      case Expr.Unary(_, expr) => nestedRules(expr)
      case Expr.Binary(left, _, right) => nestedRules(left) ++ nestedRules(right)
      case _ => Vector.empty

    private def variable(row: Row, name: String): Any =
      row.getOrElse(name, throw IllegalArgumentException(s"unbound variable: $name"))

    private def deleted: Nothing =
      throw CypherFailure("EntityNotFound", "runtime", "DeletedEntityAccess", "cannot read a deleted entity")

    private def nodeLabels(node: Node): Vector[String] =
      if tx.writable then tx.node(node.id).getOrElse(deleted).labels else node.labels

    private def nodeProps(node: Node): Map[String, Any] =
      if tx.writable then tx.node(node.id).getOrElse(deleted).properties else node.properties
    private def edgeProps(edge: Edge): Map[String, Any] =
      if tx.writable && !edge.derived then tx.edge(edge.id).getOrElse(deleted).properties
      else edge.properties

    private def evaluate(expr: Expr, row: Row): Any = expr match
      case Expr.Literal(value, _) => value
      case Expr.Variable(name) => variable(row, name)
      case Expr.Parameter(name) => params.getOrElse(name, throw IllegalArgumentException(s"missing parameter: $name"))
      case Expr.Record(items) => items.map((key, value) => key -> evaluate(value, row))
      case Expr.Values(items) => items.map(evaluate(_, row))
      case Expr.HasLabels(base, labels) => evaluate(base, row) match
        case null => null
        case node: Node => labels.forall(nodeLabels(node).contains)
        case _ => throw IllegalArgumentException("label predicate requires a node")
      case Expr.Quantifier(kind, variable, list, condition) =>
        CypherValues.quantify(kind, evaluate(list, row))(value => evaluate(condition, row.updated(variable, value)))
      case Expr.Comprehension(variable, list, condition, mapping) =>
        evaluate(list, row) match
          case null => null
          case values => CypherValues.list(values).iterator.map(value => row.updated(variable, value))
            .filter(bound => condition.forall(predicate(_, bound)))
            .map(bound => mapping.fold(bound(variable))(evaluate(_, bound))).toVector
      case Expr.Index(base, key) =>
        (evaluate(base, row), evaluate(key, row)) match
          case (node: Node, name: String) => property(node, name)
          case (node: Node, k) => CypherValues.index(nodeProps(node), k)
          case (edge: Edge, k) => CypherValues.index(edgeProps(edge), k)
          case (other, k) => CypherValues.index(other, k)
      case Expr.Slice(base, start, end) =>
        CypherValues.slice(evaluate(base, row), start.map(evaluate(_, row)), end.map(evaluate(_, row)))
      case Expr.Case(input, alternatives, default) =>
        val value = input.map(evaluate(_, row))
        alternatives.find { (condition, _) =>
          value match
            case Some(v) => CypherValues.equal(v, evaluate(condition, row)).contains(true)
            case None => predicate(condition, row)
        }.map((_, expression) => evaluate(expression, row)).getOrElse(default.fold[Any](null)(evaluate(_, row)))
      case Expr.CompareChain(first, rest) =>
        var previous = evaluate(first, row)
        var unknown = false
        val iterator = rest.iterator
        var failed = false
        while iterator.hasNext && !failed do
          val (op, expression) = iterator.next()
          val next = evaluate(expression, row)
          nullableBoolean(comparison(previous, op, next)) match
            case Some(false) => failed = true
            case None => unknown = true
            case _ => ()
          previous = next
        if failed then false else if unknown then null else true
      case Expr.Property(base, name) => evaluate(base, row) match
        case node: Node => property(node, name)
        case edge: Edge => edgeProps(edge).getOrElse(name, null)
        case blob: ResolvedBlob => blob.metadata.getOrElse(name, null)
        case typed: TypedValue => plugins.findType(typed).flatMap(_.preview(typed).get(name)).orNull
        case native: NativeValues.Value => NativeValues.component(native, name)
        case map: Map[?, ?] => map.asInstanceOf[Map[String, Any]].getOrElse(name, null)
        case null => null
        case _ => throw IllegalArgumentException("property access requires a graph element or map")
      case Expr.Subquery(statement) =>
        val branch = if statement.clauses.last.isInstanceOf[Clause.Return] then statement
          else statement.copy(clauses = statement.clauses :+ Clause.Return(Projection(
            Vector(Item(Expr.Literal(true, "true"), None)), false, Vector.empty, Some(Expr.Literal(1L, "1")))))
        execute(branch, row).rows.nonEmpty
      case Expr.PatternPredicate(path) => runMatch(row, compile(Vector(path)), None).hasNext
      case Expr.PatternList(path, condition, mapping) =>
        runMatch(row, compile(Vector(path)), condition).map(evaluate(mapping, _)).toVector
      case Expr.Function("exists", Vector(pattern: Expr.PatternPredicate)) => evaluate(pattern, row)
      case Expr.Function(name @ ("length" | "nodes" | "relationships"), Vector(arg)) =>
        evaluate(arg, row) match
          case null => null
          case walk: Walk => name match
            case "nodes" => walk.nodes
            case "relationships" => walk.edges
            case _ => walk.edges.size.toLong
          case _ => throw IllegalArgumentException(s"$name() requires a path")
      case Expr.Exists(paths, where) => runMatch(row, compile(paths), where).hasNext
      case Expr.Unary("NOT", inner) => nullableBoolean(evaluate(inner, row)).map(!_).orNull
      case Expr.Unary("IS NULL", inner) => evaluate(inner, row) == null
      case Expr.Unary("IS NOT NULL", inner) => evaluate(inner, row) != null
      case Expr.Unary("-", inner) => CypherValues.negate(evaluate(inner, row))
      case Expr.Unary("+", inner) => evaluate(inner, row) match
        case null => null
        case n: Number => n
        case _ => throw IllegalArgumentException("unary + expects a number")
      case Expr.Binary(left, "XOR", right) =>
        (for a <- nullableBoolean(evaluate(left, row)); b <- nullableBoolean(evaluate(right, row)) yield a != b).orNull
      case Expr.Binary(left, op @ ("+" | "-" | "*" | "/" | "%" | "^"), right) =>
        CypherValues.arithmetic(evaluate(left, row), op, evaluate(right, row))
      case Expr.Binary(left, "AND", right) =>
        nullableBoolean(evaluate(left, row)) match
          case Some(false) => false
          case a =>
            val b = nullableBoolean(evaluate(right, row))
            if b.contains(false) then false
            else if a.contains(true) && b.contains(true) then true else null
      case Expr.Binary(left, "OR", right) =>
        nullableBoolean(evaluate(left, row)) match
          case Some(true) => true
          case a =>
            val b = nullableBoolean(evaluate(right, row))
            if b.contains(true) then true
            else if a.contains(false) && b.contains(false) then false else null
      case Expr.Binary(left, "=~", right) =>
        val value = evaluate(left, row)
        if value == null then null
        else
          val constant = isConstant(right)
          val pattern = if constant then constantPatterns.getOrElseUpdate(right, evaluate(right, row))
            else evaluate(right, row)
          (value, pattern) match
            case (_, null) => null
            case (text: String, regex: String) =>
              val compiled = if constant then regexPatterns.getOrElseUpdate(regex, Pattern.compile(regex))
                else Pattern.compile(regex)
              compiled.matcher(text).matches()
            case (typed: TypedValue, _) =>
              matchers.getOrElseUpdate((typed.typeId, typed.codecVersion, pattern),
                plugins.propertyType(typed).prepareMatch(pattern, context))(typed)
            case (_: BinaryAsset, _) => throw IllegalArgumentException("=~ is not supported for BLOB values")
            case _ => null
      case Expr.Binary(left, op, right) => comparison(evaluate(left, row), op, evaluate(right, row))
      case Expr.Function("id", Vector(value)) => evaluate(value, row) match
        case element: GraphElement => element.id
        case null => null
        case _ => throw IllegalArgumentException("id() requires a graph element")
      case Expr.Function("elementid", Vector(value)) => evaluate(value, row) match
        case element: GraphElement => element.id.toString
        case null => null
        case _ => throw IllegalArgumentException("elementId() requires a graph element")
      case Expr.Function("labels", Vector(value)) => evaluate(value, row) match
        case node: Node => nodeLabels(node)
        case null => null
        case _ => throw CypherFailure("TypeError", "runtime", "InvalidArgumentValue", "labels() requires a node")
      case Expr.Function(name @ ("startnode" | "endnode"), Vector(value)) => evaluate(value, row) match
        case edge: Edge => tx.node(if name == "startnode" then edge.from else edge.to).orNull
        case null => null
        case _ => throw CypherFailure("TypeError", "runtime", "InvalidArgumentValue", s"$name() requires a relationship")
      case Expr.Function("type", Vector(value)) => evaluate(value, row) match
        case edge: Edge => edge.kind
        case null => null
        case _ => throw CypherFailure("TypeError", "runtime", "InvalidArgumentValue", "type() requires a relationship")
      case Expr.Function("coalesce", args) => args.iterator.map(evaluate(_, row)).find(_ != null).orNull
      case Expr.Function("keys", Vector(value)) => evaluate(value, row) match
        case null => null
        case n: Node => nodeProps(n).keys.toVector
        case e: Edge => edgeProps(e).keys.toVector
        case m: Map[?, ?] => m.keys.toVector
        case _ => throw CypherFailure("TypeError", "runtime", "InvalidArgumentValue", "keys() requires a graph element or map")
      case Expr.Function("properties", Vector(value)) => evaluate(value, row) match
        case null => null
        case n: Node => nodeProps(n)
        case e: Edge => edgeProps(e)
        case m: Map[?, ?] => m
        case _ => throw CypherFailure("TypeError", "runtime", "InvalidArgumentValue", "properties() requires a graph element or map")
      case Expr.Function("size", Vector(value)) => evaluate(value, row) match
        case null => null
        case s: String => s.codePointCount(0, s.length).toLong
        case values: Vector[?] => values.size.toLong
        case _ => throw IllegalArgumentException("size() requires a string or list")
      case Expr.Function("reverse", Vector(value)) => evaluate(value, row) match
        case null => null
        case s: String => new java.lang.StringBuilder(s).reverse().toString
        case values: Vector[?] => values.reverse
        case _ => throw IllegalArgumentException("reverse() requires a string or list")
      case Expr.Function(kind @ ("head" | "last" | "tail"), Vector(value)) => evaluate(value, row) match
        case null => null
        case value =>
          val values = CypherValues.list(value)
          kind match
            case "head" => values.headOption.orNull
            case "last" => values.lastOption.orNull
            case "tail" => values.drop(1)
      case Expr.Function("range", args) if args.size == 2 || args.size == 3 =>
        val values = args.map(evaluate(_, row))
        if values.contains(null) then null
        else
          if !values.forall(_.isInstanceOf[Long]) then throw CypherFailure("ArgumentError", "runtime", "InvalidArgumentType", "range() expects integer arguments")
          val start = values(0).asInstanceOf[Long]
          val end = values(1).asInstanceOf[Long]
          val step = values.lift(2).getOrElse(1L).asInstanceOf[Long]
          if step == 0 then throw CypherFailure("ArgumentError", "runtime", "NumberOutOfRange", "range() step cannot be zero")
          val count = if (step > 0 && start > end) || (step < 0 && start < end) then BigInt(0)
            else (BigInt(end) - BigInt(start)) / BigInt(step) + 1
          require(count <= Int.MaxValue, "range() result exceeds supported list size")
          Vector.tabulate(count.toInt)(index => (BigInt(start) + BigInt(step) * index).toLong)
      case Expr.Function("rand", Vector()) => java.util.concurrent.ThreadLocalRandom.current().nextDouble()
      case Expr.Function("exists", Vector(value)) => evaluate(value, row) != null
      case Expr.Function(name, args) if CypherFunctions.names(name) => CypherFunctions(name, args.map(evaluate(_, row)))
      case Expr.Function("duration", args) => CypherDuration.construct(args.map(evaluate(_, row)))
      case Expr.Constructor(t, method, args) if t.equalsIgnoreCase("duration") =>
        CypherDuration.difference(method.toLowerCase(java.util.Locale.ROOT), args.map(evaluate(_, row)))
      case Expr.Function(name, args) if LocalTemporal.constructors(name) =>
        LocalTemporal.construct(name, args.map(evaluate(_, row)), queryTime)
      case Expr.Function("point", Vector(value)) => Point.construct(evaluate(value, row))
      case Expr.Function("point", _) => throw IllegalArgumentException("point() expects one coordinate map")
      case Expr.Constructor(typeName, method, args) if LocalTemporal.constructors(typeName.toLowerCase(java.util.Locale.ROOT)) =>
        LocalTemporal.invoke(typeName.toLowerCase(java.util.Locale.ROOT), method.toLowerCase(java.util.Locale.ROOT), args.map(evaluate(_, row)))
      case Expr.Constructor(typeName, method, args) if typeName.equalsIgnoreCase("BLOB") =>
        constructBlob(method, args, row)
      case Expr.Constructor(typeName, method, args) =>
        plugins.construct(typeName, method, args.map(evaluate(_, row)), context)
      case other => throw IllegalArgumentException(s"unsupported expression: ${other.display}")

    private def constructBlob(method: String, args: Vector[Expr], row: Row): ResolvedBlob =
      (method.toLowerCase(Locale.ROOT), args) match
        case ("load", Vector(location)) => evaluate(location, row) match
          case path: String => blobLoader.load(path, tx.blobSizeLimit)
          case null => null
          case _ => throw IllegalArgumentException("BLOB.load() expects a path or URL string")
        case ("bytes", Vector(mime, bytes)) =>
          (evaluate(mime, row), evaluate(bytes, row)) match
            case (null, _) | (_, null) => null
            case (mimeType: String, content: Array[Byte]) =>
              require(BlobValue.isMimeType(mimeType), "invalid BLOB MIME type")
              require(content.length <= tx.blobSizeLimit, "BLOB exceeds configured size limit")
              BlobContent(content, mimeType)
            case _ => throw IllegalArgumentException("BLOB.bytes() expects a MIME type string and a byte array")
        case ("load", _) => throw IllegalArgumentException("BLOB.load() expects one argument: location")
        case ("bytes", _) => throw IllegalArgumentException("BLOB.bytes() expects two arguments: mimeType and data")
        case _ => throw IllegalArgumentException(s"unknown property constructor: BLOB.$method")

    private def isConstant(expr: Expr): Boolean = expr match
      case Expr.Literal(_, _) | Expr.Parameter(_) => true
      case Expr.Property(base, _) => isConstant(base)
      case Expr.Function(_, args) => args.forall(isConstant)
      case Expr.Constructor(_, _, args) => args.forall(isConstant)
      case Expr.Values(items) => items.forall(isConstant)
      case Expr.Record(items) => items.valuesIterator.forall(isConstant)
      case _ => false

    private def predicate(expr: Expr, row: Row): Boolean =
      nullableBoolean(evaluate(expr, row)).contains(true)

    private def nullableBoolean(value: Any): Option[Boolean] = value match
      case v: Boolean => Some(v)
      case null => None
      case _ => throw IllegalArgumentException("expected a Boolean predicate")

    private def order(left: Any, right: Any): Int = (left, right) match
      case (null, null) => 0
      case (null, _) => 1
      case (_, null) => -1
      case (l: Long, r: Long) => java.lang.Long.compare(l, r)
      case (l: Number, r: Number) =>
        if l.doubleValue() == r.doubleValue() then 0 else java.lang.Double.compare(l.doubleValue(), r.doubleValue())
      case (l: String, r: String) => l.compareTo(r)
      case (l: Boolean, r: Boolean) => l.compareTo(r)
      case (l: NativeValues.Value, r: NativeValues.Value) => NativeValues.compare(l, r)
      case (l: Vector[?], r: Vector[?]) =>
        l.zip(r).iterator.map((a, b) => order(a, b)).find(_ != 0).getOrElse(l.size.compare(r.size))
      case (l: Node, r: Node) => l.id.compare(r.id)
      case (l: Edge, r: Edge) => l.id.compare(r.id)
      case (l: Walk, r: Walk) =>
        val start = order(l.nodes.head, r.nodes.head)
        if start != 0 then start else order(l.edges, r.edges)
      case (l: Map[?, ?], r: Map[?, ?]) =>
        val a = l.asInstanceOf[Map[String, Any]]
        val b = r.asInstanceOf[Map[String, Any]]
        val keys = order(a.keys.toVector.sorted, b.keys.toVector.sorted)
        if keys != 0 then keys else order(a.toVector.sortBy(_._1).map(_._2), b.toVector.sortBy(_._1).map(_._2))
      case _ =>
        def rank(value: Any): Int = value match
          case _: Map[?, ?] => 0
          case _: Node => 1
          case _: Edge => 2
          case _: Vector[?] => 3
          case _: Walk => 4
          case _: String => 5
          case _: Boolean => 6
          case _: Number => 7
          case _ => throw IllegalArgumentException("incompatible comparison values")
        rank(left).compare(rank(right))

    private def partialOrder(left: Any, right: Any): Option[Int] = (left, right) match
      case (null, _) | (_, null) => None
      case (_: Number, _: Number) | (_: String, _: String) | (_: Boolean, _: Boolean) => Some(order(left, right))
      case (a: LocalTemporal.Value, b: LocalTemporal.Value) if a.getClass == b.getClass => Some(order(a, b))
      case (a: Vector[?], b: Vector[?]) =>
        val pairs = a.zip(b).iterator
        var compared = 0
        var unknown = false
        while pairs.hasNext && compared == 0 && !unknown do
          val (l, r) = pairs.next()
          partialOrder(l, r) match
            case Some(value) => compared = value
            case None => unknown = true
        if unknown then None else Some(if compared != 0 then compared else a.size.compare(b.size))
      case _ => None

    private def equivalent(left: Any, right: Any): Boolean = CypherValues.equal(left, right).contains(true)

    private def comparison(left: Any, op: String, right: Any): Any =
      if op == "IN" then CypherValues.contains(right, left)
      else if left == null || right == null then null
      else op match
        case "=" => CypherValues.equal(left, right).orNull
        case "<>" | "!=" => CypherValues.equal(left, right).map(!_).orNull
        case "STARTS WITH" | "ENDS WITH" | "CONTAINS" => (left, right) match
          case (a: String, b: String) => op match
            case "STARTS WITH" => a.startsWith(b)
            case "ENDS WITH" => a.endsWith(b)
            case "CONTAINS" => a.contains(b)
          case _ => null
        case ">" | "<" | ">=" | "<=" =>
          if left.isInstanceOf[Number] && right.isInstanceOf[Number] &&
              (left.asInstanceOf[Number].doubleValue().isNaN || right.asInstanceOf[Number].doubleValue().isNaN) then false
          else partialOrder(left, right).map { compared =>
            op match
              case ">" => compared > 0
              case "<" => compared < 0
              case ">=" => compared >= 0
              case "<=" => compared <= 0
          }.orNull
        case _ => throw IllegalArgumentException(s"unsupported comparison: $op")

    private def topKDependencies(projection: Projection): Option[Set[String]] =
      val eligible = projection.limit.nonEmpty && projection.order.nonEmpty && projection.skip.isEmpty && !projection.distinct &&
        !projection.items.exists(item => item.expression == Expr.Star || containsAggregate(item.expression))
      Option.when(eligible) {
        projection.order.foldLeft(Option(Set.empty[String])) { case (known, (expr, _)) =>
          for names <- known; needed <- dependencies(expr) yield names ++ needed
        }
      }.flatten

    private def orderKeys(projection: Projection): Ordering[Vector[Any]] =
      new Ordering[Vector[Any]]:
        def compare(a: Vector[Any], b: Vector[Any]): Int =
          var index = 0
          while index < a.size do
            val compared = order(a(index), b(index))
            if compared != 0 then return if projection.order(index)._2 then -compared else compared
            index += 1
          0

    private def canDefer(expr: Expr, row: Row): Boolean = expr match
      case Expr.Literal(_, _) => true
      case Expr.Parameter(name) => params.contains(name)
      case Expr.Variable(name) => row.contains(name)
      case Expr.Property(Expr.Variable(name), _) =>
        row.get(name).exists {
          case _: Node | _: Edge | null => true
          case _ => false
        }
      case Expr.Function("coalesce", args) => args.forall(canDefer(_, row))
      case _ => false

    private def topK(
        rows: Iterator[Row], items: Vector[Item], projection: Projection, sortNames: Set[String], limit: Int
    ): Vector[Row] =
      case class Entry(row: Row, ready: Row, keys: Vector[Any], ordinal: Long)
      val keys = orderKeys(projection)
      val ranking = new Ordering[Entry]:
        def compare(a: Entry, b: Entry): Int =
          val compared = keys.compare(a.keys, b.keys)
          if compared == 0 then java.lang.Long.compare(a.ordinal, b.ordinal) else compared
      val heap = mutable.PriorityQueue.empty[Entry](ranking)
      var ordinal = 0L
      rows.foreach { row =>
        val ready = items.iterator.filter(item => sortNames(item.name) || !canDefer(item.expression, row))
          .map(item => item.name -> evaluate(item.expression, row)).toMap
        val scope = row ++ ready
        val entry = Entry(row, ready, projection.order.map((expr, _) => evaluate(expr, scope)), ordinal)
        if heap.size < limit then heap.enqueue(entry)
        else if ranking.lt(entry, heap.head) then
          heap.dequeue()
          heap.enqueue(entry)
        ordinal += 1
      }
      tx.recordTopK(ordinal, heap.size)
      heap.dequeueAll.reverseIterator.map { entry =>
        items.map(item => item.name -> entry.ready.getOrElse(item.name, evaluate(item.expression, entry.row))).toMap
      }.toVector

    private def project(input: Iterator[Row], projection: Projection, scope: Vector[String], where: Option[Expr] = None): (Vector[String], Vector[Row]) =
      val source = input.buffered
      val items = projection.items.flatMap {
        case Item(Expr.Star, None, _) =>
          scope.sorted.map(name => Item(Expr.Variable(name), None))
        case Item(Expr.Star, _, _) => throw IllegalArgumentException("* cannot have an alias")
        case item => Vector(item)
      }
      val names = items.map(_.name)
      require(names.distinct.size == names.size, "duplicate result column")
      val bounded = for
        dependencies <- topKDependencies(projection) if where.isEmpty
        limit <- projection.limit.flatMap(equalityValue).collect { case n: Long if n > 0 && n <= Int.MaxValue => n.toInt }
      yield topK(source, items, projection, dependencies, limit)
      if bounded.nonEmpty then return names -> bounded.get

      val rows = source.toVector
      val projected = if items.exists(item => containsAggregate(item.expression)) then
        val keys = items.flatMap(item => groupingExpressions(item.expression)).distinct
        val groups = if rows.isEmpty && keys.isEmpty then Vector(Vector.empty[Row])
        else rows.groupBy(row => keys.map(evaluate(_, row))).values.toVector
        groups.map { group =>
          val representative = group.headOption.getOrElse(Map.empty)
          val values = items.map { item =>
            item.name -> evaluate(resolveAggregates(item.expression, group), representative)
          }.toMap
          values -> values
        }
      else rows.map { row => row -> items.map(item => item.name -> evaluate(item.expression, row)).toMap }

      val unique = if projection.distinct then projected.distinctBy { (_, values) =>
        names.map(values(_))
      } else projected

      def projectedExpression(expr: Expr): Expr = items.find(_.expression == expr) match
        case Some(item) => Expr.Variable(item.name)
        case None => expr.mapChildren(projectedExpression)
      val sorted = if projection.order.isEmpty then unique else unique.sortBy { (source, projected) =>
        projection.order.map((expr, _) => evaluate(projectedExpression(expr), source ++ projected))
      }(orderKeys(projection))
      val skipped = projection.skip match
        case None => sorted
        case Some(expr) => evaluate(expr, Map.empty) match
          case n: Long if n >= 0 => sorted.drop(Math.min(n, Int.MaxValue).toInt)
          case _: Long => throw CypherFailure("SyntaxError", "runtime", "NegativeIntegerArgument", "SKIP expects a nonnegative integer")
          case _ => throw CypherFailure("SyntaxError", "runtime", "InvalidArgumentType", "SKIP expects an integer")
      val capped = projection.limit match
        case None => skipped
        case Some(expr) => evaluate(expr, Map.empty) match
          case n: Long if n >= 0 => skipped.take(Math.min(n, Int.MaxValue).toInt)
          case _: Long => throw CypherFailure("SyntaxError", "runtime", "NegativeIntegerArgument", "LIMIT expects a nonnegative integer")
          case _ => throw CypherFailure("SyntaxError", "runtime", "InvalidArgumentType", "LIMIT expects an integer")
      val condition = where.map(projectedExpression)
      names -> capped.collect { case (before, result) if condition.forall(predicate(_, before ++ result)) => result }

    private val aggregateNames = CypherValidation.aggregates

    private def isAggregate(expr: Expr): Boolean = expr match
      case Expr.Function(name, _) => aggregateNames(name)
      case _ => false

    private def containsAggregate(expr: Expr): Boolean = isAggregate(expr) || expr.children.exists(containsAggregate)

    private def groupingExpressions(expr: Expr, bound: Set[String] = Set.empty): Vector[Expr] =
      if isAggregate(expr) then Vector.empty
      else if !containsAggregate(expr) then
        if (dependencies(expr).getOrElse(Set("?")) -- bound).nonEmpty then Vector(expr) else Vector.empty
      else expr match
        case Expr.Quantifier(_, variable, list, condition) =>
          groupingExpressions(list, bound) ++ groupingExpressions(condition, bound + variable)
        case Expr.Comprehension(variable, list, condition, mapping) =>
          groupingExpressions(list, bound) ++ (condition.toVector ++ mapping).flatMap(groupingExpressions(_, bound + variable))
        case _ => expr.children.flatMap(groupingExpressions(_, bound))

    private def resolveAggregates(expr: Expr, group: Vector[Row]): Expr = expr match
      case Expr.Function(name, args) if aggregateNames(name) =>
        require(!args.exists(containsAggregate), "aggregate functions cannot be nested")
        val percentile = name == "percentilecont" || name == "percentiledisc"
        require(args.size == (if percentile then 2 else 1), s"invalid argument count for $name()")
        val (arg, distinct) = args.head match
          case Expr.Distinct(value) => value -> true
          case value => value -> false
        require(arg != Expr.Star || (name == "count" && !distinct), "only count(*) accepts *")
        val raw = if arg == Expr.Star then group.map(_ => 1L) else group.map(evaluate(arg, _)).filter(_ != null)
        val values = if distinct then raw.distinct else raw
        val result: Any = name match
          case "count" => values.size.toLong
          case "collect" => values
          case "min" | "max" =>
            values.reduceOption { (a, b) => if (order(a, b) < 0) == (name == "min") then a else b }.orNull
          case "sum" => values.foldLeft[Any](0L) { (total, value) =>
            require(value.isInstanceOf[Number], "sum() requires numbers")
            CypherValues.arithmetic(total, "+", value)
          }
          case "avg" | "stdev" | "stdevp" | "percentilecont" | "percentiledisc" =>
            val numbers = values.map {
              case n: Number => n.doubleValue()
              case _ => throw IllegalArgumentException(s"$name() requires numbers")
            }
            val mean = numbers.foldLeft(0.0)(_ + _) / numbers.size
            name match
              case "avg" => if numbers.isEmpty then null else mean
              case "stdev" | "stdevp" =>
                if numbers.size <= 1 then 0.0
                else numbers.map(x => (x - mean) * (x - mean)).sum /
                  (if name == "stdev" then numbers.size - 1 else numbers.size) match
                    case variance => math.sqrt(variance)
              case _ =>
                val fraction = evaluate(args(1), group.headOption.getOrElse(Map.empty)) match
                  case n: Number if n.doubleValue() >= 0 && n.doubleValue() <= 1 => n.doubleValue()
                  case _ => throw CypherFailure("ArgumentError", "runtime", "NumberOutOfRange", "percentile must be between 0 and 1")
                if numbers.isEmpty then null
                else
                  val sorted = numbers.sorted
                  if name == "percentiledisc" then sorted(math.max(0, math.ceil(fraction * sorted.size).toInt - 1))
                  else
                    val index = fraction * (sorted.size - 1)
                    val lower = math.floor(index).toInt
                    sorted(lower) + (sorted(math.ceil(index).toInt) - sorted(lower)) * (index - lower)
        Expr.Literal(result, expr.display)
      case other => other.mapChildren(resolveAggregates(_, group))

    private def external(value: Any, includeContent: Boolean = true): Any = value match
      case Walk(nodes, edges) =>
        val uniqueNodes = nodes.distinctBy(_.id)
        val uniqueEdges = edges.distinctBy(_.id)
        val nodeOffsets = uniqueNodes.zipWithIndex.map((n, i) => n.id -> i.toLong).toMap
        val edgeOffsets = uniqueEdges.zipWithIndex.map((r, i) => r.id -> (i.toLong + 1)).toMap
        val sequence = edges.indices.toVector.flatMap { i =>
          val edge = edges(i)
          val index = edgeOffsets(edge.id)
          Vector(if edge.from == nodes(i).id then index else -index, nodeOffsets(nodes(i + 1).id))
        }
        val unbound = uniqueEdges.map { edge =>
          val props = edgeProps(edge).map((key, value) => key -> external(value, false))
          PackStream.Structure(0x72, Vector(edge.id, edge.kind, props))
        }
        PackStream.Structure(0x50, Vector(uniqueNodes.map(external(_, false)), unbound, sequence))
      case node: Node =>
        val props = nodeProps(node).map((key, value) => key -> external(value, false))
        PackStream.Structure(0x4e, Vector(node.id, nodeLabels(node), props))
      case edge: Edge =>
        val props = edgeProps(edge).map((key, value) => key -> external(value, false))
        PackStream.Structure(0x52, Vector(edge.id, edge.from, edge.to, edge.kind, props))
      case blob: BlobRef =>
        if includeContent then blob.metadata.updated("content", tx.blob(blob)) else blob.metadata
      case blob: BlobContent =>
        if includeContent then blob.metadata.updated("content", blob.content) else blob.metadata
      case typed: TypedValue =>
        val provider = plugins.findType(typed)
        val typeName = provider.fold(typed.typeId)(_.name)
        val meta = Map("$type" -> typeName, "codecVersion" -> typed.codecVersion.toLong,
          "typeName" -> typeName, "preview" -> provider.fold(Map.empty[String, Any])(_.preview(typed)))
        val withOriginal = typed.original.fold(meta)(asset => meta.updated("original", external(asset, includeContent)))
        if includeContent then withOriginal.updated("payload", typed.payload) else withOriginal
      case list: Vector[?] => list.map(external(_, includeContent))
      case map: Map[?, ?] => map.asInstanceOf[Map[String, Any]].map((key, item) => key -> external(item, includeContent))
      case other => other

    private def createPath(initial: Row, path: Path): Row =
      def create(row: Row, pattern: NodePattern): (Row, Node) =
        pattern.variable.flatMap(row.get) match
          case Some(node: Node) =>
            require(pattern.labels.isEmpty && pattern.properties.isEmpty, "CREATE cannot redeclare a bound node")
            row -> node
          case Some(_) => throw IllegalArgumentException("bound CREATE endpoint must be a node")
          case None =>
            derived.checkLabels(pattern.labels, pattern.properties)
            val node = tx.createNode(pattern.labels, evaluateProperties(pattern.properties, row))
            stat("nodes-created")
            if node.labels.nonEmpty then stat("labels-added", node.labels.size)
            val propertyCount = node.properties.size
            if propertyCount > 0 then stat("properties-set", propertyCount)
            bind(row, pattern.variable, node) -> node

      val first = create(initial, path.first)
      val nodes = Vector.newBuilder[Node]
      val edges = Vector.newBuilder[Edge]
      nodes += first._2
      val created = path.tail.foldLeft(first) { case ((row, left), (direction, pattern, rightPattern)) =>
        require(direction != Direction.Either, "CREATE requires a relationship direction")
        val kind = pattern.kind.getOrElse(throw IllegalArgumentException("CREATE requires a relationship type"))
        require(relations.named(kind).isEmpty, "derived relationships cannot be created")
        require(pattern.variable.forall(!row.contains(_)), "relationship variable already defined")
        val (extended, right) = create(row, rightPattern)
        val (from, to) = if direction == Direction.Out then (left, right) else (right, left)
        val edge = tx.createEdge(from, to, kind, evaluateProperties(pattern.properties, extended))
        stat("relationships-created")
        val propertyCount = edge.properties.size
        if propertyCount > 0 then stat("properties-set", propertyCount)
        nodes += right
        edges += edge
        bind(extended, pattern.variable, edge) -> right
      }._1
      path.variable.fold(created)(key => created.updated(key, Walk(nodes.result(), edges.result())))

    private def bind(row: Row, name: Option[String], value: Any): Row = name.fold(row)(row.updated(_, value))

    private def evaluateProperties(props: Map[String, Expr], row: Row): Map[String, Any] =
      props.map((name, expr) => name -> evaluate(expr, row))

    private def variables(paths: Vector[Path]): Vector[String] = paths.flatMap { path =>
      path.variable.toVector ++ path.first.variable.toVector ++ path.tail.flatMap((_, edge, node) => edge.variable.toVector ++ node.variable.toVector)
    }.distinct

    private final case class MatchPlan(isolated: Vector[Vertex], stored: Vector[Link], derived: Vector[Link], paths: Vector[Path])

    private def compile(paths: Vector[Path]): MatchPlan =
      def vertex(node: NodePattern): Vertex =
        val key = node.variable.getOrElse {
          anonymous += 1
          s"\u0000$anonymous"
        }
        Vertex(key, node.labels, node.properties)

      val isolated = Vector.newBuilder[Vertex]
      val links = Vector.newBuilder[Link]
      paths.foreach { path =>
        var left = vertex(path.first)
        if path.tail.isEmpty then isolated += left
        path.tail.foreach { (direction, edge, node) =>
          val right = vertex(node)
          links += Link(left, direction, edge, right)
          left = right
        }
      }
      val (derived, stored) = links.result().partition(_.edge.kind.exists(relations.named(_).nonEmpty))
      val traversal = paths.exists(p => p.variable.isDefined || p.tail.exists(_._2.bounds.isDefined))
      MatchPlan(isolated.result(), stored, derived, if traversal then paths else Vector.empty)

    private def runMatch(base: Row, plan: MatchPlan, where: Option[Expr]): Iterator[Row] =
      if plan.paths.nonEmpty then
        val initial = Iterator.single((base, Set.empty[Long]))
        return plan.paths.foldLeft(initial) { (rows, path) =>
          rows.flatMap((row, used) => traverse(path, row, used))
        }.map(_._1).filter(row => where.forall(predicate(_, row)))

      def conjuncts(expr: Expr): Vector[Expr] = expr match
        case Expr.Binary(left, "AND", right) => conjuncts(left) ++ conjuncts(right)
        case other => Vector(other)
      val filters = where.toVector.flatMap(conjuncts).flatMap(expr => dependencies(expr).map(_ -> expr))
      def safePredicate(row: Row): Boolean =
        filters.forall { (keys, expr) => !keys.subsetOf(row.keySet) || predicate(expr, row) }

      val initial = plan.isolated.sortBy(vertex => -selectivity(vertex, base)).foldLeft(Iterator.single(base)) {
        (rows, vertex) =>
          rows.flatMap(row => candidates(vertex, row, where = where).map(n => row.updated(vertex.key, n)))
            .filter(safePredicate)
      }
      val ordered = plan.stored.sortBy(link => -Math.max(selectivity(link.left, base, where),
        selectivity(link.right, base, where)))
      val matches = (ordered ++ plan.derived).foldLeft(initial.map(row => row -> Set.empty[Long])) { (rows, link) =>
        rows.flatMap { (row, used) =>
          expand(link, row, where, safePredicate).filterNot((_, edge) => used(edge.id))
            .map((extended, edge) => extended -> (used + edge.id))
        }
      }
      matches.map(_._1).filter(row => where.forall(predicate(_, row)))
        .map(_.filterNot(_._1.startsWith("\u0000")))

    private def dependencies(expr: Expr): Option[Set[String]] = expr match
      case Expr.Variable(name) => Some(Set(name))
      case Expr.Property(base, _) => dependencies(base)
      case Expr.Literal(_, _) | Expr.Parameter(_) => Some(Set.empty)
      case Expr.Subquery(_) | Expr.PatternPredicate(_) | Expr.PatternList(_, _, _) | Expr.Exists(_, _) | Expr.Star | Expr.Constructor(_, _, _) | Expr.Function("rand", _) => None
      case Expr.Quantifier(_, variable, list, condition) =>
        for l <- dependencies(list); p <- dependencies(condition) yield l ++ (p - variable)
      case Expr.Comprehension(variable, list, condition, mapping) =>
        for
          l <- dependencies(list)
          scoped <- (condition.toVector ++ mapping).foldLeft(Option(Set.empty[String])) { (known, e) =>
            for a <- known; b <- dependencies(e) yield a ++ b
          }
        yield l ++ (scoped - variable)
      case _ => expr.children.foldLeft(Option(Set.empty[String])) { (known, e) =>
        for a <- known; b <- dependencies(e) yield a ++ b
      }

    private def selectivity(vertex: Vertex, row: Row, where: Option[Expr] = None): Int =
      if row.contains(vertex.key) then 100
      else if vertex.labels.nonEmpty && (vertex.properties.contains("id") ||
        nodeEquality(vertex.key, Map.empty, where).exists(_._1 == "id")) then 50
      else vertex.labels.size + 2 * vertex.properties.size

    private def indexLookup(vertex: Vertex, where: Option[Expr], row: Row): Option[(String, Array[Byte])] =
      def boundValue(expr: Expr): Option[Any] = expr match
        case Expr.Variable(name) => row.get(name)
        case _ => equalityValue(expr)

      val id = vertex.properties.get("id").flatMap(boundValue)
      if vertex.labels.nonEmpty && id.exists(value => value.isInstanceOf[String] || value.isInstanceOf[Boolean]) then None
      else
        val inline = vertex.properties.iterator.filter(_._1 != "id").flatMap { (name, expr) =>
          boundValue(expr).map(name -> _)
        }
        val candidates = id.map("id" -> _).iterator ++ inline ++ nodeEquality(vertex.key, Map.empty, where).iterator
        candidates.filterNot(pair => derived.contains(pair._1)).flatMap { (property, value) =>
          tx.propertyIndex(property, value).map(property -> _)
        }.nextOption()

    private def candidates(
        vertex: Vertex, row: Row, endpoint: Option[Endpoint] = None, where: Option[Expr] = None
    ): Iterator[Node] =
      val label = vertex.labels.headOption.orElse(endpoint.map(_.label))
      val (candidates, idChecked) = row.get(vertex.key) match
        case Some(node: Node) if !tx.writable => Iterator.single(node) -> false
        case Some(node: Node) => tx.node(node.id).iterator -> false
        case Some(_) => Iterator.empty -> false
        case None => indexLookup(vertex, where, row) match
          case Some((_, prefix)) => tx.indexedNodes(prefix, label) -> false
          case None =>
            val id = vertex.properties.get("id").map(evaluate(_, row))
            val exact = label.isDefined && id.exists {
              case value: String => !value.exists(Character.isSurrogate)
              case _: Boolean => true
              case _ => false
            }
            tx.nodes(label, id) -> exact
      candidates.filter(node => vertexAllowed(vertex, node, row, idChecked) &&
        endpoint.forall(e => node.labels.contains(e.label)))

    private def vertexAllowed(vertex: Vertex, node: Node, row: Row, idChecked: Boolean = false): Boolean =
      vertex.labels.forall(node.labels.contains) && vertex.properties.forall { (key, expr) =>
        (idChecked && key == "id") ||
          (if derived.contains(key) then comparison(property(node, key), "=", evaluate(expr, row)) == true
           else node.properties.get(key).exists(value => comparison(value, "=", evaluate(expr, row)) == true))
      }

    private final case class Trail(row: Row, walk: Walk, used: Set[Long])

    private def traverse(path: Path, base: Row, used: Set[Long]): Iterator[(Row, Set[Long])] =
      val first = path.first
      val start = Vertex(first.variable.getOrElse("\u0000start"), first.labels, first.properties)
      val initial = candidates(start, base).map { node =>
        Trail(bind(base, first.variable, node), Walk(Vector(node), Vector.empty), used)
      }
      val completed = path.tail.foldLeft(initial) { case (trails, (direction, edge, end)) =>
        trails.flatMap(trail => segment(trail, direction, edge, end))
      }
      completed.map(trail => bind(trail.row, path.variable, trail.walk) -> trail.used)

    // Each branch owns its used relationship IDs. Nodes may repeat, including the start of a cycle.
    private def segment(start: Trail, direction: Direction, edge: EdgePattern, end: NodePattern): Iterator[Trail] =
      val bounds = edge.bounds.getOrElse(Bounds(1, Some(1)))
      val offset = start.walk.edges.size
      val left = Vertex("\u0000from", Vector.empty, Map.empty)
      val right = Vertex("\u0000to", Vector.empty, Map.empty)
      val link = Link(left, direction, edge.copy(variable = None, bounds = None), right)
      val target = Vertex(end.variable.getOrElse(right.key), end.labels, end.properties)
      val boundEdges = edge.variable.flatMap(start.row.get)
      def nextSteps(trail: Trail): Iterator[Trail] =
        val depth = trail.walk.edges.size - offset
        if bounds.max.exists(depth >= _) then Iterator.empty
        else
          val row = trail.row.updated(left.key, trail.walk.nodes.last)
          expand(link, row, None, _ => true).collect {
            case (result, relationship) if !trail.used(relationship.id) && boundEdges.forall {
              case values: Vector[?] => values.lift(depth).exists(equivalent(_, relationship))
              case existing: Edge => depth == 0 && existing.id == relationship.id
              case _ => false
            } =>
              val node = result(right.key).asInstanceOf[Node]
              Trail(trail.row, Walk(trail.walk.nodes :+ node, trail.walk.edges :+ relationship), trail.used + relationship.id)
          }
      val trails = new Iterator[Trail]:
        private var stack = List[Iterator[Trail]](Iterator.single(start))
        def hasNext: Boolean =
          while stack.nonEmpty && !stack.head.hasNext do stack = stack.tail
          stack.nonEmpty
        def next(): Trail =
          if !hasNext then throw new NoSuchElementException()
          val current = stack.head.next()
          stack = nextSteps(current) :: stack
          current
      trails.flatMap { trail =>
        val depth = trail.walk.edges.size - offset
        val node = trail.walk.nodes.last
        val matchesEnd = end.variable.flatMap(start.row.get).forall(equivalent(_, node))
        if depth < bounds.min || !matchesEnd then Iterator.empty
        else
          val value = if edge.bounds.isDefined then trail.walk.edges.drop(offset) else trail.walk.edges.last
          val row = bind(bind(start.row, edge.variable, value), end.variable, node)
          Iterator.single(trail.copy(row = row)).filter(_ =>
            boundEdges.forall(equivalent(_, value)) && vertexAllowed(target, node, row))
      }

    private def expand(link: Link, row: Row, where: Option[Expr], permit: Row => Boolean): Iterator[(Row, Edge)] =
      if link.edge.alternatives.nonEmpty then
        return (link.edge.kind.toVector ++ link.edge.alternatives).iterator.flatMap { kind =>
          expand(link.copy(edge = link.edge.copy(kind = Some(kind), alternatives = Vector.empty)), row, where, permit)
        }
      val directions = link.direction match
        case Direction.Out => Vector((link.left, link.right, true))
        case Direction.In => Vector((link.right, link.left, true))
        case Direction.Either => Vector((link.left, link.right, true), (link.right, link.left, false))

      directions.iterator.flatMap { (from, to, includeSelf) =>
        def pair(a: Node, b: Node): Option[Row] =
          if (!includeSelf && a.id == b.id) || (from.key == to.key && a.id != b.id) then None
          else
            val extended = row.updated(from.key, a).updated(to.key, b)
            Option.when(permit(extended))(extended)

        val bindings = link.edge.kind.toVector.flatMap(relations.named)
        if bindings.nonEmpty then
          bindings.iterator.flatMap { rule =>
            candidates(from, row, Some(rule.from)).flatMap { a =>
              candidates(to, row, Some(rule.to)).flatMap { b =>
                pair(a, b).iterator.filter(_ => relations.matches(context, rule, a, b, property)).map { extended =>
                  val edgeId = syntheticIds.getOrElseUpdate((rule.name, a.id, b.id), -1L - syntheticIds.size)
                  extended -> Edge(edgeId, a.id, b.id, rule.name, Map.empty, derived = true)
                }
              }
            }.filter((extended, edge) => edgeAllowed(link.edge, edge, extended))
              .map((extended, edge) => bind(extended, link.edge.variable, edge) -> edge)
          }
        else
          val startAtFrom = selectivity(from, row, where) >= selectivity(to, row, where)
          val (anchor, opposite) = if startAtFrom then (from, to) else (to, from)
          val target = row.get(opposite.key).collect { case node: Node => node }
          candidates(anchor, row, where = where).flatMap { endpoint =>
            val edges = tx.adjacency(endpoint.id, startAtFrom, link.edge.kind, target.map(_.id))
            def neighbor(edge: Edge): Long = if startAtFrom then edge.to else edge.from
            val neighbors =
              if !tx.writable && !row.contains(opposite.key) then
                edges.grouped(128).flatMap { batch =>
                  batch.iterator.zip(tx.nodesById(batch.iterator.map(neighbor).toVector).iterator)
                }
              else edges.map { edge =>
                val otherId = neighbor(edge)
                val node = row.get(opposite.key) match
                  case Some(existing: Node) if existing.id != otherId => None
                  case Some(existing: Node) if !tx.writable => Some(existing)
                  case Some(null) => None
                  case _ => tx.node(otherId)
                edge -> node
              }
            neighbors.flatMap { (edge, adjacent) =>
              val allowed = adjacent.iterator.filter(other => vertexAllowed(opposite, other, row.updated(opposite.key, other)))
              allowed.flatMap { other =>
                val (a, b) = if startAtFrom then (endpoint, other) else (other, endpoint)
                pair(a, b).iterator.filter(edgeAllowed(link.edge, edge, _))
                  .map(extended => bind(extended, link.edge.variable, edge) -> edge)
              }
            }
          }
      }

    private def edgeAllowed(pattern: EdgePattern, edge: Edge, row: Row): Boolean =
      pattern.variable.flatMap(row.get).forall {
        case existing: Edge => existing.id == edge.id
        case _ => false
      } && pattern.properties.forall { (key, expr) =>
        edge.properties.get(key).exists(value => comparison(value, "=", evaluate(expr, row)) == true)
      }
