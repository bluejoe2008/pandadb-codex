package pandadb

import pandadb.Cypher.*

private[pandadb] object BrowserQuery:
  private val maxRows = 25
  private val demoFunctions = Set("id", "elementid", "labels", "type", "coalesce", "count", "point") ++
    LocalTemporal.constructors
  private val constructorsDisabled = "Use stored values in the demo. Import and plugin constructors are disabled here."

  def forReadOnlyDemo(query: String): String =
    val statement = Cypher.parseStatement(query)
    require(!statement.writes, "The demo accepts read-only queries.")

    require(statement.unions.isEmpty, "UNION is unavailable in the demo.")
    var patternNodes = 0
    def check(value: Any): Unit = value match
      case _: Expr.Constructor =>
        throw IllegalArgumentException(constructorsDisabled)
      case Expr.Function(name, _) if !demoFunctions(name) =>
        throw IllegalArgumentException(constructorsDisabled)
      case _: Clause.Call => throw IllegalArgumentException("CALL is unavailable in the demo.")
      case _: Clause.Unwind =>
        throw IllegalArgumentException("UNWIND is unavailable in the demo.")
      case _: Bounds => throw IllegalArgumentException("Variable-length paths are unavailable in the demo.")
      case node: NodePattern =>
        patternNodes += 1
        require(patternNodes <= 4, "The demo allows up to four nodes in query patterns.")
        node.properties.valuesIterator.foreach(check)
      case values: Map[?, ?] => values.valuesIterator.foreach(check)
      case values: Iterable[?] => values.iterator.foreach(check)
      case part: Product => part.productIterator.foreach(check)
      case _ => ()
    check(statement)

    statement.clauses.last match
      case Clause.Return(projection) =>
        projection.limit match
          case None => s"$query\nLIMIT $maxRows"
          case Some(Expr.Literal(count: Long, _)) if count >= 0 && count <= maxRows => query
          case _ => throw IllegalArgumentException(s"Use a literal LIMIT from 0 to $maxRows in the demo.")
      case _ => query
