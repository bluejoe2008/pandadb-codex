package pandadb

import java.time.*
import java.time.temporal.{ChronoUnit, ChronoField}
import java.time.temporal.IsoFields

private[pandadb] object LocalTemporal:
  type Value = LocalDate | LocalTime | LocalDateTime | OffsetTime | ZonedDateTime

  val constructors: Set[String] = Set("date", "localtime", "localdatetime", "time", "datetime")
  private val calendarFields = Set("year", "month", "day", "quarter", "dayOfQuarter", "ordinalDay", "week", "dayOfWeek", "weekDay")
  private val fractions = Vector("millisecond" -> 1000000, "microsecond" -> 1000, "nanosecond" -> 1)
  private val timeFields = Set("hour", "minute", "second") ++ fractions.map(_._1)

  def construct(name: String, args: Vector[Any], now: => ZonedDateTime): Any = NativeValues.checked(name) {
    (name, args) match
      case (_, Vector(null)) => null
      case ("date", Vector()) => now.toLocalDate
      case ("localtime", Vector()) => now.toLocalTime
      case ("localdatetime", Vector()) => now.toLocalDateTime
      case ("time", Vector()) => now.toOffsetDateTime.toOffsetTime
      case ("datetime", Vector()) => now
      case (_, Vector(text: String)) => parse(name, text)
      case (_, Vector(value: Value)) => project(name, value)
      case (_, Vector(map: Map[?, ?])) => fromMap(name, map.asInstanceOf[Map[String, Any]])
      case _ => throw IllegalArgumentException(s"$name() expects zero arguments or one temporal value, ISO string or component map")
  }

  private val weekDate = """(\d{4})-?W(\d{2})(?:-?(\d))?""".r
  private val ordinal = """(\d{4})-?(\d{3})""".r
  private val basic = """(\d{4})(?:-?(\d{2})(?:-?(\d{2}))?)?""".r
  private val clockText = """(\d{2})(?::?(\d{2})(?::?(\d{2})(?:[.,](\d{1,9}))?)?)?(Z|[+-]\d{2}(?::?\d{2}(?::?\d{2})?)?)?(?:\[([^\]]+)\])?""".r

  private def parseDate(text: String): LocalDate = text match
    case weekDate(y, w, d) => week(y.toInt, w.toInt, Option(d).fold(1)(_.toInt))
    case ordinal(y, d) => LocalDate.ofYearDay(y.toInt, d.toInt)
    case basic(y, m, d) => LocalDate.of(y.toInt, Option(m).fold(1)(_.toInt), Option(d).fold(1)(_.toInt))
    case _ => LocalDate.parse(text)

  private def week(year: Int, number: Int, day: Int): LocalDate =
    val result = LocalDate.of(year, 1, 4).`with`(IsoFields.WEEK_OF_WEEK_BASED_YEAR, number)
      .`with`(ChronoField.DAY_OF_WEEK, day)
    require(result.get(IsoFields.WEEK_BASED_YEAR) == year, "invalid ISO week")
    result

  private def parse(name: String, text: String): Value =
    if name == "date" then return parseDate(text)
    val split = if name.endsWith("datetime") then text.split("T", 2) else Array(text)
    val date = if name.endsWith("datetime") then Some(parseDate(split.head)) else None
    val time = if date.isDefined && split.length == 1 then "00" else split.last
    time match
      case clockText(h, m, s, fraction, offset, zone) =>
        val t = LocalTime.of(h.toInt, Option(m).fold(0)(_.toInt), Option(s).fold(0)(_.toInt),
          Option(fraction).fold(0)(_.padTo(9, '0').toInt))
        val off = Option(offset).map(ZoneOffset.of)
        require(!name.startsWith("local") || (off.isEmpty && zone == null), "local values cannot specify a zone")
        name match
          case "localtime" => t
          case "localdatetime" => date.get.atTime(t)
          case "time" =>
            require(zone == null, "time expects a fixed offset")
            t.atOffset(off.getOrElse(ZoneOffset.UTC))
          case "datetime" =>
            val local = date.get.atTime(t)
            val id = Option(zone).map(ZoneId.of).getOrElse(off.getOrElse(ZoneOffset.UTC))
            off.fold(local.atZone(id))(o => ZonedDateTime.ofStrict(local, o, id))
      case _ => throw IllegalArgumentException(s"invalid $name string")

  def dateOf(v: Value): Option[LocalDate] = v match
    case d: LocalDate => Some(d)
    case d: LocalDateTime => Some(d.toLocalDate)
    case d: ZonedDateTime => Some(d.toLocalDate)
    case _ => None

  def timeOf(v: Value): LocalTime = v match
    case t: LocalTime => t
    case t: OffsetTime => t.toLocalTime
    case d: LocalDateTime => d.toLocalTime
    case d: ZonedDateTime => d.toLocalTime
    case _: LocalDate => LocalTime.MIDNIGHT

  def zoneOf(v: Value): Option[ZoneId] = v match
    case t: OffsetTime => Some(t.getOffset)
    case d: ZonedDateTime => Some(d.getZone)
    case _ => None

  private def project(name: String, value: Value): Value =
    def date = dateOf(value).getOrElse(throw IllegalArgumentException("expected a date component"))
    name match
      case "date" => date
      case "localtime" => timeOf(value)
      case "time" => value match
        case d: ZonedDateTime => d.toOffsetDateTime.toOffsetTime
        case t: OffsetTime => t
        case _ => timeOf(value).atOffset(ZoneOffset.UTC)
      case "localdatetime" => date.atTime(timeOf(value))
      case "datetime" => value match
        case d: ZonedDateTime => d
        case _ => date.atTime(timeOf(value)).atZone(ZoneOffset.UTC)

  private def fromMap(name: String, values: Map[String, Any]): Any =
    val supported = name match
      case "date" => calendarFields + "date"
      case "localtime" => timeFields + "time"
      case "time" => timeFields ++ Set("time", "timezone")
      case "localdatetime" => calendarFields ++ timeFields ++ Set("date", "time", "datetime")
      case "datetime" => calendarFields ++ timeFields ++ Set("date", "time", "datetime", "timezone")
    require(values.nonEmpty && values.keySet.subsetOf(supported), s"invalid $name() component map")
    if values.valuesIterator.contains(null) then return null
    def source(key: String) = values.get(key).map {
      case v: Value => v
      case _ => throw IllegalArgumentException(s"invalid $key component")
    }
    val dt = source("datetime")
    val date = source("date").orElse(dt).map(v => dateOf(v).getOrElse(throw IllegalArgumentException("missing date")))
    val time = source("time").orElse(dt)
    require(!time.exists(_.isInstanceOf[LocalDate]), "missing time")
    val zone = values.get("timezone").map(x => ZoneId.of(x.toString))
    val t = clock(values, time.map(timeOf))
    name match
      case "date" => calendar(values, date)
      case "localtime" => t
      case "time" =>
        val base = time.collect {
          case v: OffsetTime => v.getOffset
          case v: ZonedDateTime => v.getOffset
        }
        val target = zone.map(_.getRules.getOffset(Instant.now())).orElse(base).getOrElse(ZoneOffset.UTC)
        t.atOffset(base.getOrElse(target)).withOffsetSameInstant(target)
      case "localdatetime" => calendar(values, date).atTime(t)
      case "datetime" =>
        val local = calendar(values, date).atTime(t)
        val base = time.flatMap(zoneOf)
        val target = zone.orElse(base).getOrElse(ZoneOffset.UTC)
        local.atZone(base.getOrElse(target)).withZoneSameInstant(target)

  private def integer(values: Map[String, Any], key: String, default: => Int): Int = values.get(key) match
    case Some(n: Long) => Math.toIntExact(n)
    case None => default
    case _ => throw IllegalArgumentException(s"$key must be an integer")

  private def calendar(values: Map[String, Any], base: Option[LocalDate]): LocalDate =
    val weekMode = values.keySet.exists(Set("week", "dayOfWeek", "weekDay"))
    val quarterMode = values.keySet.exists(Set("quarter", "dayOfQuarter"))
    val modes = Vector(weekMode, quarterMode, values.contains("ordinalDay"), values.keySet.exists(Set("month","day")))
    require(modes.count(identity) <= 1, "cannot mix calendar representations")
    val year = integer(values, "year", base.map(d => if weekMode then d.get(IsoFields.WEEK_BASED_YEAR) else d.getYear)
      .getOrElse(throw IllegalArgumentException("year is required")))
    if weekMode then
      week(year, integer(values, "week", base.fold(1)(_.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR))),
        integer(values, "dayOfWeek", integer(values, "weekDay", base.fold(1)(_.getDayOfWeek.getValue))))
    else if quarterMode then
      val q = integer(values, "quarter", base.fold(1)(_.get(IsoFields.QUARTER_OF_YEAR)))
      val day = integer(values, "dayOfQuarter", base.fold(1)(_.get(IsoFields.DAY_OF_QUARTER)))
      require(q >= 1 && q <= 4 && day >= 1 && day <= 92, "invalid quarter date")
      val result = LocalDate.of(year, 3*q-2, 1).plusDays(day-1L)
      require(result.get(IsoFields.QUARTER_OF_YEAR) == q, "invalid day of quarter")
      result
    else if values.contains("ordinalDay") then LocalDate.ofYearDay(year, integer(values, "ordinalDay", 1))
    else LocalDate.of(year, integer(values, "month", base.fold(1)(_.getMonthValue)),
      integer(values, "day", base.fold(1)(_.getDayOfMonth)))

  private def clock(values: Map[String, Any], base: Option[LocalTime]): LocalTime =
    val selected = base.getOrElse(LocalTime.MIDNIGHT)
    val hour = integer(values, "hour", selected.getHour)
    val minute = integer(values, "minute", selected.getMinute)
    val second = integer(values, "second", selected.getSecond)
    val components = fractions.filter((key, _) => values.contains(key))
    val nanos = if components.isEmpty then selected.getNano
      else components.foldLeft((0, 1000000000)) { case ((sum, limit), (key, unit)) =>
        val value = integer(values, key, 0)
        require(value >= 0 && value < limit / unit, s"invalid $key")
        (sum + value * unit, unit)
      }._1
    LocalTime.of(hour, minute, second, nanos)

  def component(value: Value, name: String): Any = value match
    case z: ZonedDateTime => name match
      case "timezone" => z.getZone.getId
      case "epochSeconds" => z.toEpochSecond
      case "epochMillis" => z.toInstant.toEpochMilli
      case _ if name.startsWith("offset") => component(z.toOffsetDateTime.toOffsetTime, name)
      case _ => component(z.toLocalDateTime, name)
    case o: OffsetTime => name match
      case "timezone" | "offset" => o.getOffset.getId
      case "offsetSeconds" => o.getOffset.getTotalSeconds.toLong
      case "offsetMinutes" => o.getOffset.getTotalSeconds / 60L
      case _ => timeComponent(o.toLocalTime, name)
    case date: LocalDate => dateComponent(date, name)
    case time: LocalTime => timeComponent(time, name)
    case datetime: LocalDateTime =>
      if timeFields(name) then timeComponent(datetime.toLocalTime, name)
      else dateComponent(datetime.toLocalDate, name)

  private def dateComponent(date: LocalDate, name: String): Any =
    val value = name match
      case "year" => date.getYear
      case "month" => date.getMonthValue
      case "day" => date.getDayOfMonth
      case "ordinalDay" => date.getDayOfYear
      case "dayOfWeek" | "weekDay" => date.getDayOfWeek.getValue
      case "quarter" => date.get(IsoFields.QUARTER_OF_YEAR)
      case "dayOfQuarter" => date.get(IsoFields.DAY_OF_QUARTER)
      case "week" => date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
      case "weekYear" => date.get(IsoFields.WEEK_BASED_YEAR)
      case _ => return null
    value.toLong

  private def timeComponent(time: LocalTime, name: String): Any =
    val value = name match
      case "hour" => time.getHour
      case "minute" => time.getMinute
      case "second" => time.getSecond
      case "millisecond" => time.getNano / 1000000
      case "microsecond" => time.getNano / 1000
      case "nanosecond" => time.getNano
      case _ => return null
    value.toLong

  def invoke(name: String, method: String, args: Vector[Any]): Any = NativeValues.checked(name) {
    if args.contains(null) then null
    else (name, method, args) match
      case ("datetime", "fromepoch", Vector(seconds: Long, nanos: Long)) =>
        require(nanos >= 0 && nanos < 1000000000, "invalid nanoseconds")
        Instant.ofEpochSecond(seconds, nanos).atZone(ZoneOffset.UTC)
      case ("datetime", "fromepochmillis", Vector(ms: Long)) => Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC)
      case (_, "truncate", Vector(unit: String, source: Value)) => truncate(name, unit, source, Map.empty)
      case (_, "truncate", Vector(unit: String, source: Value, fields: Map[?, ?])) =>
        truncate(name, unit, source, fields.asInstanceOf[Map[String, Any]])
      case _ => throw IllegalArgumentException(s"invalid $name.$method() call")
  }

  private def truncate(name: String, raw: String, source: Value, fields: Map[String, Any]): Any =
    val unit = raw.toLowerCase(java.util.Locale.ROOT)
    val precision = Map("hour" -> ChronoUnit.HOURS, "minute" -> ChronoUnit.MINUTES, "second" -> ChronoUnit.SECONDS,
      "millisecond" -> ChronoUnit.MILLIS, "microsecond" -> ChronoUnit.MICROS)
    val hasDate = name == "date" || name.endsWith("datetime")
    require(if hasDate then name != "date" || !precision.contains(unit) else unit == "day" || precision.contains(unit), "invalid truncation unit")
    require(fields.keySet.intersect(Set("date", "time", "datetime")).isEmpty, "cannot replace the truncation source")
    val date = if !hasDate then Map.empty else
      val d = dateOf(source).getOrElse(throw IllegalArgumentException("missing date"))
      val first = unit match
        case "millennium" | "century" | "decade" =>
          val n = Map("millennium" -> 1000, "century" -> 100, "decade" -> 10)(unit)
          LocalDate.of(Math.floorDiv(d.getYear, n) * n, 1, 1)
        case "year" => d.withDayOfYear(1)
        case "quarter" => d.withDayOfMonth(1).withMonth(3 * (d.get(IsoFields.QUARTER_OF_YEAR) - 1) + 1)
        case "month" => d.withDayOfMonth(1)
        case "weekyear" => week(d.get(IsoFields.WEEK_BASED_YEAR), 1, 1)
        case "week" => d.minusDays(d.getDayOfWeek.getValue - 1L)
        case "day" => d
        case _ if precision.contains(unit) => d
        case _ => throw IllegalArgumentException("invalid truncation unit")
      Map("date" -> first)
    val clockFields = if name == "date" then Map.empty else
      val t = precision.get(unit).fold(LocalTime.MIDNIGHT)(timeOf(source).truncatedTo)
      val fraction = if fields.contains("nanosecond") && Set("millisecond", "microsecond")(unit) then
        val extra = integer(fields, "nanosecond", 0)
        require(extra >= 0 && extra < precision(unit).getDuration.toNanos, "invalid nanosecond override")
        Map("nanosecond" -> (t.getNano.toLong + extra))
      else Map.empty
      Map("time" -> t) ++ fraction
    val zone = if name == "datetime" || name == "time" then
      Map("timezone" -> (source match
        case z: ZonedDateTime if name == "time" => z.getOffset.getId
        case _ => zoneOf(source).getOrElse(ZoneOffset.UTC).getId))
    else Map.empty
    fromMap(name, zone ++ fields ++ date ++ clockFields)
