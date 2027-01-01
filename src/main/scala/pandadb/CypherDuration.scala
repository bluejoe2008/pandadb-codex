package pandadb

import java.time.*
import java.time.temporal.ChronoUnit

/** Calendar units stay separate from elapsed seconds across month ends and DST changes. */
private[pandadb] final case class CypherDuration(months: Long, days: Long, seconds: Long, nanos: Int):
  require(nanos >= 0 && nanos < 1000000000, "invalid duration nanoseconds")
  def elapsed: BigDecimal = BigDecimal(seconds) + BigDecimal(nanos, 9)
  def average: BigDecimal = BigDecimal(months) * 2629746 + BigDecimal(days) * 86400 + elapsed

  def component(name: String): Any = name match
    case "years" => months / 12
    case "quarters" => months / 3
    case "months" => months
    case "weeks" => days / 7
    case "days" => days
    case "hours" => seconds / 3600
    case "minutes" => seconds / 60
    case "seconds" => seconds
    case "milliseconds" => Math.addExact(Math.multiplyExact(seconds, 1000L), nanos / 1000000L)
    case "microseconds" => Math.addExact(Math.multiplyExact(seconds, 1000000L), nanos / 1000L)
    case "nanoseconds" => Math.addExact(Math.multiplyExact(seconds, 1000000000L), nanos.toLong)
    case "quartersOfYear" => months / 3 % 4
    case "monthsOfQuarter" => months % 3
    case "monthsOfYear" => months % 12
    case "daysOfWeek" => days % 7
    case "minutesOfHour" => seconds / 60 % 60
    case "secondsOfMinute" => seconds % 60
    case "millisecondsOfSecond" => nanos / 1000000L
    case "microsecondsOfSecond" => nanos / 1000L
    case "nanosecondsOfSecond" => nanos.toLong
    case _ => null

  override def toString: String =
    val out = new StringBuilder("P")
    def part(n: Long, suffix: String): Unit = if n != 0 then out.append(n).append(suffix)
    part(months / 12, "Y")
    part(months % 12, "M")
    part(days, "D")
    if seconds != 0 || nanos != 0 || out.length == 1 then
      out.append("T")
      val whole = elapsed.toLong
      part(whole / 3600, "H")
      part(whole / 60 % 60, "M")
      val remainder = elapsed - BigDecimal(whole / 60 * 60)
      if remainder != 0 || whole == 0 then out.append(remainder.bigDecimal.stripTrailingZeros.toPlainString).append("S")
    out.result()

  def scale(factor: BigDecimal): CypherDuration =
    CypherDuration.build(factor * months, factor * days, factor * elapsed)

  def add(other: CypherDuration): CypherDuration =
    val t = Duration.ofSeconds(seconds, nanos).plusSeconds(other.seconds).plusNanos(other.nanos)
    CypherDuration(Math.addExact(months, other.months), Math.addExact(days, other.days), t.getSeconds, t.getNano)

  def shift(value: LocalTemporal.Value): LocalTemporal.Value = NativeValues.checked("temporal arithmetic") {
    value match
      case d: LocalDate => d.plusMonths(months).plusDays(days).plusDays(elapsed.toLong / 86400)
      case t: LocalTime => t.plusSeconds(seconds).plusNanos(nanos)
      case t: OffsetTime => t.plusSeconds(seconds).plusNanos(nanos)
      case d: LocalDateTime => d.plusMonths(months).plusDays(days).plusSeconds(seconds).plusNanos(nanos)
      case d: ZonedDateTime => d.plusMonths(months).plusDays(days).plusSeconds(seconds).plusNanos(nanos)
  }

