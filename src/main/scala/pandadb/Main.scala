package pandadb

import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import org.jline.reader.{EOFError, EndOfFileException, LineReader, LineReaderBuilder, ParsedLine, Parser, UserInterruptException}
import org.jline.reader.impl.DefaultParser
import org.jline.terminal.TerminalBuilder
import org.neo4j.driver.{AuthToken, AuthTokens, GraphDatabase, Result, Session}
import org.neo4j.driver.exceptions.Neo4jException
import scala.io.Source
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

object Main:
  def main(args: Array[String]): Unit = args.toList match
    case "serve" :: path :: Nil => serve(Configuration.load(Path.of(path)))
    case "fetch-models" :: rest =>
      runTool(rest, "fetch-models [--directory DIR]", Set("--directory")) { options =>
        FetchModels.run(Path.of(options.getOrElse("--directory", "models")))
      }
    case "verify-meeting" :: rest =>
      runTool(rest, "verify-meeting [--uri URI] [--size N] [--imports DIR]", Set("--uri", "--size", "--imports")) { options =>
        val uri = options.getOrElse("--uri", "bolt://127.0.0.1:7687")
        val size = options.getOrElse("--size", "1000").toIntOption.getOrElse(
          throw IllegalArgumentException("--size must be an integer"))
        VerifyMeeting.run(uri, clientAuth(), size, Path.of(options.getOrElse("--imports", "blob-import")))
      }
    case "plugins" :: rest =>
      try managePlugins(rest)
      catch
        case NonFatal(error) =>
          System.err.println(s"Plugin command failed: ${error.getMessage}")
          sys.exit(1)
    case "browser" :: rest if rest.size <= 1 =>
      val port = rest.headOption.fold(8891)(_.toInt)
      val uri = sys.env.getOrElse("PANDADB_URI", "bolt://127.0.0.1:7687")
      try BrowserServer.run(uri, clientAuth(), port)
      catch
        case ex: Neo4jException =>
          System.err.println(ex.getMessage)
          sys.exit(1)
    case "shell" :: rest =>
      val uri = rest.headOption.getOrElse(sys.env.getOrElse("PANDADB_URI", "bolt://127.0.0.1:7687"))
      try shell(uri, rest.drop(1))
      catch
        case ex: Neo4jException =>
          System.err.println(ex.getMessage)
          sys.exit(1)
    case _ =>
      System.err.println("Usage: pandadb serve CONFIG.yaml | pandadb shell [URI [CYPHER [NAME=VALUE ...]]] | pandadb browser [PORT] | pandadb plugins COMMAND | pandadb fetch-models | pandadb verify-meeting")
      sys.exit(2)

  private def runTool(args: List[String], invocation: String, allowed: Set[String])(
      run: Map[String, String] => Unit
  ): Unit =
    val usage = s"Usage: pandadb $invocation"
    def parse(rest: List[String], options: Map[String, String]): Map[String, String] = rest match
      case Nil => options
      case head :: tail =>
        head.split("=", 2) match
          case Array(key, value) if allowed(key) && value.nonEmpty => parse(tail, options.updated(key, value))
          case Array(key) if allowed(key) => tail match
            case value :: remaining if value.nonEmpty && !value.startsWith("--") =>
              parse(remaining, options.updated(key, value))
            case _ => throw IllegalArgumentException(s"missing value for $key")
          case _ => throw IllegalArgumentException(s"unknown or invalid option $head")

    if args.contains("--help") || args.contains("-h") then println(usage)
    else
      val options = try parse(args, Map.empty)
      catch
        case error: IllegalArgumentException =>
          System.err.println(error.getMessage)
          System.err.println(usage)
          sys.exit(2)
      try run(options)
      catch
        case NonFatal(error) =>
          System.err.println(error.getMessage)
          sys.exit(1)

  private def managePlugins(args: List[String]): Unit =
    def packages(config: String): PluginPackages =
      new PluginPackages(Configuration.localPluginsDirectory(Path.of(config)))

    args match
      case "list" :: config :: Nil =>
        val installed = packages(config).list()
        if installed.isEmpty then println("No plugin packages installed.")
        else
          println("ID\tVERSION\tPROVIDER")
          installed.foreach(plugin => println(s"${plugin.id}\t${plugin.version}\t${plugin.provider}"))
      case "install" :: config :: source :: Nil =>
        val plugin = packages(config).install(source)
        println(s"Installed ${plugin.id} ${plugin.version}")
      case "uninstall" :: config :: id :: Nil =>
        packages(config).uninstall(id)
        println(s"Uninstalled $id")
      case _ =>
        System.err.println("Usage: pandadb plugins list CONFIG.yaml | install CONFIG.yaml ZIP_OR_URL | uninstall CONFIG.yaml ID")
        sys.exit(2)

  private def serve(config: Configuration): Unit =
    val shutdown = new CountDownLatch(1)
    val finished = new CountDownLatch(1)
    val hook = new Thread(() => {
      shutdown.countDown()
      finished.await()
    }, "pandadb-shutdown")
    Runtime.getRuntime.addShutdownHook(hook)
    try Using.resource(Plugins.load(config.plugins)) { plugins =>
        Using.resource(new Storage(config.directory, config.maxBlobBytes, config.indexedProperties)) { storage =>
          val relations = new DerivedRelations(config.rules, plugins, config.extracted)
          val query = new QueryEngine(relations, config.blobSources, plugins)
          Using.Manager { use =>
            val server = use(new BoltServer(config.bolt, storage, query))
            val loopback = config.bolt.host.getHostAddress
            val host = if loopback.contains(":") then s"[$loopback]" else loopback
            val uri = s"bolt://$host:${server.port}"
            println(s"PandaDB listening on $uri")
            val web = config.browser
            if web.enabled then
              val credentials = config.bolt.user.zip(config.bolt.password)
              val auth = credentials.fold[AuthToken](AuthTokens.none()) { (name, password) =>
                AuthTokens.basic(name, password)
              }
              val driver = use(BrowserServer.connect(uri, auth))
              driver.verifyConnectivity()
              val browser = use(new BrowserServer(driver, web.port, web.host, credentials,
                web.readOnly, Some(BrowserServer.capabilities(relations, plugins, web.readOnly)), plugins.previewImages))
              val bind = web.host.fold("*")(_.getHostAddress)
              println(s"PandaDB Browser: ${browser.origin}/ (bind $bind, port ${browser.listeningPort})")
            try shutdown.await()
            catch case _: InterruptedException => ()
          }.get
        }
    }
    finally
      finished.countDown()
      try Runtime.getRuntime.removeShutdownHook(hook)
      catch case _: IllegalStateException => ()

  private def clientAuth(): AuthToken =
    sys.env.get("PANDADB_USER") match
      case Some(user) => AuthTokens.basic(user, sys.env("PANDADB_PASSWORD"))
      case None => AuthTokens.none()

  private def shell(uri: String, command: List[String]): Unit =
    Using.resource(GraphDatabase.driver(uri, clientAuth())) { driver =>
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
