package pandadb

import scala.util.matching.Regex
import scala.util.parsing.combinator.RegexParsers

private[pandadb] object Cypher extends RegexParsers:
  override val whiteSpace: Regex = """(?s)(?:\s+|//[^\r\n]*|/\*.*?\*/)+""".r

  enum Direction:
    case Out, In, Either

  final case class NodePattern(variable: Option[String], labels: Vector[String], properties: Map[String, Expr])
  final case class EdgePattern(variable: Option[String], kind: Option[String], properties: Map[String, Expr])
  final case class Path(first: NodePattern, tail: Vector[(Direction, EdgePattern, NodePattern)])
  final case class Item(expression: Expr, alias: Option[String]):
    def name: String = alias.getOrElse(expression.display)

  enum Expr:
    case Literal(value: Any, source: String)
    case Variable(name: String)
    case Parameter(name: String)
    case Property(base: Expr, name: String)
    case Record(items: Map[String, Expr])
    case Values(items: Vector[Expr])
    case Unary(op: String, expr: Expr)
    case Binary(left: Expr, op: String, right: Expr)
    case Function(name: String, args: Vector[Expr])
    case Exists(paths: Vector[Path], where: Option[Expr])
    case Star

    def display: String = this match
      case Literal(_, source) => source
      case Variable(name) => name
      case Parameter(name) => "$" + name
      case Property(base, name) => s"${base.display}.$name"
      case Unary(op, expr) => s"$op ${expr.display}"
      case Binary(left, op, right) => s"${left.display} $op ${right.display}"
      case Function(name, args) => args.map(_.display).mkString(s"$name(", ", ", ")")
      case Record(items) => items.iterator.map((name, value) => s"$name: ${value.display}").mkString("{", ", ", "}")
      case Values(items) => items.map(_.display).mkString("[", ", ", "]")
      case Exists(_, _) => "EXISTS { … }"
      case Star => "*"

  enum Clause:
    case Match(paths: Vector[Path], where: Option[Expr], optional: Boolean)
    case Create(paths: Vector[Path])
    case SetProperties(items: Vector[(String, String, Expr)])
    case Delete(items: Vector[Expr], detach: Boolean)
    case Unwind(value: Expr, variable: String)
    case With(projection: Projection, where: Option[Expr])
    case Return(projection: Projection)

  final case class Projection(
      items: Vector[Item], distinct: Boolean, order: Vector[(Expr, Boolean)], limit: Option[Expr]
  )
  final case class Statement(clauses: Vector[Clause], explain: Boolean):
    def writes: Boolean = !explain && clauses.exists {
      case Clause.Create(_) | Clause.SetProperties(_) | Clause.Delete(_, _) => true
      case _ => false
    }

  def parseStatement(text: String): Statement =
    parseAll(statement, text) match
      case Success(result, _) => result
      case ex: NoSuccess =>
        throw IllegalArgumentException(s"Cypher syntax at ${ex.next.pos.line}:${ex.next.pos.column}: ${ex.msg}")

  private def kw(text: String): Parser[String] = (s"(?i)$text(?![A-Za-z_0-9])").r
  private def name: Parser[String] =
    """[A-Za-z_][A-Za-z_0-9]*""".r | """`(?:[^`\r\n]|``)+`""".r ^^ (s => s.drop(1).dropRight(1).replace("``", "`"))

  private def statement: Parser[Statement] =
    opt(kw("EXPLAIN")) ~ rep1(clause) <~ opt(";") ^^ { case explain ~ clauses =>
      val output = clauses.zipWithIndex.collect { case (_: Clause.Return, index) => index }
      require(output.isEmpty || output == List(clauses.size - 1), "RETURN must be the final clause")
      Statement(clauses.toVector, explain.isDefined)
    }

  private def clause: Parser[Clause] =
    matchClause | createClause | setClause | deleteClause | unwindClause | withClause | returnClause

  private def matchClause: Parser[Clause] =
    opt(kw("OPTIONAL")) ~ (kw("MATCH") ~> paths) ~ opt(kw("WHERE") ~> expr) ^^ {
      case optional ~ patterns ~ where => Clause.Match(patterns, where, optional.isDefined)
    }

  private def createClause: Parser[Clause] = kw("CREATE") ~> paths ^^ Clause.Create.apply

  private def setClause: Parser[Clause] =
    kw("SET") ~> rep1sep(name ~ ("." ~> name) ~ ("=" ~> expr), ",") ^^ { items =>
      Clause.SetProperties(items.map { case variable ~ property ~ value => (variable, property, value) }.toVector)
    }

  private def deleteClause: Parser[Clause] =
    opt(kw("DETACH")) ~ (kw("DELETE") ~> rep1sep(expr, ",")) ^^ { case detach ~ items =>
      Clause.Delete(items.toVector, detach.isDefined)
    }

  private def unwindClause: Parser[Clause] =
    (kw("UNWIND") ~> expr) ~ (kw("AS") ~> name) ^^ { case value ~ variable => Clause.Unwind(value, variable) }

  private def withClause: Parser[Clause] =
    (kw("WITH") ~> projection) ~ opt(kw("WHERE") ~> expr) ^^ { case project ~ where => Clause.With(project, where) }

  private def returnClause: Parser[Clause] = kw("RETURN") ~> projection ^^ Clause.Return.apply

  private def projection: Parser[Projection] =
    opt(kw("DISTINCT")) ~ rep1sep(item, ",") ~
      opt(kw("ORDER") ~ kw("BY") ~> rep1sep(sortItem, ",")) ~
      opt(kw("LIMIT") ~> expr) ^^ { case distinct ~ items ~ order ~ limit =>
        Projection(items.toVector, distinct.isDefined, order.toVector.flatten, limit)
      }

  private def item: Parser[Item] =
    ("*" ^^^ Expr.Star | expr) ~ opt(kw("AS") ~> name) ^^ { case expression ~ alias => Item(expression, alias) }

  private def sortItem: Parser[(Expr, Boolean)] =
    expr ~ opt(kw("DESCENDING") | kw("DESC") | kw("ASCENDING") | kw("ASC")) ^^ {
      case e ~ order => e -> order.exists(_.toUpperCase(java.util.Locale.ROOT).startsWith("DESC"))
    }

  private def paths: Parser[Vector[Path]] = rep1sep(path, ",") ^^ (_.toVector)

  private def path: Parser[Path] =
    nodePattern ~ rep(edgePattern ~ nodePattern) ^^ { case first ~ tail =>
      Path(first, tail.map { case link ~ node => (link._1, link._2, node) }.toVector)
    }

  private def nodePattern: Parser[NodePattern] =
    "(" ~> opt(name) ~ rep(":" ~> name) ~ opt(properties) <~ ")" ^^ { case variable ~ labels ~ props =>
      NodePattern(variable, labels.toVector, props.getOrElse(Map.empty))
    }

  private def edgePattern: Parser[(Direction, EdgePattern)] =
    (("<-" ~> optionalEdge <~ "-") ^^ (Direction.In -> _)) |
    (("-" ~> optionalEdge) ~ ("->" ^^^ Direction.Out | "-" ^^^ Direction.Either) ^^ {
      case edge ~ direction => direction -> edge
    })

  private def optionalEdge: Parser[EdgePattern] =
    opt("[" ~> opt(name) ~ opt(":" ~> name) ~ opt(properties) <~ "]") ^^ {
      case Some(variable ~ kind ~ props) => EdgePattern(variable, kind, props.getOrElse(Map.empty))
      case None => EdgePattern(None, None, Map.empty)
    }

  private def properties: Parser[Map[String, Expr]] =
    "{" ~> repsep(name ~ (":" ~> expr), ",") <~ "}" ^^ { items =>
      require(items.map(_._1).distinct.size == items.size, "duplicate property name")
      items.map { case key ~ value => key -> value }.toMap
    }

  private def expr: Parser[Expr] = or

  private def binary(term: => Parser[Expr], operator: => Parser[String]): Parser[Expr] =
    term ~ rep(operator ~ term) ^^ { case first ~ tail =>
      tail.foldLeft(first) { case (left, op ~ right) =>
        Expr.Binary(left, op.toUpperCase(java.util.Locale.ROOT), right)
      }
    }

  private def or: Parser[Expr] = binary(and, kw("OR"))
  private def and: Parser[Expr] = binary(negated, kw("AND"))
  private def negated: Parser[Expr] =
    (kw("NOT") ~> negated ^^ (Expr.Unary("NOT", _))) | comparison

  private def comparison: Parser[Expr] =
    postfix ~ opt(
      (kw("IS") ~ kw("NOT") ~ kw("NULL") ^^^ (None, "IS NOT NULL")) |
      (kw("IS") ~ kw("NULL") ^^^ (None, "IS NULL")) |
      (("<>" | "!=" | "<=" | ">=" | "=" | "<" | ">" | kw("IN")) ~ postfix ^^ {
        case operator ~ right => (Some(right), operator.toUpperCase(java.util.Locale.ROOT))
      })
    ) ^^ {
      case left ~ Some((Some(right), op)) => Expr.Binary(left, op, right)
      case left ~ Some((None, op)) => Expr.Unary(op, left)
      case left ~ None => left
    }

  private def postfix: Parser[Expr] =
    atom ~ rep("." ~> name) ^^ { case base ~ names => names.foldLeft(base)(Expr.Property.apply) }

  private def atom: Parser[Expr] =
    (kw("EXISTS") ~> "{" ~> kw("MATCH") ~> paths ~ opt(kw("WHERE") ~> expr) <~ "}" ^^ {
      case patterns ~ where => Expr.Exists(patterns, where)
    }) |
    ("(" ~> expr <~ ")") |
    ("$" ~> name ^^ Expr.Parameter.apply) |
    (properties ^^ Expr.Record.apply) |
    ("[" ~> repsep(expr, ",") <~ "]" ^^ (items => Expr.Values(items.toVector))) |
    (kw("TRUE") ^^^ Expr.Literal(true, "true")) |
    (kw("FALSE") ^^^ Expr.Literal(false, "false")) |
    (kw("NULL") ^^^ Expr.Literal(null, "null")) |
    ("""-?[0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""".r ^^ { text =>
      val value: Any = if text.exists(c => c == '.' || c == 'e' || c == 'E') then text.toDouble else text.toLong
      Expr.Literal(value, text)
    }) |
    ("""'(?:[^'\\]|\\.)*'|"(?:[^"\\]|\\.)*"""".r ^^ (text => Expr.Literal(parseString(text), text))) |
    (name ~ ("(" ~> repsep("*" ^^^ Expr.Star | expr, ",") <~ ")") ^^ { case name ~ args =>
      Expr.Function(name.toLowerCase(java.util.Locale.ROOT), args.toVector)
    }) |
    (name ^^ Expr.Variable.apply)

  private def parseString(text: String): String =
    val result = new StringBuilder()
    var index = 1
    while index < text.length - 1 do
      val char = text.charAt(index)
      if char != '\\' then result.append(char)
      else
        index += 1
        text.charAt(index) match
          case 'n' => result.append('\n')
          case 'r' => result.append('\r')
          case 't' => result.append('\t')
          case 'b' => result.append('\b')
          case 'f' => result.append('\f')
          case 'u' =>
            require(index + 4 < text.length - 1, "invalid Unicode escape")
            result.append(Integer.parseInt(text.substring(index + 1, index + 5), 16).toChar)
            index += 4
          case value => result.append(value)
      index += 1
    result.toString
