package pandadb

import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import org.jline.reader.{EOFError, EndOfFileException, LineReader, LineReaderBuilder, ParsedLine, Parser, UserInterruptException}
import org.jline.reader.impl.DefaultParser
import org.jline.terminal.TerminalBuilder
import org.neo4j.driver.{AuthTokens, GraphDatabase, Result, Session}
import org.neo4j.driver.exceptions.Neo4jException
import scala.io.Source
import scala.jdk.CollectionConverters.*
import scala.util.Using

object Main:
  def main(args: Array[String]): Unit = args.toList match
    case "serve" :: path :: Nil => serve(Configuration.load(Path.of(path)))
    case "shell" :: rest =>
      val uri = rest.headOption.getOrElse(sys.env.getOrElse("PANDADB_URI", "bolt://127.0.0.1:7687"))
      try shell(uri, rest.drop(1))
      catch
        case ex: Neo4jException =>
          System.err.println(ex.getMessage)
          sys.exit(1)
    case _ =>
      System.err.println("Usage: pandadb serve CONFIG.yaml | pandadb shell [URI [CYPHER [NAME=VALUE ...]]]")
      sys.exit(2)

  private def serve(config: Configuration): Unit =
    val shutdown = new CountDownLatch(1)
    val finished = new CountDownLatch(1)
    val hook = new Thread(() => {
      shutdown.countDown()
      finished.await()
    }, "pandadb-shutdown")
    Runtime.getRuntime.addShutdownHook(hook)
    var model = Option.empty[OpenCvFaces]
    try
      model = config.face.map(new OpenCvFaces(_))
      Using.resource(new Storage(config.directory, config.maxBlobBytes)) { storage =>
        val query = new QueryEngine(new DerivedRelations(config.rules, model), config.blobSources)
        Using.resource(new BoltServer(config.bolt, storage, query)) { server =>
          val loopback = config.bolt.host.getHostAddress
          val host = if loopback.contains(":") then s"[$loopback]" else loopback
          println(s"PandaDB listening on bolt://$host:${server.port}")
          try shutdown.await()
          catch case _: InterruptedException => ()
        }
      }
    finally
      try model.foreach(_.close())
      finally
        finished.countDown()
        try Runtime.getRuntime.removeShutdownHook(hook)
        catch case _: IllegalStateException => ()

  private def shell(uri: String, command: List[String]): Unit =
    val auth = sys.env.get("PANDADB_USER") match
      case Some(user) => AuthTokens.basic(user, sys.env("PANDADB_PASSWORD"))
      case None => AuthTokens.none()
    Using.resource(GraphDatabase.driver(uri, auth)) { driver =>
      Using.resource(driver.session()) { session =>
        command match
          case query :: options =>
            val params = options.map { option =>
              option.split("=", 2) match
                case Array(name, value) => name -> value
                case _ => throw IllegalArgumentException("parameters use name=value")
            }.toMap[String, Object].asJava
            CypherScript.parse(query).atEnd.foreach(statement => printResult(session.run(statement, params)))
          case Nil if System.console() == null =>
            val script = Source.stdin.mkString
            CypherScript.parse(script).atEnd.foreach(statement => printResult(session.run(statement)))
          case Nil =>
            driver.verifyConnectivity()
            println(s"PandaDB Shell connected to $uri. End each Cypher statement with a semicolon. Use :quit to exit.")
            interactiveShell(session)
      }
    }

  private def interactiveShell(session: Session): Unit =
    val parser = new DefaultParser():
      override def parse(line: String, cursor: Int, context: Parser.ParseContext): ParsedLine =
        if context == Parser.ParseContext.ACCEPT_LINE && line.trim != ":quit" &&
            CypherScript.parse(line).remainder.nonEmpty then
          throw new EOFError(-1, -1, "Incomplete Cypher statement", ";")
        super.parse(line, cursor, context)

    Using.resource(TerminalBuilder.builder().system(true).build()) { terminal =>
      val reader = LineReaderBuilder.builder().terminal(terminal).parser(parser)
        .variable(LineReader.SECONDARY_PROMPT_PATTERN, "     ...> ")
        .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true).build()
      var running = true
      while running do
        try
          val script = reader.readLine("pandadb> ")
          if script.trim == ":quit" then running = false
          else
            CypherScript.parse(script).statements.foreach { statement =>
              printResult(session.run(statement), terminal.getWidth)
            }
        catch
          case _: UserInterruptException => ()
          case _: EndOfFileException => running = false
          case ex: Neo4jException => System.err.println(ex.getMessage)
    }

  private def printResult(result: Result, width: Int = ShellTable.defaultWidth): Unit =
    val columns = result.keys().asScala.toVector
    if columns.nonEmpty then
      val rows = result.list(record => record.values().asScala.iterator.map(ShellTable.formatValue).toVector)
      println(ShellTable.render(columns, rows.asScala.toVector, width))
    result.consume()
