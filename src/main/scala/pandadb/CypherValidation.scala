package pandadb

import pandadb.Cypher.*

private[pandadb] final case class CypherFailure(kind: String, phase: String, detail: String, message: String)
    extends IllegalArgumentException(message)

/** Checks scopes before execution, including queries whose input will be empty. */
private[pandadb] object CypherValidation:
  val aggregates: Set[String] = Set("count", "collect", "sum", "avg", "min", "max", "stdev", "stdevp",
    "percentilecont", "percentiledisc")

  private def fail(detail: String, message: String): Nothing =
    throw CypherFailure("SyntaxError", "compile time", detail, message)

  def validate(statement: Statement): Unit =
    val fields = (statement +: statement.unions).map(validateBranch(_))
    if fields.distinct.size > 1 then fail("DifferentColumnsInUnion", "UNION branches must return the same column names")

  private def validateBranch(statement: Statement, initial: Set[String] = Set.empty): Set[String] =
    var scope = initial
    var types = Map.empty[String, String]
    def expression(expr: Expr, visible: Set[String], predicate: Boolean = false): Unit =
      validateExpression(expr, visible, predicate = predicate)(using types)
    def assign(name: String, kind: String): Unit =
      if types.get(name).exists(_ != kind) then fail("VariableTypeConflict", s"$name cannot be used as a $kind")
      types += name -> kind
    def names(paths: Vector[Path]): Set[String] = paths.flatMap { p =>
      p.first.variable.toVector ++ p.tail.flatMap((_, edge, node) => edge.variable.toVector ++ node.variable)
    }.toSet
    def pattern(paths: Vector[Path], writing: Boolean = false, creating: Boolean = false): Unit =
      val edgeNames = paths.flatMap(_.tail.flatMap(_._2.variable))
      if !writing && edgeNames.distinct.size != edgeNames.size then
        fail("RelationshipUniquenessViolation", "a relationship cannot be repeated in a MATCH clause")
      if writing then
        var bound = scope
        def bindNode(n: NodePattern, standalone: Boolean): Unit = n.variable.foreach { name =>
          if bound(name) && (standalone || n.labels.nonEmpty || n.hasMap) then
            fail("VariableAlreadyBound", s"cannot redeclare bound node $name")
          bound += name
        }
        paths.foreach { path =>
          bindNode(path.first, path.tail.isEmpty)
          path.tail.foreach { (direction, edge, node) =>
            if creating && direction == Direction.Either then
              fail("RequiresDirectedRelationship", "CREATE requires a directed relationship")
            edge.variable.foreach { name =>
              if bound(name) then fail("VariableAlreadyBound", s"cannot redeclare bound relationship $name")
              bound += name
            }
            bindNode(node, false)
          }
        }
      paths.foreach { path =>
        scope ++= names(Vector(path))
        path.variable.foreach { name =>
          if scope(name) then fail("VariableAlreadyBound", s"path variable already bound: $name")
          scope += name
          assign(name, "path")
        }
        path.first.variable.foreach(assign(_, "node"))
        path.tail.foreach { (_, e, n) =>
          if writing && e.bounds.nonEmpty then fail("CreatingVarLength", "cannot create a variable-length relationship")
          if writing && (e.kind.isEmpty || e.alternatives.nonEmpty) then
            fail("NoSingleRelationshipType", "a relationship must have exactly one type when created")
          e.variable.foreach(assign(_, if e.bounds.isDefined then "list" else "relationship"))
          n.variable.foreach(assign(_, "node"))
        }
      }
      paths.foreach { p =>
        p.first.properties.values.foreach(expression(_, scope))
        p.tail.foreach { (_, edge, node) =>
          edge.properties.values.foreach(expression(_, scope))
          node.properties.values.foreach(expression(_, scope))
        }
      }
    def updates(items: Vector[(String, Update)]): Unit = items.foreach { (variable, update) =>
      expression(Expr.Variable(variable), scope)
      update match
        case Update.Property(_, value) => expression(value, scope)
        case Update.Properties(value, _) => expression(value, scope)
        case Update.Labels(_, _) => ()
    }
    def projection(value: Projection, withClause: Boolean): Unit =
      val grouping = value.items.map(_.expression).toSet
      val aliases = value.items.flatMap(_.alias).toSet
      def grouped(expr: Expr, ordering: Boolean): Unit = expr match
        case Expr.Function(name, _) if aggregates(name) => ()
        case Expr.Property(v: Expr.Variable, _) if grouping(expr) || grouping(v) || grouping(Expr.Star) => ()
        case Expr.Variable(name) if grouping(expr) || grouping(Expr.Star) || (ordering && aliases(name)) => ()
        case Expr.Variable(name) if scope(name) =>
          if ordering then
            fail("UndefinedVariable", s"unbound variable: $name")
          fail("AmbiguousAggregationExpression", s"$name must be projected as a grouping key")
        case complex if ordering && grouping(complex) && complex.children.nonEmpty && !hasAggregate(complex) =>
          fail("AmbiguousAggregationExpression", "reference a complex grouping expression by its alias")
        case Expr.Comprehension(_, list, _, _) => grouped(list, ordering)
        case _ => expr.children.foreach(grouped(_, ordering))
      val aggregatesProjected = value.items.exists(i => hasAggregate(i.expression))
      if aggregatesProjected then
        value.items.filter(i => hasAggregate(i.expression)).foreach(i => grouped(i.expression, false))
        value.order.filter(x => hasAggregate(x._1)).foreach(x => grouped(x._1, true))
      value.items.foreach { item =>
        if withClause && item.alias.isEmpty && item.expression != Expr.Star && !item.expression.isInstanceOf[Expr.Variable] then
          fail("NoExpressionAlias", "expressions in WITH require an alias")
        if !withClause && item.expression == Expr.Star && scope.isEmpty then fail("NoVariablesInScope", "no variables are in scope for *")
        item.expression match
          case Expr.Star => ()
          case other => expression(other, scope)
      }
      val columns = value.items.flatMap { item =>
        if item.expression == Expr.Star then scope.toVector else Vector(item.name)
      }
      if columns.distinct.size != columns.size then fail("ColumnNameConflict", "duplicate result column")
      val orderScope = if value.distinct || value.items.exists(item => hasAggregate(item.expression)) then columns.toSet
        else scope ++ columns
      def projected(expr: Expr): Expr = value.items.find(_.expression == expr) match
        case Some(item) => Expr.Variable(item.name)
        case None => expr.mapChildren(projected)
      val projectedTypes = value.items.flatMap { item =>
        if item.expression == Expr.Star then types.toVector
        else infer(item.expression, types).map(item.name -> _).toVector
      }.toMap
      val orderTypes = (types -- columns) ++ projectedTypes
      value.order.foreach { (expr, _) =>
        if hasAggregate(expr) && !aggregatesProjected then
          fail("InvalidAggregation", "ORDER BY cannot introduce aggregation")
        validateExpression(projected(expr), orderScope)(using orderTypes)
      }
      (value.skip.toVector ++ value.limit).foreach { expr =>
        try expression(expr, Set.empty)
        catch case e: CypherFailure if e.detail == "UndefinedVariable" => fail("NonConstantExpression", "SKIP and LIMIT cannot depend on row variables")
        expr match
          case Expr.Literal(n: Long, _) if n < 0 => fail("NegativeIntegerArgument", "SKIP and LIMIT require nonnegative integers")
          case Expr.Literal(_: Long, _) | Expr.Parameter(_) => ()
          case Expr.Literal(_, _) => fail("InvalidArgumentType", "SKIP and LIMIT require integers")
          case _ => ()
      }
      types = projectedTypes
      scope = columns.toSet
    statement.clauses.foreach {
      case Clause.Call(_, arguments, outputs) =>
        if statement.clauses.size > 1 && arguments.isEmpty then fail("InvalidArgumentPassingMode", "use explicit procedure arguments")
        if statement.clauses.size > 1 && outputs.exists(_.isEmpty) then fail("UnexpectedSyntax", "YIELD * requires a standalone call")
        arguments.toVector.flatten.foreach { arg =>
          if hasAggregate(arg) then fail("InvalidAggregation", "procedure arguments cannot contain aggregations")
          expression(arg, scope)
        }
        outputs.toVector.flatten.foreach { (_, alias) =>
          if scope(alias) then fail("VariableAlreadyBound", s"already bound: $alias")
          scope += alias
        }
      case Clause.Match(paths, where, _) =>
        pattern(paths)
        where.foreach { condition =>
          if hasAggregate(condition) then fail("InvalidAggregation", "WHERE cannot introduce aggregation")
          condition match
            case Expr.Variable(name) if types.contains(name) && types(name) != "scalar" =>
              fail("InvalidArgumentType", "expected a Boolean predicate")
            case _ => ()
          expression(condition, scope, predicate = true)
        }
      case Clause.Create(paths) => pattern(paths, true, creating = true)
      case Clause.Merge(path, onCreate, onMatch) => pattern(Vector(path), true); updates(onCreate); updates(onMatch)
      case Clause.SetProperties(items) => updates(items)
      case Clause.Delete(items, _) => items.foreach { item =>
        expression(item, scope)
        item match
          case Expr.HasLabels(_, _) => fail("InvalidDelete", "use REMOVE to delete labels")
          case _ if infer(item, types).exists(Set("scalar", "map", "list", "temporal")) =>
            fail("InvalidArgumentType", "DELETE requires a node, relationship or path")
          case _ => ()
      }
      case Clause.Unwind(value, name) => expression(value, scope); scope += name; types -= name
      case Clause.With(value, where) =>
        val previous = if value.distinct || value.items.exists(item => hasAggregate(item.expression)) then Set.empty[String] else scope
        projection(value, true)
        def projectedFilter(expr: Expr): Expr = value.items.find(_.expression == expr) match
          case Some(item) => Expr.Variable(item.name)
          case None => expr.mapChildren(projectedFilter)
        where.foreach(e => expression(projectedFilter(e), scope ++ previous, predicate = true))
      case Clause.Return(value) => projection(value, false)
    }

    if statement.clauses.last.isInstanceOf[Clause.Return] then scope else Set.empty

  private def hasAggregate(expr: Expr): Boolean = expr match
    case Expr.Function(name, _) if aggregates(name) => true
    case _ => expr.children.exists(hasAggregate)

  private val graphArguments = Map(
    "labels" -> Set("node"), "type" -> Set("relationship"),
    "startnode" -> Set("relationship"), "endnode" -> Set("relationship"),
    "properties" -> Set("node", "relationship", "map"), "keys" -> Set("node", "relationship", "map"),
    "nodes" -> Set("path"), "relationships" -> Set("path"), "length" -> Set("path")
  )

  private val functions = graphArguments.keySet ++ CypherFunctions.names ++ LocalTemporal.constructors ++
    Set("id", "elementid", "coalesce", "size", "reverse", "head", "last", "tail", "range", "rand", "exists", "duration", "point")

  private def infer(expr: Expr, types: Map[String, String]): Option[String] = expr match
    case Expr.Variable(name) => types.get(name)
    case Expr.Literal(null, _) => None
    case Expr.Values(_) | Expr.Comprehension(_, _, _, _) | Expr.Function("collect", _) => Some("list")
    case Expr.Record(_) => Some("map")
    case Expr.Function(name, _) if LocalTemporal.constructors(name) || name == "duration" => Some("temporal")
    case Expr.Binary(left, "+" | "-" | "*" | "/", right) =>
      val kinds = Vector(infer(left, types), infer(right, types))
      if kinds.contains(Some("temporal")) then Some("temporal")
      else if kinds.forall(_.contains("scalar")) then Some("scalar")
      else None
    case Expr.Literal(_, _) | Expr.Binary(_, _, _) | Expr.Unary(_, _) => Some("scalar")
    case _ => None

  private def validateExpression(expr: Expr, scope: Set[String], inAggregate: Boolean = false, predicate: Boolean = false)(using types: Map[String, String]): Unit = expr match
    case Expr.Property(base, _) =>
      validateExpression(base, scope, inAggregate)
      if infer(base, types).contains("path") then fail("InvalidArgumentType", "paths have no properties")
      if infer(base, types).exists(Set("scalar", "list")) then
        throw CypherFailure("TypeError", "compile time", "InvalidArgumentType", "value does not support property access")
    case Expr.Function("size", Vector(arg)) if infer(arg, types).contains("path") =>
      fail("InvalidArgumentType", "use length() for paths")
    case Expr.Function(name, args) if graphArguments.contains(name) =>
      if args.size != 1 then fail("InvalidNumberOfArguments", s"$name() requires one argument")
      val arg = args.head
      validateExpression(arg, scope, inAggregate)
      infer(arg, types).foreach { kind =>
        if !graphArguments(name)(kind) then fail("InvalidArgumentType", s"$name() does not accept a $kind")
      }
    case Expr.Subquery(statement) =>
      if statement.writes || statement.clauses.exists(_.isInstanceOf[Clause.Call]) then
        fail("InvalidClauseComposition", "EXISTS subqueries must be read-only")
      validateBranch(statement, scope)
      ()
    case Expr.PatternPredicate(path) =>
      if !predicate then fail("UnexpectedSyntax", "a pattern predicate requires a Boolean context")
      val variables = path.first.variable.toVector ++ path.tail.flatMap((_, e, n) => e.variable.toVector ++ n.variable)
      variables.foreach(v => validateExpression(Expr.Variable(v), scope, inAggregate))
      validateExpression(Expr.Exists(Vector(path), None), scope, inAggregate)
    case Expr.Function("exists", Vector(value: Expr.PatternPredicate)) =>
      validateExpression(value, scope, inAggregate, true)
    case Expr.Variable(name) if !scope(name) => fail("UndefinedVariable", s"unbound variable: $name")
    case Expr.Binary(left, "IN", right) =>
      validateExpression(left, scope, inAggregate)
      validateExpression(right, scope, inAggregate)
      right match
        case Expr.Literal(value, _) if value != null => fail("InvalidArgumentType", "IN expects a list")
        case Expr.Record(_) => fail("InvalidArgumentType", "IN expects a list")
        case _ => ()
    case Expr.Binary(left, "AND" | "OR" | "XOR", right) =>
      Vector(left, right).foreach { operand =>
        validateExpression(operand, scope, inAggregate, true)
        checkBoolean(operand)
      }
    case Expr.Unary("NOT", operand) =>
      validateExpression(operand, scope, inAggregate, true)
      checkBoolean(operand)
    case Expr.Quantifier(_, variable, list, predicate) =>
      checkBoolean(predicate)
      validateExpression(list, scope, inAggregate)
      validateExpression(predicate, scope + variable, inAggregate, true)(using types - variable)
      list match
        case Expr.Literal(value, _) if value != null => fail("InvalidArgumentType", "quantifier expects a list")
        case Expr.Values(items) if items.nonEmpty && items.forall {
          case Expr.Literal(_: String | _: Boolean, _) => true
          case _ => false
        } => checkNumericBinding(predicate, variable)
        case _ => ()
    case Expr.Comprehension(variable, list, predicate, mapping) =>
      if (predicate ++ mapping).exists(hasAggregate) then fail("InvalidAggregation", "cannot aggregate in a list comprehension")
      validateExpression(list, scope, inAggregate)
      (predicate.toVector ++ mapping).foreach(validateExpression(_, scope + variable, inAggregate)(using types - variable))
    case Expr.PatternList(path, condition, mapping) =>
      validateExpression(Expr.Exists(Vector(path), condition), scope, inAggregate)
      val local = scope ++ path.variable ++ path.first.variable ++ path.tail.flatMap((_, e, n) => e.variable.toVector ++ n.variable)
      validateExpression(mapping, local, inAggregate)
    case Expr.Exists(paths, where) =>
      val local = scope ++ paths.flatMap(p => p.variable.toVector ++ p.first.variable.toVector ++ p.tail.flatMap((_, e, n) => e.variable.toVector ++ n.variable))
      paths.foreach { p =>
        p.first.properties.values.foreach(validateExpression(_, local, inAggregate))
        p.tail.foreach { (_, e, n) => (e.properties.values ++ n.properties.values).foreach(validateExpression(_, local, inAggregate)) }
      }
      where.foreach(validateExpression(_, local, inAggregate, true))
    case Expr.Function(name, args) if aggregates(name) =>
      if inAggregate then fail("NestedAggregation", "aggregate functions cannot be nested")
      val expected = if name.startsWith("percentile") then 2 else 1
      if args.size != expected then fail("InvalidNumberOfArguments", s"$name() requires $expected arguments")
      args.foreach(validateExpression(_, scope, true))
    case Expr.Function("rand", _) if inAggregate => fail("NonConstantExpression", "rand() inside an aggregate")
    case Expr.Function(name, _) if !functions(name) => fail("UnknownFunction", s"unsupported expression: ${expr.display}")
    case _ => expr.children.foreach(validateExpression(_, scope, inAggregate))

  private def checkBoolean(expr: Expr): Unit = expr match
    case Expr.Literal(null | true | false, _) => ()
    case Expr.Literal(_, _) | Expr.Record(_) | Expr.Values(_) | Expr.Comprehension(_, _, _, _) =>
      fail("InvalidArgumentType", "expected a Boolean predicate")
    case _ => ()

  private def checkNumericBinding(expr: Expr, name: String): Unit = expr match
    case Expr.Binary(left, "%" | "/" | "*" | "^", right)
        if left == Expr.Variable(name) || right == Expr.Variable(name) =>
      fail("InvalidArgumentType", s"$name has a non-numeric element type")
    case Expr.Quantifier(_, bound, list, _) if bound == name => checkNumericBinding(list, name)
    case Expr.Comprehension(bound, list, _, _) if bound == name => checkNumericBinding(list, name)
    case Expr.PatternList(_, _, _) | Expr.Exists(_, _) => ()
    case _ => expr.children.foreach(checkNumericBinding(_, name))
