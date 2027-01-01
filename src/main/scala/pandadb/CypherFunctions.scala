package pandadb

import java.util.Locale
import scala.util.Try

private[pandadb] object CypherFunctions:
  val names: Set[String] = Set("abs", "sign", "ceil", "floor", "round", "sqrt", "exp", "log", "log10",
    "sin", "cos", "tan", "asin", "acos", "atan", "atan2", "cot", "degrees", "radians", "pi", "e",
    "tolower", "toupper", "trim", "ltrim", "rtrim", "substring", "left", "right", "replace", "split",
    "tointeger", "tofloat", "toboolean", "tostring")

  def apply(name: String, args: Vector[Any]): Any =
    val arity = name match
      case "pi" | "e" => Set(0)
      case "atan2" | "left" | "right" | "split" => Set(2)
      case "substring" => Set(2, 3)
      case "replace" => Set(3)
      case _ => Set(1)
    require(arity(args.size), s"invalid argument count for $name()")
    if args.contains(null) then return null
    def text(index: Int): String = args(index) match
      case value: String => value
      case _ => throw IllegalArgumentException(s"$name() requires a string")
    def number(index: Int = 0): Double = args(index) match
      case value: Number => value.doubleValue()
      case _ => throw IllegalArgumentException(s"$name() requires a number")
    def length(index: Int): Int = args(index) match
      case n: Long if n >= 0 => math.min(Int.MaxValue.toLong, n).toInt
      case _ => throw IllegalArgumentException(s"$name() requires a nonnegative integer")
    def substring(value: String, start: Int, count: Int): String =
      val points = value.codePointCount(0, value.length)
      val from = math.min(start, points)
      val to = math.min(from.toLong + count, points.toLong).toInt
      value.substring(value.offsetByCodePoints(0, from), value.offsetByCodePoints(0, to))
    name match
      case "abs" => args.head match
        case n: Long => if n < 0 then Math.negateExact(n) else n
        case _ => math.abs(number())
      case "sign" => math.signum(number()).toLong
      case "ceil" => math.ceil(number())
      case "floor" => math.floor(number())
      case "round" => math.floor(number() + 0.5)
      case "sqrt" => math.sqrt(number())
      case "exp" => math.exp(number())
      case "log" => math.log(number())
      case "log10" => math.log10(number())
      case "sin" => math.sin(number())
      case "cos" => math.cos(number())
      case "tan" => math.tan(number())
      case "asin" => math.asin(number())
      case "acos" => math.acos(number())
      case "atan" => math.atan(number())
      case "atan2" => math.atan2(number(), number(1))
      case "cot" => 1.0 / math.tan(number())
      case "degrees" => math.toDegrees(number())
      case "radians" => math.toRadians(number())
      case "pi" => math.Pi
      case "e" => math.E
      case "tolower" => text(0).toLowerCase(Locale.ROOT)
      case "toupper" => text(0).toUpperCase(Locale.ROOT)
      case "trim" => text(0).strip()
      case "ltrim" => text(0).stripLeading()
      case "rtrim" => text(0).stripTrailing()
      case "substring" => substring(text(0), length(1), if args.size == 3 then length(2) else Int.MaxValue)
      case "left" => substring(text(0), 0, length(1))
      case "right" =>
        val value = text(0)
        substring(value, math.max(0, value.codePointCount(0, value.length) - length(1)), length(1))
      case "replace" => text(0).replace(text(1), text(2))
      case "split" =>
        val value = text(0)
        val delimiter = text(1)
        if delimiter.isEmpty then value.codePoints().toArray.toVector.map(cp => new String(Character.toChars(cp)))
        else value.split(java.util.regex.Pattern.quote(delimiter), -1).toVector
      case "tointeger" => args.head match
        case n: Long => n
        case n: Number => integer(n.toString)
        case s: String => integer(s.trim)
        case _ => throw CypherFailure("TypeError", "runtime", "InvalidArgumentValue", "toInteger() requires a number or string")
      case "tofloat" => args.head match
        case n: Number => n.doubleValue()
        case s: String => s.trim.toDoubleOption.map(identity[Any]).orNull
        case _ => throw CypherFailure("TypeError", "runtime", "InvalidArgumentValue", "toFloat() requires a number or string")
      case "toboolean" => args.head match
        case b: Boolean => b
        case s: String => s.trim.toLowerCase(Locale.ROOT) match
          case "true" => true
          case "false" => false
          case _ => null
        case _ => throw CypherFailure("TypeError", "runtime", "InvalidArgumentValue", "toBoolean() requires a Boolean or string")
      case "tostring" => args.head match
        case value: (String | Number | Boolean | LocalTemporal.Value | CypherDuration) => value.toString
        case _ => throw CypherFailure("TypeError", "runtime", "InvalidArgumentValue", "toString() requires a scalar value")
      case _ => throw IllegalArgumentException(s"unknown function: $name")

  private def integer(value: String): Any =
    Try(BigDecimal(value).toBigInt).toOption.filter(_.isValidLong).map(v => v.toLong: Any).orNull
