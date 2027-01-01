package pandadb

import java.time.*
import pandadb.PackStream.Structure

private[pandadb] object NativeValues:
  type Value = LocalTemporal.Value | Point | CypherDuration

  def encode(value: Value): Structure = value match
    case d: CypherDuration => Structure(0x45, Vector(d.months, d.days, d.seconds, d.nanos))
    case date: LocalDate => Structure(0x44, Vector(date.toEpochDay))
    case time: LocalTime => Structure(0x74, Vector(time.toNanoOfDay))
    case datetime: LocalDateTime => Structure(0x64, Vector(datetime.toEpochSecond(ZoneOffset.UTC), datetime.getNano))
    case time: OffsetTime => Structure(0x54, Vector(time.toLocalTime.toNanoOfDay, time.getOffset.getTotalSeconds))
    case dt: ZonedDateTime => encodeDateTime(dt, legacy = false)
    case point: Point =>
      val coordinates = Vector(point.x, point.y) ++ point.z
      Structure(if point.z.isEmpty then 0x58 else 0x59, Vector(point.crs.srid) ++ coordinates)

  def encodeDateTime(dt: ZonedDateTime, legacy: Boolean): Structure =
    val seconds = if legacy then dt.toLocalDateTime.toEpochSecond(ZoneOffset.UTC) else dt.toEpochSecond
    dt.getZone match
      case offset: ZoneOffset => Structure(if legacy then 0x46 else 0x49, Vector(seconds, dt.getNano, offset.getTotalSeconds))
      case zone => Structure(if legacy then 0x66 else 0x69, Vector(seconds, dt.getNano, zone.getId))

  def decode(value: Structure): Value = checked("native value") {
    value match
      case Structure(0x45, Vector(m: Long, d: Long, s: Long, n: Long)) => CypherDuration(m,d,s,Math.toIntExact(n))
      case Structure(0x44, Vector(days: Long)) => LocalDate.ofEpochDay(days)
      case Structure(0x74, Vector(nanos: Long)) => LocalTime.ofNanoOfDay(nanos)
      case Structure(0x64, Vector(seconds: Long, nanos: Long)) =>
        require(nanos >= 0 && nanos < 1000000000, "invalid LOCAL DATETIME nanoseconds")
        LocalDateTime.ofEpochSecond(seconds, nanos.toInt, ZoneOffset.UTC)
      case Structure(0x54, Vector(nanos: Long, offset: Long)) =>
        LocalTime.ofNanoOfDay(nanos).atOffset(ZoneOffset.ofTotalSeconds(Math.toIntExact(offset)))
      case Structure(tag, Vector(seconds: Long, nanos: Long, zone)) if Set(0x49, 0x69, 0x46, 0x66)(tag) =>
        require(nanos >= 0 && nanos < 1000000000, "invalid DATETIME nanoseconds")
        val id = zone match
          case offset: Long if tag == 0x49 || tag == 0x46 => ZoneOffset.ofTotalSeconds(Math.toIntExact(offset))
          case name: String if tag == 0x69 || tag == 0x66 => ZoneId.of(name)
          case _ => throw IllegalArgumentException("invalid DATETIME zone")
        if tag == 0x46 || tag == 0x66 then LocalDateTime.ofEpochSecond(seconds, nanos.toInt, ZoneOffset.UTC).atZone(id)
        else Instant.ofEpochSecond(seconds, nanos).atZone(id)
      case Structure(0x58, Vector(srid: Long, x: Double, y: Double)) =>
        Point.fromCoordinates(Point.Crs.bySrid(srid), x, y, None)
      case Structure(0x59, Vector(srid: Long, x: Double, y: Double, z: Double)) =>
        Point.fromCoordinates(Point.Crs.bySrid(srid), x, y, Some(z))
      case _ => throw IllegalArgumentException(f"unsupported or invalid Bolt value structure 0x${value.tag}%02x")
  }

  def decodeParameter(value: Any): Any = value match
    case value: Structure => decode(value)
    case list: Vector[?] => list.map(decodeParameter)
    case map: Map[?, ?] => map.view.mapValues(decodeParameter).toMap
    case scalar => scalar

  def component(value: Value, name: String): Any = value match
    case d: CypherDuration => d.component(name)
    case point: Point => point.component(name)
    case temporal: LocalTemporal.Value => LocalTemporal.component(temporal, name)

  def compare(left: Value, right: Value): Int = (left, right) match
    case (l: LocalDate, r: LocalDate) => l.compareTo(r)
    case (l: LocalTime, r: LocalTime) => l.compareTo(r)
    case (l: LocalDateTime, r: LocalDateTime) => l.compareTo(r)
    case (l: OffsetTime, r: OffsetTime) => l.compareTo(r)
    case (l: ZonedDateTime, r: ZonedDateTime) => l.compareTo(r)
    case (l: CypherDuration, r: CypherDuration) =>
      summon[Ordering[(BigDecimal, Long, Long, Int)]].compare(
        (l.average, l.months, l.days, l.nanos), (r.average, r.months, r.days, r.nanos))
    case (l: Point, r: Point) =>
      summon[Ordering[(Long, Double, Double, Double)]].compare(
        (l.crs.srid, l.x, l.y, l.z.getOrElse(0.0)), (r.crs.srid, r.x, r.y, r.z.getOrElse(0.0)))
    case _ => Integer.compare(rank(left), rank(right))

  private def rank(value: Value): Int = value match
    case _: CypherDuration => 6
    case _: Point => 0
    case _: OffsetTime => 1
    case _: LocalTime => 2
    case _: LocalDate => 3
    case _: LocalDateTime => 4
    case _: ZonedDateTime => 5

  def checked[A](name: String)(value: => A): A =
    try value
    catch
      case error: (DateTimeException | ArithmeticException) =>
        throw IllegalArgumentException(s"invalid $name: ${error.getMessage}", error)
