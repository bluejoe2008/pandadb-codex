package pandadb

import java.util.regex.Pattern

private[pandadb] object CypherScript:
  final case class Input(statements: Vector[String], remainder: Option[String]):
    def atEnd: Vector[String] = statements ++ remainder

  private val token = Pattern.compile(
    """(?s)(?<trivia>\s+|//[^\r\n]*|/\*.*?\*/)|(?<end>;)|""" +
      """'(?:[^'\\]|\\.)*+'|"(?:[^"\\]|\\.)*+"|`(?:``|[^`\r\n])*+`|""" +
      """(?<unclosed>/\*|['"`])|[^\s;'"`/]+|/"""
  )

  def parse(text: String): Input =
    val matcher = token.matcher(text)
    val statements = Vector.newBuilder[String]
    var start = 0
    var hasCode = false
    var unclosed = false
    while !unclosed && matcher.find() do
      if matcher.group("end") != null then
        if hasCode then statements += text.substring(start, matcher.start()).trim
        start = matcher.end()
        hasCode = false
      else if matcher.group("trivia") == null then
        hasCode = true
        unclosed = matcher.group("unclosed") != null
    Input(statements.result(), Option.when(hasCode)(text.substring(start).trim))
