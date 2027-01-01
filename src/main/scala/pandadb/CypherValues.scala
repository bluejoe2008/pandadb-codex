package pandadb

/** Value operations shared by expression evaluation, with Cypher null semantics. */
private[pandadb] object CypherValues:
  def boolean(value: Any): Option[Boolean] = value match
    case b: Boolean => Some(b)
    case null => None
    case _ => throw IllegalArgumentException("expected a Boolean predicate")

  def list(value: Any): Vector[Any] = value match
    case values: Vector[?] => values
    case _ => throw IllegalArgumentException("expected a list")

  def equal(left: Any, right: Any): Option[Boolean] = (left, right) match
    case (null, _) | (_, null) => None
    case (a: Node, b: Node) => Some(a.id == b.id)
    case (a: Edge, b: Edge) => Some(a.id == b.id)
    case (a: Array[Byte], b: Array[Byte]) => Some(java.util.Arrays.equals(a, b))
    case (a: Long, b: Long) => Some(a == b)
    case (a: Number, b: Number) => Some(a.doubleValue() == b.doubleValue())
    case (a: Vector[?], b: Vector[?]) =>
      if a.size != b.size then Some(false)
      else allEqual(a.zip(b).iterator.map(equal))
    case (a: Map[?, ?], b: Map[?, ?]) =>
      if a.keySet != b.keySet then Some(false)
      else
        val other = b.asInstanceOf[Map[Any, Any]]
        allEqual(a.iterator.map((key, value) => equal(value, other(key))))
    case _ => Some(left == right)

  private def allEqual(values: Iterator[Option[Boolean]]): Option[Boolean] =
    var unknown = false
    while values.hasNext do
      values.next() match
        case Some(false) => return Some(false)
        case None => unknown = true
        case _ => ()
    if unknown then None else Some(true)

  def contains(values: Any, value: Any): Any =
    if values == null then null
    else
      val comparisons = list(values).iterator.map(equal(value, _))
      var unknown = false
      while comparisons.hasNext do
        comparisons.next() match
          case Some(true) => return true
          case None => unknown = true
          case _ => ()
      if unknown then null else false

  def quantify(kind: String, values: Any)(predicate: Any => Any): Any =
    if values == null then return null
    val iterator = list(values).iterator
    var matches = 0
    var unknown = false
    while iterator.hasNext do
      boolean(predicate(iterator.next())) match
        case Some(true) =>
          matches += 1
          if kind == "any" then return true
          if kind == "none" || (kind == "single" && matches > 1) then return false
        case Some(false) => if kind == "all" then return false
        case None => unknown = true
    if unknown then null
    else kind match
      case "all" | "none" => true
      case "any" => false
      case "single" => matches == 1
      case _ => throw IllegalArgumentException(s"unknown quantifier: $kind")

  def arithmetic(left: Any, operator: String, right: Any): Any =
    if left == null || right == null then return null
    (left, operator, right) match
      case (a: Vector[?], "+", b: Vector[?]) => a ++ b
      case (a: Vector[?], "+", b) => a :+ b
      case (a, "+", b: Vector[?]) => a +: b
      case (v: LocalTemporal.Value, "+", d: CypherDuration) => d.shift(v)
      case (v: LocalTemporal.Value, "-", d: CypherDuration) => d.scale(-1).shift(v)
      case (d: CypherDuration, "+", v: LocalTemporal.Value) => d.shift(v)
      case (a: CypherDuration, "+", b: CypherDuration) => a.add(b)
      case (a: CypherDuration, "-", b: CypherDuration) => a.add(b.scale(-1))
      case (a: CypherDuration, "*", b: Number) => a.scale(BigDecimal(b.toString))
      case (a: Number, "*", b: CypherDuration) => b.scale(BigDecimal(a.toString))
      case (a: CypherDuration, "/", b: Number) => a.scale(BigDecimal(1) / BigDecimal(b.toString))
      case (a: String, "+", b: String) => a + b
      case (a: String, "+", b: Number) => a + b.toString
      case (a: Number, "+", b: String) => a.toString + b
      case (a: Long, "+", b: Long) => Math.addExact(a, b)
      case (a: Long, "-", b: Long) => Math.subtractExact(a, b)
      case (a: Long, "*", b: Long) => Math.multiplyExact(a, b)
      case (a: Long, "/", b: Long) =>
        if a == Long.MinValue && b == -1L then throw ArithmeticException("integer overflow")
        a / b
      case (a: Long, "%", b: Long) => a % b
      case (a: Number, op, b: Number) =>
        val x = a.doubleValue()
        val y = b.doubleValue()
        op match
          case "+" => x + y
          case "-" => x - y
          case "*" => x * y
          case "/" => x / y
          case "%" => x % y
          case "^" => math.pow(x, y)
          case _ => throw IllegalArgumentException(s"unsupported arithmetic operator: $op")
      case _ => throw IllegalArgumentException(s"incompatible operands for $operator")

  def negate(value: Any): Any = value match
    case null => null
    case n: Long => Math.negateExact(n)
    case n: Double => -n
    case _ => throw IllegalArgumentException("expected a number")

  def index(value: Any, key: Any): Any = (value, key) match
    case (null, _) | (_, null) => null
    case (values: Vector[?], n: Long) =>
      val offset = if n < 0 then values.size.toLong + n else n
      if offset < 0 || offset >= values.size then null else values(offset.toInt)
    case (properties: Map[?, ?], name: String) =>
      properties.asInstanceOf[Map[String, Any]].getOrElse(name, null)
    case (_: Vector[?], _) => throw CypherFailure("TypeError", "runtime", "ListElementAccessByNonInteger", "list index must be an integer")
    case (_: Map[?, ?], _) => throw CypherFailure("TypeError", "runtime", "MapElementAccessByNonString", "map key must be a string")
    case _ => throw CypherFailure("TypeError", "runtime", "InvalidArgumentType", "index access requires a list or map")

  def slice(value: Any, start: Option[Any], end: Option[Any]): Any =
    if value == null || start.contains(null) || end.contains(null) then null
    else
      val values = list(value)
      def bound(value: Any): Int = value match
        case n: Long => math.max(0L, math.min(values.size.toLong, if n < 0 then values.size.toLong + n else n)).toInt
        case _ => throw IllegalArgumentException("list slice bounds must be integers")
      values.slice(start.fold(0)(bound), end.fold(values.size)(bound))
