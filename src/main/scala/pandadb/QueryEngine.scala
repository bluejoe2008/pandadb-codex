package pandadb

import pandadb.Cypher.*
import scala.collection.mutable
import scala.math.Ordering

private[pandadb] final case class QueryResult(
    fields: Vector[String],
    rows: Vector[Vector[Any]],
    stats: Map[String, Int],
    plan: Option[Map[String, Any]] = None
)

private[pandadb] final class QueryEngine(relations: DerivedRelations, sources: BlobSources = BlobSources()):
  private val blobLoader = new BlobLoader(sources)
  def parse(query: String): Statement = Cypher.parseStatement(query)

  def execute(tx: Storage#Tx, statement: Statement, params: Map[String, Any]): QueryResult =
    new Execution(tx, params).execute(statement)

  private type Row = Map[String, Any]

  private final case class Vertex(
      key: String, labels: Vector[String], properties: Map[String, Expr]
  )
  private final case class Link(left: Vertex, direction: Direction, edge: EdgePattern, right: Vertex)

  private final class Execution(tx: Storage#Tx, params: Map[String, Any]):
    private val stats = mutable.Map.empty[String, Int].withDefaultValue(0)
    private val syntheticIds = mutable.Map.empty[(String, Long, Long), Long]
    private var anonymous = 0

    private def stat(name: String, amount: Int = 1): Unit = stats.update(name, stats(name) + amount)

    def execute(statement: Statement): QueryResult =
      require(!statement.writes || tx.writable, "write in a read-only transaction")
      if statement.explain then explain(statement)
      else
        var rows = Vector(Map.empty[String, Any])
        var fields = Vector.empty[String]
        var result = Vector.empty[Vector[Any]]
        statement.clauses.foreach {
          case Clause.Match(paths, where, optional) =>
            val plan = compile(paths)
            val names = variables(paths)
            rows = rows.iterator.flatMap { row =>
              val matches = runMatch(row, plan, where)
              if optional && !matches.hasNext then Iterator.single(names.foldLeft(row) { (r, name) =>
                if r.contains(name) then r else r.updated(name, null)
              })
              else matches
            }.toVector
          case Clause.Create(paths) =>
            rows = rows.map(row => paths.foldLeft(row)(createPath))
          case Clause.SetProperties(items) =>
            rows = rows.map { row =>
              items.foldLeft(row) { case (current, (variable, property, expr)) =>
                current(variable) match
                  case value: GraphElement =>
                    val updated = tx.set(value, property, evaluate(expr, current))
                    stat("properties-set")
                    current.map {
                      case (key, old: Node) if updated.isInstanceOf[Node] && old.id == updated.id => key -> updated
                      case (key, old: Edge) if updated.isInstanceOf[Edge] && old.id == updated.id => key -> updated
                      case pair => pair
                    }
                  case null => current
                  case _ => throw IllegalArgumentException("SET requires a node or relationship")
              }
            }
          case Clause.Delete(items, detach) =>
            val elements = rows.flatMap(row => items.map(evaluate(_, row))).filter(_ != null)
            val graph = elements.map {
              case element: GraphElement => element
              case _ => throw IllegalArgumentException("DELETE requires a node or relationship")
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
          case Clause.Unwind(value, variable) =>
            rows = rows.flatMap { row =>
              evaluate(value, row) match
                case values: Vector[?] => values.map(item => row.updated(variable, item))
                case null => Vector.empty
                case scalar => Vector(row.updated(variable, scalar))
            }
          case Clause.With(projection, where) =>
            rows = project(rows, projection)._2.filter(row => where.forall(predicate(_, row)))
          case Clause.Return(projection) =>
            val (columns, projected) = project(rows, projection)
            fields = columns
            result = projected.map(row => columns.map(name => external(row(name))))
        }
        QueryResult(fields, result, stats.toMap)

    private def explain(statement: Statement): QueryResult =
      def operator(name: String, args: Map[String, Any], children: Vector[Map[String, Any]]): Map[String, Any] =
        Map("operatorType" -> name, "args" -> args, "identifiers" -> Vector.empty[String], "children" -> children)
      val operators = statement.clauses.flatMap {
        case Clause.Match(paths, _, _) =>
          val plan = compile(paths)
          val graph = Option.when(plan.stored.nonEmpty || plan.isolated.nonEmpty)(operator("GraphMatch", Map.empty, Vector.empty))
          graph.toVector ++ plan.derived.map { link =>
            operator("DerivedRelationship", Map("relationship" -> link.edge.kind.get), Vector.empty)
          }
        case Clause.Return(projection) =>
          val rules = projection.items.flatMap(item => nestedRules(item.expression)).distinct
          rules.map(kind => operator("DerivedRelationship", Map("relationship" -> kind), Vector.empty)) :+
            operator("Projection", Map.empty, Vector.empty)
        case clause => Vector(operator(clause.productPrefix, Map.empty, Vector.empty))
      }
      val fields = statement.clauses.collectFirst {
        case Clause.Return(projection) => projection.items.filterNot(_.expression == Expr.Star).map(_.name)
      }.getOrElse(Vector.empty)
      QueryResult(fields, Vector.empty, Map.empty, Some(operator("PandaDB", Map.empty, operators)))

    private def nestedRules(expr: Expr): Vector[String] = expr match
      case Expr.Exists(paths, where) =>
        paths.flatMap(_.tail.flatMap(_._2.kind)).filter(kind => relations.rule(kind).nonEmpty) ++
          where.toVector.flatMap(nestedRules)
      case Expr.Unary(_, expr) => nestedRules(expr)
      case Expr.Binary(left, _, right) => nestedRules(left) ++ nestedRules(right)
      case _ => Vector.empty

    private def variable(row: Row, name: String): Any =
      row.getOrElse(name, throw IllegalArgumentException(s"unbound variable: $name"))

    private def nodeProps(node: Node): Map[String, Any] = tx.node(node.id).map(_.properties).getOrElse(node.properties)
    private def edgeProps(edge: Edge): Map[String, Any] =
      if edge.derived then edge.properties else tx.edge(edge.id).map(_.properties).getOrElse(edge.properties)

    private def evaluate(expr: Expr, row: Row): Any = expr match
      case Expr.Literal(value, _) => value
      case Expr.Variable(name) => variable(row, name)
      case Expr.Parameter(name) => params.getOrElse(name, throw IllegalArgumentException(s"missing parameter: $name"))
      case Expr.Record(items) => items.map((key, value) => key -> evaluate(value, row))
      case Expr.Values(items) => items.map(evaluate(_, row))
      case Expr.Property(base, name) => evaluate(base, row) match
        case node: Node => nodeProps(node).getOrElse(name, null)
        case edge: Edge => edgeProps(edge).getOrElse(name, null)
        case blob: ResolvedBlob => blob.metadata.getOrElse(name, null)
        case map: Map[?, ?] => map.asInstanceOf[Map[String, Any]].getOrElse(name, null)
        case null => null
        case _ => throw IllegalArgumentException("property access requires a graph element or map")
      case Expr.Exists(paths, where) => runMatch(row, compile(paths), where).hasNext
      case Expr.Unary("NOT", inner) => nullableBoolean(evaluate(inner, row)).map(!_).orNull
      case Expr.Unary("IS NULL", inner) => evaluate(inner, row) == null
      case Expr.Unary("IS NOT NULL", inner) => evaluate(inner, row) != null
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
      case Expr.Binary(left, op, right) => comparison(evaluate(left, row), op, evaluate(right, row))
      case Expr.Function("blob", Vector(value)) => evaluate(value, row) match
        case location: String => blobLoader.load(location, tx.blobSizeLimit)
        case null => null
        case _ => throw IllegalArgumentException("blob() expects a path or URL string")
      case Expr.Function("blob", Vector(mime, bytes)) =>
        (evaluate(mime, row), evaluate(bytes, row)) match
          case (null, _) | (_, null) => null
          case (mimeType: String, content: Array[Byte]) =>
            require(BlobValue.isMimeType(mimeType), "invalid BLOB MIME type")
            require(content.length <= tx.blobSizeLimit, "BLOB exceeds configured size limit")
            BlobContent(content, mimeType)
          case _ => throw IllegalArgumentException("blob() expects a MIME type string and a byte array")
      case Expr.Function("blob", _) =>
        throw IllegalArgumentException("blob() expects a path, URL or a MIME type and bytes")
      case Expr.Function("id", Vector(value)) => evaluate(value, row) match
        case element: GraphElement => element.id
        case null => null
        case _ => throw IllegalArgumentException("id() requires a graph element")
      case Expr.Function("elementid", Vector(value)) => evaluate(value, row) match
        case element: GraphElement => element.id.toString
        case null => null
        case _ => throw IllegalArgumentException("elementId() requires a graph element")
      case Expr.Function("labels", Vector(value)) => evaluate(value, row) match
        case node: Node => node.labels
        case null => null
        case _ => throw IllegalArgumentException("labels() requires a node")
      case Expr.Function("type", Vector(value)) => evaluate(value, row) match
        case edge: Edge => edge.kind
        case null => null
        case _ => throw IllegalArgumentException("type() requires a relationship")
      case Expr.Function("coalesce", args) => args.iterator.map(evaluate(_, row)).find(_ != null).orNull
      case other => throw IllegalArgumentException(s"unsupported expression: ${other.display}")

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
      case (l: Number, r: Number) => java.lang.Double.compare(l.doubleValue(), r.doubleValue())
      case (l: String, r: String) => l.compareTo(r)
      case (l: Boolean, r: Boolean) => l.compareTo(r)
      case _ => throw IllegalArgumentException("incompatible comparison values")

    private def equivalent(left: Any, right: Any): Boolean = (left, right) match
      case (l: Node, r: Node) => l.id == r.id
      case (l: Edge, r: Edge) => l.id == r.id
      case (l: Array[Byte], r: Array[Byte]) => java.util.Arrays.equals(l, r)
      case (l: Number, r: Number) => order(l, r) == 0
      case _ => left == right

    private def comparison(left: Any, op: String, right: Any): Any =
      if left == null || right == null then null
      else op match
        case "=" => equivalent(left, right)
        case "<>" | "!=" => !equivalent(left, right)
        case ">" => order(left, right) > 0
        case "<" => order(left, right) < 0
        case ">=" => order(left, right) >= 0
        case "<=" => order(left, right) <= 0
        case "IN" => right match
          case values: Vector[?] =>
            if values.exists(value => value != null && equivalent(left, value)) then true
            else if values.contains(null) then null else false
          case _ => throw IllegalArgumentException("IN expects a list")
        case _ => throw IllegalArgumentException(s"unsupported comparison: $op")

    private def project(rows: Vector[Row], projection: Projection): (Vector[String], Vector[Row]) =
      val items = projection.items.flatMap {
        case Item(Expr.Star, None) =>
          require(projection.items.size == 1, "mixed * projections are unsupported")
          rows.headOption.toVector.flatMap(_.keys.toVector.sorted.map(name => Item(Expr.Variable(name), None)))
        case Item(Expr.Star, _) => throw IllegalArgumentException("* cannot have an alias")
        case item => Vector(item)
      }
      val names = items.map(_.name)
      require(names.distinct.size == names.size, "duplicate result column")
      def aggregate(item: Item): Boolean = item.expression match
        case Expr.Function("count", Vector(_)) => true
        case _ => false

      val projected = if items.exists(aggregate) then
        val keys = items.filterNot(aggregate)
        val groups = if rows.isEmpty && keys.isEmpty then Vector((Vector.empty[Any], Vector.empty[Row]))
        else rows.groupBy(row => keys.map(item => evaluate(item.expression, row))).toVector
        groups.map { (values, group) =>
          val keyValues = keys.map(_.name).zip(values).toMap
          val counts = items.filter(aggregate).map { item =>
            val Expr.Function(_, Vector(arg)) = item.expression: @unchecked
            val n = if arg == Expr.Star then group.size else group.count(row => evaluate(arg, row) != null)
            item.name -> n.toLong
          }
          keyValues -> (keyValues ++ counts)
        }
      else rows.map { row => row -> items.map(item => item.name -> evaluate(item.expression, row)).toMap }

      val unique = if projection.distinct then projected.distinctBy { (_, values) =>
        names.map(values(_))
      } else projected

      val sorted = if projection.order.isEmpty then unique else unique.sortBy { (source, projected) =>
        projection.order.map((expr, _) => evaluate(expr, source ++ projected))
      }(new Ordering[Vector[Any]]:
        def compare(a: Vector[Any], b: Vector[Any]): Int =
          a.indices.iterator.map { i =>
            val c = order(a(i), b(i))
            if projection.order(i)._2 then -c else c
          }.find(_ != 0).getOrElse(0)
      )
      val capped = projection.limit match
        case None => sorted
        case Some(expr) => evaluate(expr, Map.empty) match
          case n: Long if n >= 0 => sorted.take(Math.min(n, Int.MaxValue).toInt)
          case _ => throw IllegalArgumentException("LIMIT expects a nonnegative integer")
      names -> capped.map(_._2)

    private def external(value: Any, includeContent: Boolean = true): Any = value match
      case node: Node =>
        val props = nodeProps(node).map((key, value) => key -> external(value, false))
        PackStream.Structure(0x4e, Vector(node.id, node.labels, props))
      case edge: Edge =>
        val props = edgeProps(edge).map((key, value) => key -> external(value, false))
        PackStream.Structure(0x52, Vector(edge.id, edge.from, edge.to, edge.kind, props))
      case blob: BlobRef =>
        if includeContent then blob.metadata.updated("content", tx.blob(blob)) else blob.metadata
      case blob: BlobContent =>
        if includeContent then blob.metadata.updated("content", blob.content) else blob.metadata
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
            val node = tx.createNode(pattern.labels, evaluateProperties(pattern.properties, row))
            stat("nodes-created")
            if node.labels.nonEmpty then stat("labels-added", node.labels.size)
            if node.properties.nonEmpty then stat("properties-set", node.properties.size)
            bind(row, pattern.variable, node) -> node

      val first = create(initial, path.first)
      path.tail.foldLeft(first) { case ((row, left), (direction, pattern, rightPattern)) =>
        require(direction != Direction.Either, "CREATE requires a relationship direction")
        val kind = pattern.kind.getOrElse(throw IllegalArgumentException("CREATE requires a relationship type"))
        require(relations.rule(kind).isEmpty, "derived relationships cannot be created")
        require(pattern.variable.forall(!row.contains(_)), "relationship variable already defined")
        val (extended, right) = create(row, rightPattern)
        val (from, to) = if direction == Direction.Out then (left, right) else (right, left)
        val edge = tx.createEdge(from, to, kind, evaluateProperties(pattern.properties, extended))
        stat("relationships-created")
        if edge.properties.nonEmpty then stat("properties-set", edge.properties.size)
        bind(extended, pattern.variable, edge) -> right
      }._1

    private def bind(row: Row, name: Option[String], value: Any): Row = name.fold(row)(row.updated(_, value))

    private def evaluateProperties(props: Map[String, Expr], row: Row): Map[String, Any] =
      props.map((name, expr) => name -> evaluate(expr, row))

    private def variables(paths: Vector[Path]): Vector[String] = paths.flatMap { path =>
      path.first.variable.toVector ++ path.tail.flatMap((_, edge, node) => edge.variable.toVector ++ node.variable.toVector)
    }.distinct

    private final case class MatchPlan(isolated: Vector[Vertex], stored: Vector[Link], derived: Vector[Link])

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
      val (derived, stored) = links.result().partition(_.edge.kind.exists(relations.rule(_).nonEmpty))
      MatchPlan(isolated.result(), stored, derived)

    private def runMatch(base: Row, plan: MatchPlan, where: Option[Expr]): Iterator[Row] =
      def conjuncts(expr: Expr): Vector[Expr] = expr match
        case Expr.Binary(left, "AND", right) => conjuncts(left) ++ conjuncts(right)
        case other => Vector(other)
      val filters = where.toVector.flatMap(conjuncts).flatMap(expr => dependencies(expr).map(_ -> expr))
      def safePredicate(row: Row): Boolean =
        filters.forall { (keys, expr) => !keys.subsetOf(row.keySet) || predicate(expr, row) }

      val initial = plan.isolated.sortBy(vertex => -selectivity(vertex, base)).foldLeft(Iterator.single(base)) {
        (rows, vertex) => rows.flatMap(row => candidates(vertex, row).map(n => row.updated(vertex.key, n))).filter(safePredicate)
      }
      val ordered = plan.stored.sortBy(link => -Math.max(selectivity(link.left, base), selectivity(link.right, base)))
      val matches = (ordered ++ plan.derived).foldLeft(initial.map(row => row -> Set.empty[Long])) { (rows, link) =>
        rows.flatMap { (row, used) =>
          expand(link, row, safePredicate).filterNot((_, edge) => used(edge.id))
            .map((extended, edge) => extended -> (used + edge.id))
        }
      }
      matches.map(_._1).filter(row => where.forall(predicate(_, row)))
        .map(_.filterNot(_._1.startsWith("\u0000")))

    private def dependencies(expr: Expr): Option[Set[String]] = expr match
      case Expr.Variable(name) => Some(Set(name))
      case Expr.Property(base, _) => dependencies(base)
      case Expr.Literal(_, _) | Expr.Parameter(_) => Some(Set.empty)
      case Expr.Unary(_, inner) => dependencies(inner)
      case Expr.Binary(left, _, right) =>
        for l <- dependencies(left); r <- dependencies(right) yield l ++ r
      case _ => None

    private def selectivity(vertex: Vertex, row: Row): Int =
      if row.contains(vertex.key) then 100
      else if vertex.properties.contains("id") && vertex.labels.nonEmpty then 50
      else vertex.labels.size + 2 * vertex.properties.size

    private def candidates(vertex: Vertex, row: Row, endpoint: Option[Endpoint] = None): Iterator[Node] =
      val label = vertex.labels.headOption.orElse(endpoint.map(_.label))
      val candidates = row.get(vertex.key) match
        case Some(node: Node) => tx.node(node.id).iterator
        case Some(_) => Iterator.empty
        case None => tx.nodes(label, vertex.properties.get("id").map(evaluate(_, row)))
      candidates.filter { node =>
        vertex.labels.forall(node.labels.contains) && endpoint.forall(e => node.labels.contains(e.label)) &&
          vertex.properties.forall { (key, expr) =>
            node.properties.get(key).exists(value => comparison(value, "=", evaluate(expr, row)) == true)
          }
      }

    private def expand(link: Link, row: Row, permit: Row => Boolean): Iterator[(Row, Edge)] =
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

        link.edge.kind.flatMap(relations.rule) match
          case Some(rule) =>
            candidates(from, row, Some(rule.from)).flatMap { a =>
              candidates(to, row, Some(rule.to)).flatMap { b =>
                pair(a, b).iterator.filter(_ => relations.matches(tx, rule, a, b)).map { extended =>
                  val edgeId = syntheticIds.getOrElseUpdate((rule.name, a.id, b.id), -1L - syntheticIds.size)
                  extended -> Edge(edgeId, a.id, b.id, rule.name, Map.empty, derived = true)
                }
              }
            }.filter((extended, edge) => edgeAllowed(link.edge, edge, extended))
              .map((extended, edge) => bind(extended, link.edge.variable, edge) -> edge)
          case None =>
            val startAtFrom = selectivity(from, row) >= selectivity(to, row)
            val (anchor, opposite) = if startAtFrom then (from, to) else (to, from)
            candidates(anchor, row).flatMap { endpoint =>
              tx.adjacency(endpoint.id, startAtFrom, link.edge.kind).flatMap { edge =>
                val otherId = if startAtFrom then edge.to else edge.from
                val adjacent = row.get(opposite.key) match
                  case Some(existing: Node) if existing.id != otherId => Iterator.empty
                  case Some(null) => Iterator.empty
                  case _ =>
                    tx.node(otherId).iterator.flatMap { other =>
                      candidates(opposite, row.updated(opposite.key, other))
                    }
                adjacent.flatMap { other =>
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
