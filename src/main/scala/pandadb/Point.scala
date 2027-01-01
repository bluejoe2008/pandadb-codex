package pandadb

import java.util.Locale

private[pandadb] final case class Point private (crs: Point.Crs, x: Double, y: Double, z: Option[Double]):
  require(crs.threeDimensional == z.isDefined, s"${crs.cypherName} requires ${if crs.threeDimensional then 3 else 2} coordinates")
  require(x.isFinite && y.isFinite && z.forall(_.isFinite), "point coordinates must be finite")
  require(!crs.geographic || (y >= -90 && y <= 90), "point latitude must be between -90 and 90")

  def component(name: String): Any = name match
    case "srid" => crs.srid
    case "crs" => crs.cypherName
    case "x" => x
    case "y" => y
    case "z" => z.map(Double.box).orNull
    case "longitude" if crs.geographic => x
    case "latitude" if crs.geographic => y
    case "height" if crs.geographic => z.map(Double.box).orNull
    case _ => null

private[pandadb] object Point:
  enum Crs(val srid: Long, val cypherName: String, val geographic: Boolean, val threeDimensional: Boolean):
    case Cartesian2D extends Crs(7203, "cartesian", false, false)
    case Cartesian3D extends Crs(9157, "cartesian-3d", false, true)
    case Wgs84_2D extends Crs(4326, "wgs-84", true, false)
    case Wgs84_3D extends Crs(4979, "wgs-84-3d", true, true)

  object Crs:
    def bySrid(srid: Long): Crs =
      values.find(_.srid == srid).getOrElse(throw IllegalArgumentException(s"unknown point SRID: $srid"))

    def byName(name: String): Crs =
      val normalized = name.toLowerCase(Locale.ROOT)
      if normalized == "wgs-84-2d" then Wgs84_2D
      else values.find(_.cypherName == normalized)
        .getOrElse(throw IllegalArgumentException(s"unknown point CRS: $name"))

    def infer(geographic: Boolean, threeDimensional: Boolean): Crs = (geographic, threeDimensional) match
      case (false, false) => Cartesian2D
      case (false, true) => Cartesian3D
      case (true, false) => Wgs84_2D
      case (true, true) => Wgs84_3D

  private val cartesian = Set("x", "y", "z")
  private val geographic = Set("longitude", "latitude", "height")
  private val keys = cartesian ++ geographic ++ Set("crs", "srid")

  def fromCoordinates(crs: Crs, x: Double, y: Double, z: Option[Double]): Point =
    val longitude = if crs.geographic && (x < -180 || x > 180) then
      val wrapped = x % 360
      if wrapped < -180 then wrapped + 360 else if wrapped > 180 then wrapped - 360 else wrapped
    else x
    Point(crs, longitude, y, z)

  def construct(value: Any): Point = value match
    case null => null
    case map: Map[?, ?] => fromMap(map.asInstanceOf[Map[String, Any]])
    case _ => throw IllegalArgumentException("point() expects a coordinate map")

  private def fromMap(values: Map[String, Any]): Point =
    require(values.keySet.subsetOf(keys), "unknown point coordinate or CRS field")
    if values.valuesIterator.contains(null) then return null
    val namedGeographic = values.keysIterator.exists(geographic)
    require(!namedGeographic || !values.keysIterator.exists(cartesian), "use one set of coordinate names for point()")
    require(!values.contains("crs") || !values.contains("srid"), "specify either crs or srid for point()")
    val (first, second, third) = if namedGeographic then ("longitude", "latitude", "height") else ("x", "y", "z")
    val crs = values.get("crs") match
      case Some(name: String) => Crs.byName(name)
      case Some(_) => throw IllegalArgumentException("point crs must be a string")
      case None => values.get("srid") match
        case Some(srid: Long) => Crs.bySrid(srid)
        case Some(_) => throw IllegalArgumentException("point srid must be an integer")
        case None => Crs.infer(namedGeographic, values.contains(third))
    require(!namedGeographic || crs.geographic, "longitude and latitude require a geographic CRS")

    def coordinate(name: String): Double = values.get(name) match
      case Some(value: Number) => value.doubleValue()
      case _ => throw IllegalArgumentException(s"point $name must be a number")

    fromCoordinates(crs, coordinate(first), coordinate(second), Option.when(values.contains(third))(coordinate(third)))
