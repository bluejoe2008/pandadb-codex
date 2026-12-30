package pandadb

import org.jline.utils.WCWidth
import org.neo4j.driver.Value
import org.neo4j.driver.types.TypeSystem
import scala.jdk.CollectionConverters.*

private[pandadb] object ShellTable:
  val defaultWidth = 100
  private val types = TypeSystem.getDefault()

  def formatValue(value: Value): String =
    if value.hasType(types.MAP()) then
      val kind = value.get("$type")
      val mimeType = value.get("mimeType")
      val size = value.get("size")
      if kind.hasType(types.STRING()) && kind.asString() == "BLOB" &&
          mimeType.hasType(types.STRING()) && size.hasType(types.INTEGER()) then
        s"BLOB (${mimeType.asString()}, ${size.asLong()} bytes)"
      else
        value.asMap[String](formatValue).asScala.iterator.map { (key, item) => s"$key: $item" }
          .mkString("{", ", ", "}")
    else if value.hasType(types.LIST()) then
      value.values().asScala.iterator.map(formatValue).mkString("[", ", ", "]")
    else value.toString

  def render(headers: Vector[String], rows: Vector[Vector[String]], terminalWidth: Int): String =
    if headers.isEmpty then return ""
    val cells = (headers +: rows).map(_.map(escapeControls))
    val naturalWidths = headers.indices.map { index =>
      cells.iterator.map(row => displayWidth(row(index))).max.max(1)
    }.toVector
    val maxWidth = if terminalWidth > 0 then terminalWidth else defaultWidth
    val spaceForCells = (maxWidth - headers.size * 3 - 1).max(headers.size * 2)
    val shares = naturalWidths.map(_.min(spaceForCells / headers.size))
    var available = spaceForCells - shares.sum
    val widths = shares.zip(naturalWidths).map { (share, natural) =>
      val extra = (natural - share).min(available)
      available -= extra
      share + extra
    }

    val border = widths.map(width => "-" * (width + 2)).mkString("+", "+", "+")
    def formatRow(row: Vector[String]): Vector[String] =
      val wrapped = row.zip(widths).map { (cell, width) => wrap(cell, width) }
      Vector.tabulate(wrapped.iterator.map(_.size).max) { line =>
        wrapped.zip(widths).map { (parts, width) =>
          val text = parts.lift(line).getOrElse("")
          text + (" " * (width - displayWidth(text)))
        }.mkString("| ", " | ", " |")
      }

    val body = cells.tail.flatMap(formatRow)
    val title = formatRow(cells.head)
    val data = if body.isEmpty then Vector.empty else Vector(border) ++ body
    (Vector(border) ++ title ++ data :+ border).mkString("\n")

  private def escapeControls(text: String): String =
    text.flatMap {
      case '\n' => "\\n"
      case '\r' => "\\r"
      case '\t' => "\\t"
      case ch if Character.isISOControl(ch) => f"\\u${ch.toInt}%04x"
      case ch => ch.toString
    }

  private def displayWidth(text: String): Int =
    text.codePoints().map(point => WCWidth.wcwidth(point).max(0)).sum()

  private def wrap(text: String, limit: Int): Vector[String] =
    val lines = Vector.newBuilder[String]
    val current = new java.lang.StringBuilder()
    val points = text.codePoints().iterator()
    var width = 0
    while points.hasNext do
      val point = points.nextInt()
      val pointWidth = WCWidth.wcwidth(point).max(0)
      if width + pointWidth > limit then
        lines += current.toString
        current.setLength(0)
        width = 0
      current.appendCodePoint(point)
      width += pointWidth
    lines += current.toString
    lines.result()
