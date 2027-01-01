package pandadb

import org.neo4j.driver.Query
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

object PandaDB:
  /** Prepare a query for the Neo4j driver, preserving PandaDB BLOB parameters. */
  def query(cypher: String, parameters: Map[String, Any] = Map.empty): Query =
    val hasBlobs = parameters.valuesIterator.exists(_.isInstanceOf[BlobValue])
    if !hasBlobs then new Query(cypher, parameters.view.mapValues(driverValue).toMap.asJava)
    else
      val references = parameterReferences(cypher)
      val referenced = references.map(_.name).toSet
      val usedNames = mutable.Set.from(parameters.keySet ++ referenced)
      val bindings = mutable.Map.empty[String, Object]
      val expressions = mutable.Map.empty[String, String]
      val mimeNames = Iterator.from(0).map(index => s"pandadbBlobMimeType$index")

      parameters.foreach {
        case (name, _: BlobValue) if !referenced(name) => ()
        case (name, BlobUrl(url)) =>
          bindings(name) = url
          expressions(name) = s"BLOB.load(${parameter(name)})"
        case (name, BlobContent(content, mimeType)) =>
          val mimeName = mimeNames.find(candidate => !usedNames(candidate)).get
          usedNames += mimeName
          bindings(mimeName) = mimeType
          bindings(name) = content.clone()
          expressions(name) = s"BLOB.bytes(${parameter(mimeName)}, ${parameter(name)})"
        case (name, value) => bindings(name) = driverValue(value)
      }

      val rewritten = new StringBuilder(cypher.length)
      var offset = 0
      references.foreach { ref =>
        expressions.get(ref.name).foreach { expression =>
          rewritten.append(cypher.substring(offset, ref.start))
          rewritten.append(expression)
          offset = ref.end
        }
      }
      rewritten.append(cypher.substring(offset))
      new Query(rewritten.toString, bindings.toMap.asJava)

  private def parameter(name: String): String = "$`" + name.replace("`", "``") + "`"

  private def driverValue(value: Any): Object = value match
    case _: BlobValue => throw IllegalArgumentException("BlobValue must be a top-level query parameter")
    case map: collection.Map[?, ?] => map.iterator.map { (name, entry) =>
      require(name != null && name.isInstanceOf[String], "query parameter maps must have string keys")
      name.asInstanceOf[String] -> driverValue(entry)
    }.toMap.asJava
    case seq: collection.Seq[?] => seq.map(driverValue).asJava
    case other => other.asInstanceOf[Object]

  private val comment = """//[^\r\n]*|/\*[\s\S]*?\*/"""
  private val quotedName = """`(?:``|[^`\r\n])++`"""
  private val quotedString = """'(?:[^'\\]|\\.)*+'|"(?:[^"\\]|\\.)*+""""
  private val token = (comment + "|" + quotedString + "|" + quotedName +
    """|\$(?:\s+|""" + comment + """)*(?<name>[A-Za-z_][A-Za-z_0-9]*|""" + quotedName + ")").r

  private final case class ParameterReference(name: String, start: Int, end: Int)

  private def parameterReferences(text: String): Vector[ParameterReference] =
    token.findAllMatchIn(text).flatMap { matchResult =>
      Option(matchResult.group("name")).map { name =>
        val decoded = if name.startsWith("`") then name.drop(1).dropRight(1).replace("``", "`") else name
        ParameterReference(decoded, matchResult.start, matchResult.end)
      }
    }.toVector
