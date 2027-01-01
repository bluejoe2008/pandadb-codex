package pandadb

import scala.util.matching.Regex
import scala.util.parsing.combinator.RegexParsers

private[pandadb] object Cypher extends RegexParsers:
  override val whiteSpace: Regex = """(?s)(?:\s+|//[^\r\n]*|/\*.*?\*/)+""".r

  enum Direction:
    case Out, In, Either

  final case class NodePattern(variable: Option[String], labels: Vector[String], properties: Map[String, Expr], hasMap: Boolean = false)
  final case class Bounds(min: Int, max: Option[Int])
  final case class EdgePattern(variable: Option[String], kind: Option[String], properties: Map[String, Expr],
      bounds: Option[Bounds] = None, alternatives: Vector[String] = Vector.empty)
  final case class Path(first: NodePattern, tail: Vector[(Direction, EdgePattern, NodePattern)], variable: Option[String] = None)
  final case class Item(expression: Expr, alias: Option[String], source: Option[String] = None):
    def name: String = alias.getOrElse(source.getOrElse(expression.display))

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
    case Constructor(typeName: String, method: String, args: Vector[Expr])
    case Quantifier(kind: String, variable: String, list: Expr, predicate: Expr)
    case Comprehension(variable: String, list: Expr, predicate: Option[Expr], mapping: Option[Expr])
    case Index(base: Expr, key: Expr)
    case Slice(base: Expr, start: Option[Expr], end: Option[Expr])
    case Case(input: Option[Expr], alternatives: Vector[(Expr, Expr)], default: Option[Expr])
    case CompareChain(first: Expr, rest: Vector[(String, Expr)])
    case Distinct(value: Expr)
    case HasLabels(base: Expr, labels: Vector[String])
    case PatternPredicate(path: Path)
    case PatternList(path: Path, condition: Option[Expr], mapping: Expr)
    case Subquery(statement: Statement)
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
      case Constructor(typeName, method, args) => args.map(_.display).mkString(s"$typeName.$method(", ", ", ")")
      case Quantifier(kind, variable, list, predicate) => s"$kind($variable IN ${list.display} WHERE ${predicate.display})"
      case Comprehension(variable, list, predicate, mapping) =>
        s"[$variable IN ${list.display}${predicate.fold("")(p => s" WHERE ${p.display}")}${mapping.fold("")(m => s" | ${m.display}")}]"
      case Index(base, key) => s"${base.display}[${key.display}]"
      case Slice(base, start, end) => s"${base.display}[${start.fold("")(_.display)}..${end.fold("")(_.display)}]"
      case Case(input, alternatives, default) =>
        "CASE" + input.fold("")(e => s" ${e.display}") +
          alternatives.map((condition, value) => s" WHEN ${condition.display} THEN ${value.display}").mkString +
          default.fold("")(e => s" ELSE ${e.display}") + " END"
      case CompareChain(first, rest) => first.display + rest.map((op, e) => s" $op ${e.display}").mkString
      case Distinct(value) => s"DISTINCT ${value.display}"
      case HasLabels(base, labels) => base.display + labels.mkString(":", ":", "")
      case Record(items) => items.iterator.map((name, value) => s"$name: ${value.display}").mkString("{", ", ", "}")
      case Values(items) => items.map(_.display).mkString("[", ", ", "]")
      case PatternPredicate(_) => "(…)--(…)"
      case PatternList(_, _, _) => "[pattern | …]"
      case Subquery(_) => "EXISTS { … }"
      case Exists(_, _) => "EXISTS { … }"
      case Star => "*"

    def mapChildren(f: Expr => Expr): Expr = this match
      case Property(base, name) => Property(f(base), name)
      case Record(items) => Record(items.view.mapValues(f).toMap)
      case Values(items) => Values(items.map(f))
      case Unary(op, inner) => Unary(op, f(inner))
      case Binary(left, op, right) => Binary(f(left), op, f(right))
      case Function(name, args) => Function(name, args.map(f))
      case Constructor(name, method, args) => Constructor(name, method, args.map(f))
      case Quantifier(kind, variable, list, predicate) => Quantifier(kind, variable, f(list), f(predicate))
      case Comprehension(variable, list, predicate, mapping) =>
        Comprehension(variable, f(list), predicate.map(f), mapping.map(f))
      case Index(base, key) => Index(f(base), f(key))
      case Slice(base, start, end) => Slice(f(base), start.map(f), end.map(f))
      case Case(input, alternatives, default) => Case(input.map(f), alternatives.map((a, b) => f(a) -> f(b)), default.map(f))
      case CompareChain(first, rest) => CompareChain(f(first), rest.map((op, e) => op -> f(e)))
      case Distinct(value) => Distinct(f(value))
      case HasLabels(base, labels) => HasLabels(f(base), labels)
      case _ => this

    def children: Vector[Expr] =
      val values = Vector.newBuilder[Expr]
      mapChildren { child => values += child; child }
      values.result()

  enum Update:
    case Property(name: String, value: Expr)
    case Properties(value: Expr, merge: Boolean)
    case Labels(names: Vector[String], remove: Boolean)

  enum Clause:
    case Call(name: String, args: Option[Vector[Expr]], outputs: Option[Vector[(String, String)]])
    case Match(paths: Vector[Path], where: Option[Expr], optional: Boolean)
    case Create(paths: Vector[Path])
    case Merge(path: Path, onCreate: Vector[(String, Update)], onMatch: Vector[(String, Update)])
    case SetProperties(items: Vector[(String, Update)])
    case Delete(items: Vector[Expr], detach: Boolean)
    case Unwind(value: Expr, variable: String)
    case With(projection: Projection, where: Option[Expr])
    case Return(projection: Projection)

  final case class Projection(
      items: Vector[Item], distinct: Boolean, order: Vector[(Expr, Boolean)], limit: Option[Expr], skip: Option[Expr] = None
  )
  final case class Statement(clauses: Vector[Clause], explain: Boolean, unions: Vector[Statement] = Vector.empty, unionAll: Boolean = false):
    def writes: Boolean = !explain && (unions.exists(_.writes) || clauses.exists {
      case Clause.Create(_) | Clause.Merge(_, _, _) | Clause.SetProperties(_) | Clause.Delete(_, _) => true
      case _ => false
    })

  def parseStatement(text: String): Statement =
    parseAll(statement, text) match
      case Success(result, _) => result
      case ex: NoSuccess =>
        throw CypherFailure("SyntaxError", "compile time", "UnexpectedSyntax",
          s"Cypher syntax at ${ex.next.pos.line}:${ex.next.pos.column}: ${ex.msg}")

  private def kw(text: String): Parser[String] = (s"(?i)$text(?![A-Za-z_0-9])").r
  private def name: Parser[String] =
    """[A-Za-z_][A-Za-z_0-9]*""".r | """`(?:[^`\r\n]|``)+`""".r ^^ (s => s.drop(1).dropRight(1).replace("``", "`"))

  private def statement: Parser[Statement] =
    opt(kw("EXPLAIN")) ~ branch ~ rep((kw("UNION") ~> opt(kw("ALL"))) ~ branch) <~ opt(";") ^^ {
      case explain ~ first ~ rest =>
        val modes = rest.map(_._1.isDefined).distinct
        if modes.size > 1 then throw CypherFailure("SyntaxError", "compile time", "InvalidClauseComposition",
          "UNION and UNION ALL cannot be mixed")
        first.copy(explain = explain.isDefined, unions = rest.map(_._2).toVector, unionAll = modes.contains(true))
    }

  private def branch: Parser[Statement] = rep1(clause) ^^ { clauses =>
    require(!clauses.init.exists(_.isInstanceOf[Clause.Return]), "RETURN must be the final clause")
    Statement(clauses.toVector, false)
  }

  private def clause: Parser[Clause] =
    callClause | matchClause | createClause | mergeClause | setClause | removeClause | deleteClause | unwindClause | withClause | returnClause

  private def callClause: Parser[Clause] =
    val field = name ~ opt(kw("AS") ~> name) ^^ { case key ~ alias => key -> alias.getOrElse(key) }
    (kw("CALL") ~> rep1sep(name, ".")) ~ opt("(" ~> repsep(expr, ",") <~ ")") ~
      opt(kw("YIELD") ~> ("*" ^^^ Vector.empty[(String, String)] | rep1sep(field, ",") ^^ (_.toVector))) ^^ {
        case parts ~ args ~ outputs => Clause.Call(parts.mkString("."), args.map(_.toVector), outputs)
      }

  private def matchClause: Parser[Clause] =
    opt(kw("OPTIONAL")) ~ (kw("MATCH") ~> paths) ~ opt(kw("WHERE") ~> expr) ^^ {
      case optional ~ patterns ~ where => Clause.Match(patterns, where, optional.isDefined)
    }

  private def createClause: Parser[Clause] = kw("CREATE") ~> paths ^^ Clause.Create.apply

  private def mergeClause: Parser[Clause] =
    (kw("MERGE") ~> path) ~ rep((kw("ON") ~> (kw("CREATE") | kw("MATCH"))) ~ setClause) ^^ {
      case pattern ~ actions =>
        def updates(kind: String) = actions.collect {
          case event ~ Clause.SetProperties(items) if event.equalsIgnoreCase(kind) => items
        }.flatten.toVector
        Clause.Merge(pattern, updates("CREATE"), updates("MATCH"))
    }

  private def setClause: Parser[Clause] =
    kw("SET") ~> rep1sep(updateTarget ~ (
      (("." ~> name) ~ ("=" ~> expr) ^^ { case key ~ value => Update.Property(key, value) }) |
      (("+=" | "=") ~ expr ^^ { case op ~ value => Update.Properties(value, op == "+=") }) |
      (rep1(":" ~> name) ^^ (labels => Update.Labels(labels.toVector, false)))
    ), ",") ^^ (items => Clause.SetProperties(items.map(item => item._1 -> item._2).toVector))

  private def updateTarget: Parser[String] = name | ("(" ~> name <~ ")")

  private def removeClause: Parser[Clause] =
    kw("REMOVE") ~> rep1sep(updateTarget ~ (
      ("." ~> name ^^ (key => Update.Property(key, Expr.Literal(null, "null")))) |
      (rep1(":" ~> name) ^^ (labels => Update.Labels(labels.toVector, true)))
    ), ",") ^^ (items => Clause.SetProperties(items.map(item => item._1 -> item._2).toVector))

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
      opt(kw("SKIP") ~> expr) ~ opt(kw("LIMIT") ~> expr) ^^ { case distinct ~ items ~ order ~ skip ~ limit =>
        Projection(items.toVector, distinct.isDefined, order.toVector.flatten, limit, skip)
      }

  private def item: Parser[Item] =
    sourced("*" ^^^ Expr.Star | expr) ~ opt(kw("AS") ~> name) ^^ { case (expression, text) ~ alias =>
      val source = expression match
        case Expr.Variable(variable) => variable
        case _ => text
      Item(expression, alias, Some(source))
    }

  private def sourced(parser: Parser[Expr]): Parser[(Expr, String)] = Parser { input =>
    val start = handleWhiteSpace(input.source, input.offset)
    parser(input).map(result => (result, "")) match
      case Success((result, _), next) =>
        Success((result, input.source.subSequence(start, next.offset).toString.trim), next)
      case failure: NoSuccess => failure
  }

  private def sortItem: Parser[(Expr, Boolean)] =
    expr ~ opt(kw("DESCENDING") | kw("DESC") | kw("ASCENDING") | kw("ASC")) ^^ {
      case e ~ order => e -> order.exists(_.toUpperCase(java.util.Locale.ROOT).startsWith("DESC"))
    }

  private def paths: Parser[Vector[Path]] = rep1sep(path, ",") ^^ (_.toVector)

  private def path: Parser[Path] =
    opt(name <~ "=") ~ nodePattern ~ rep(edgePattern ~ nodePattern) ^^ { case variable ~ first ~ tail =>
      Path(first, tail.map { case link ~ node => (link._1, link._2, node) }.toVector, variable)
    }

  private def patternProperties: Parser[Map[String, Expr]] =
    properties | ("$" ^^ (_ => throw CypherFailure("SyntaxError", "compile time", "InvalidParameterUse",
      "use parameters for individual properties inside a pattern")))

  private def nodePattern: Parser[NodePattern] =
    "(" ~> opt(name) ~ rep(":" ~> name) ~ opt(patternProperties) <~ ")" ^^ { case variable ~ labels ~ props =>
      NodePattern(variable, labels.toVector, props.getOrElse(Map.empty), props.isDefined)
    }

  private def edgePattern: Parser[(Direction, EdgePattern)] =
    (("<-" ~> optionalEdge <~ "->") ^^ (Direction.Either -> _)) |
    (("<-" ~> optionalEdge <~ "-") ^^ (Direction.In -> _)) |
    (("-" ~> optionalEdge) ~ ("->" ^^^ Direction.Out | "-" ^^^ Direction.Either) ^^ {
      case edge ~ direction => direction -> edge
    })

  private def optionalEdge: Parser[EdgePattern] =
    opt("[" ~> opt(name) ~ opt(":" ~> rep1sep(name, "|" ~ opt(":"))) ~ opt(bounds) ~ opt(patternProperties) <~ "]") ^^ {
      case Some(variable ~ types ~ range ~ props) =>
        val kinds = types.toVector.flatten.distinct
        EdgePattern(variable, kinds.headOption, props.getOrElse(Map.empty), range, kinds.drop(1))
      case None => EdgePattern(None, None, Map.empty)
    }

  private def bounds: Parser[Bounds] =
    def invalid: Nothing = throw CypherFailure("SyntaxError", "compile time", "InvalidRelationshipPattern",
      "expected * followed by nonnegative relationship bounds")
    val number = "-?[0-9]+".r ^^ (s => s.toIntOption.filter(_ >= 0).getOrElse(invalid))
    (".." ^^ (_ => invalid)) | ("*" ~> opt(number) ~ opt(".." ~> opt(number)) ^^ {
      case lower ~ Some(upper) => Bounds(lower.getOrElse(1), upper)
      case exact ~ None => Bounds(exact.getOrElse(1), exact)
    })

  private def properties: Parser[Map[String, Expr]] =
    "{" ~> repsep((name | "``" ^^^ "") ~ (":" ~> expr), ",") <~ "}" ^^ { items =>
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

  private def or: Parser[Expr] = binary(xor, kw("OR"))
  private def xor: Parser[Expr] = binary(and, kw("XOR"))
  private def and: Parser[Expr] = binary(negated, kw("AND"))
  private def negated: Parser[Expr] =
    (kw("NOT") ~> negated ^^ (Expr.Unary("NOT", _))) | comparison

  private def comparison: Parser[Expr] =
    valuePredicate ~ rep(("<>" | "!=" | "<=" | ">=" | "=" | "<" | ">") ~ valuePredicate) ^^ {
      case first ~ Nil => first
      case first ~ List(op ~ right) => Expr.Binary(first, op, right)
      case first ~ rest => Expr.CompareChain(first, rest.map { case op ~ right => op -> right }.toVector)
    }

  private def valuePredicate: Parser[Expr] =
    additive ~ rep(
      (kw("IS") ~ kw("NOT") ~ kw("NULL") ^^^ (None, "IS NOT NULL")) |
      (kw("IS") ~ kw("NULL") ^^^ (None, "IS NULL")) |
      (("=~" | kw("IN") |
        kw("STARTS") ~ kw("WITH") ^^^ "STARTS WITH" |
        kw("ENDS") ~ kw("WITH") ^^^ "ENDS WITH" | kw("CONTAINS")) ~ additive ^^ {
        case operator ~ right => (Some(right), operator.toUpperCase(java.util.Locale.ROOT))
      })
    ) ^^ {
      case first ~ rest => rest.foldLeft(first) {
        case (left, (Some(right), op)) => Expr.Binary(left, op, right)
        case (left, (None, op)) => Expr.Unary(op, left)
      }
    }

  private def additive: Parser[Expr] = binary(multiplicative, "+" | "-" | ("[−–—]".r ^^ (_ =>
    throw CypherFailure("SyntaxError", "compile time", "InvalidUnicodeCharacter", "use ASCII minus for subtraction"))))
  private def multiplicative: Parser[Expr] = binary(power, "*" | "/" | "%")
  private def power: Parser[Expr] = binary(signed, "^")
  private def signed: Parser[Expr] = postfix | (("+" | "-") ~ signed ^^ { case op ~ value => Expr.Unary(op, value) })

  private def postfix: Parser[Expr] =
    atom ~ rep(
      ("." ~> name ^^ (key => (base: Expr) => Expr.Property(base, key))) |
      (rep1(":" ~> name) ^^ (labels => (base: Expr) => Expr.HasLabels(base, labels.toVector))) |
      ("[" ~> opt(expr) ~ (".." ~> opt(expr)) <~ "]" ^^ {
        case start ~ end => (base: Expr) => Expr.Slice(base, start, end)
      }) |
      ("[" ~> expr <~ "]" ^^ (key => (base: Expr) => Expr.Index(base, key)))
    ) ^^ { case base ~ operations => operations.foldLeft(base)((value, operation) => operation(value)) }

  private def quantifier: Parser[Expr] =
    (kw("ALL") | kw("ANY") | kw("NONE") | kw("SINGLE")) ~
      ("(" ~> name) ~ (kw("IN") ~> expr) ~ (kw("WHERE") ~> expr <~ ")") ^^ {
        case kind ~ variable ~ list ~ predicate =>
          Expr.Quantifier(kind.toLowerCase(java.util.Locale.ROOT), variable, list, predicate)
      }

  private def comprehension: Parser[Expr] =
    ("[" ~> name) ~ (kw("IN") ~> expr) ~ opt(kw("WHERE") ~> expr) ~ opt("|" ~> expr) <~ "]" ^^ {
      case variable ~ list ~ predicate ~ mapping => Expr.Comprehension(variable, list, predicate, mapping)
    }

  private def caseExpression: Parser[Expr] =
    (kw("CASE") ~> opt(not(kw("WHEN")) ~> expr)) ~
      rep1((kw("WHEN") ~> expr) ~ (kw("THEN") ~> expr)) ~ opt(kw("ELSE") ~> expr) <~ kw("END") ^^ {
        case input ~ alternatives ~ default =>
          Expr.Case(input, alternatives.map { case condition ~ value => condition -> value }.toVector, default)
      }

  private def atom: Parser[Expr] =
    quantifier | comprehension | caseExpression |
    (("[" ~> path) ~ opt(kw("WHERE") ~> expr) ~ ("|" ~> expr <~ "]") ^^ {
      case pattern ~ condition ~ mapping => Expr.PatternList(pattern, condition, mapping)
    }) |
    (guard("(") ~> path.filter(_.tail.nonEmpty) ^^ Expr.PatternPredicate.apply) |
    (kw("EXISTS") ~> "{" ~> opt(kw("MATCH")) ~> paths ~ opt(kw("WHERE") ~> expr) <~ "}" ^^ {
      case patterns ~ where => Expr.Exists(patterns, where)
    }) |
    (kw("EXISTS") ~> "{" ~> branch <~ "}" ^^ Expr.Subquery.apply) |
    ("(" ~> expr <~ ")") |
    ("$" ~> (name | "[0-9]+".r) ^^ Expr.Parameter.apply) |
    (properties ^^ Expr.Record.apply) |
    ("[" ~> repsep(expr, ",") <~ "]" ^^ (items => Expr.Values(items.toVector))) |
    (kw("TRUE") ^^^ Expr.Literal(true, "true")) |
    (kw("FALSE") ^^^ Expr.Literal(false, "false")) |
    (kw("NULL") ^^^ Expr.Literal(null, "null")) |
    ("""-?0[xX][0-9a-fA-F]+(?!\w)|-?0[oO][0-7]+(?!\w)""".r ^^ { text =>
      val unsigned = text.stripPrefix("-")
      val radix = if unsigned.charAt(1).toLower == 'x' then 16 else 8
      val number = BigInt(unsigned.drop(2), radix) * (if text.startsWith("-") then -1 else 1)
      if !number.isValidLong then throw CypherFailure("SyntaxError", "compile time", "IntegerOverflow", "integer literal is out of range")
      Expr.Literal(number.toLong, text)
    }) |
    ("""-?[0-9]+[A-DF-Za-df-z_]\w*""".r ^^ (_ =>
      throw CypherFailure("SyntaxError", "compile time", "InvalidNumberLiteral", "invalid numeric literal"))) |
    ("""-?(?:[0-9]+(?:\.[0-9]+)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?""".r ^^ { text =>
      val value: Any = if text.exists(c => c == '.' || c == 'e' || c == 'E') then text.toDouble
        else text.toLongOption.getOrElse(throw CypherFailure("SyntaxError", "compile time", "IntegerOverflow", "integer literal is out of range"))
      if value.isInstanceOf[Double] && value.asInstanceOf[Double].isInfinite then
        throw CypherFailure("SyntaxError", "compile time", "FloatingPointOverflow", "floating point literal is out of range")
      Expr.Literal(value, text)
    }) |
    ("""'(?:[^'\\]|\\.)*+'|"(?:[^"\\]|\\.)*+"""".r ^^ (text => Expr.Literal(parseString(text), text))) |
    (name ~ opt("." ~> name) ~ ("(" ~> repsep(
      (kw("DISTINCT") ~> expr ^^ Expr.Distinct.apply) | "*" ^^^ Expr.Star | expr, ",") <~ ")") ^^ {
      case typeName ~ Some(method) ~ args => Expr.Constructor(typeName, method, args.toVector)
      case name ~ None ~ args => Expr.Function(name.toLowerCase(java.util.Locale.ROOT), args.toVector)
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
            if index + 4 >= text.length - 1 || !text.substring(index + 1, index + 5).forall(c => Character.digit(c, 16) >= 0) then
              throw CypherFailure("SyntaxError", "compile time", "InvalidUnicodeLiteral", "invalid Unicode escape")
            result.append(Integer.parseInt(text.substring(index + 1, index + 5), 16).toChar)
            index += 4
          case value => result.append(value)
      index += 1
    result.toString