private[pandadb] object CypherDuration:
  import LocalTemporal.{Value, dateOf, timeOf, zoneOf}
  private val keys = Vector("years","months","weeks","days","hours","minutes","seconds","milliseconds","microseconds","nanoseconds")
  private val number = """([+-]?\d+(?:[.,]\d+)?)"""
  private val iso = ("([+-]?)P" + "YMWD".map(c => s"(?:$number$c)?").mkString +
    "(?:T" + "HMS".map(c => s"(?:$number$c)?").mkString + ")?").r
  private val extended = """P(\d{4})-(\d\d)-(\d\d)T(\d\d):(\d\d):(\d\d(?:\.\d+)?)""".r

  private def build(months: BigDecimal, days: BigDecimal, seconds: BigDecimal): CypherDuration =
    def whole(n: BigDecimal) = n.setScale(0, BigDecimal.RoundingMode.DOWN).toLongExact
    val m = whole(months)
    val d0 = days + (months - m) * BigDecimal("30.436875")
    val d = whole(d0)
    val s0 = seconds + (d0 - d) * 86400
    val s = whole(s0)
    val elapsed = Duration.ofSeconds(s, whole((s0 - s) * 1000000000))
    CypherDuration(m, d, elapsed.getSeconds, elapsed.getNano)

  private def components(map: Map[String, BigDecimal]): CypherDuration =
    require(map.nonEmpty && map.keys.forall(keys.contains), "invalid duration components")
    val n = map.withDefaultValue(BigDecimal(0))
    build(n("years") * 12 + n("months"), n("weeks") * 7 + n("days"),
      n("hours") * 3600 + n("minutes") * 60 + n("seconds") + n("milliseconds") / 1000 +
        n("microseconds") / 1000000 + n("nanoseconds") / 1000000000)

  def construct(args: Vector[Any]): Any = NativeValues.checked("duration") {
    args match
      case Vector(null) => null
      case Vector(m: Map[?, ?]) => components(m.asInstanceOf[Map[Any, Any]].iterator.map {
        case (key: String, n: Number) => key -> BigDecimal(n.toString)
        case _ => throw IllegalArgumentException("expected numeric duration components")
      }.toMap)
      case Vector(text: String) => text match
        case extended(y,m,d,h,min,s) => components(keys.filterNot(_ == "weeks").zip(Vector(y,m,d,h,min,s).map(BigDecimal(_))).toMap)
        case iso(sign, parts*) if !text.endsWith("T") =>
          components(keys.zip(parts).collect { case (key, v) if v != null =>
            key -> (BigDecimal(v.replace(',', '.')) * (if sign == "-" then -1 else 1))
          }.toMap)
        case _ => throw IllegalArgumentException("invalid ISO duration")
      case _ => throw IllegalArgumentException("duration expects a string or component map")
  }

  def difference(method: String, args: Vector[Any]): Any = NativeValues.checked("duration") {
    if args.contains(null) then null
    else args match
      case Vector(a: Value, b: Value) =>
        def at(x: Value, y: Value): ZonedDateTime = x match
          case z: ZonedDateTime => z
          case _ =>
            val date = dateOf(x).orElse(dateOf(y)).getOrElse(LocalDate.EPOCH)
            date.atTime(timeOf(x)).atZone(zoneOf(x).orElse(zoneOf(y)).getOrElse(ZoneOffset.UTC))
        val start = at(a,b)
        val end = at(b,a)
        val calendar = dateOf(a).isDefined && dateOf(b).isDefined
        def units(t: ZonedDateTime, unit: ChronoUnit) = if calendar then unit.between(t, end) else 0L
        method match
          case "inmonths" => CypherDuration(units(start, ChronoUnit.MONTHS),0,0,0)
          case "indays" => CypherDuration(0,units(start, ChronoUnit.DAYS),0,0)
          case "between" | "inseconds" =>
            val m = if method == "between" then units(start, ChronoUnit.MONTHS) else 0L
            val afterMonths = start.plusMonths(m)
            val d = if method == "between" then units(afterMonths, ChronoUnit.DAYS) else 0L
            val t = Duration.between(afterMonths.plusDays(d), end)
            CypherDuration(m,d,t.getSeconds,t.getNano)
          case _ => throw IllegalArgumentException(s"unknown duration method $method")
      case _ => throw IllegalArgumentException("expected two temporal values")
  }
