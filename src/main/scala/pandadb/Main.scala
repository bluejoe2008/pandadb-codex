package pandadb

import java.nio.file.{Files, Path}
import java.util.concurrent.CountDownLatch
import org.neo4j.driver.{AuthTokens, GraphDatabase}
import scala.jdk.CollectionConverters.*
import scala.util.Using

object Main:
  def main(args: Array[String]): Unit = args.toList match
    case "serve" :: path :: Nil => serve(Configuration.load(Path.of(path)))
    case "shell" :: uri :: query :: rest => shell(uri, query, rest)
    case _ =>
      System.err.println("Usage: pandadb serve CONFIG.yaml | pandadb shell URI CYPHER [NAME=VALUE | NAME=@FILE]")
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
        val query = new QueryEngine(new DerivedRelations(config.rules, model))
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

  private def shell(uri: String, query: String, options: List[String]): Unit =
    val params = options.map { option =>
      option.split("=", 2) match
        case Array(name, value) if value.startsWith("@") =>
          val path = Path.of(value.drop(1))
          val mime = Option(Files.probeContentType(path)).getOrElse("application/octet-stream")
          val blob = Map("$type" -> "BLOB", "content" -> Files.readAllBytes(path), "mimeType" -> mime)
          name -> blob.asJava
        case Array(name, value) => name -> value
        case _ => throw IllegalArgumentException("parameters use name=value or name=@file")
    }.toMap[String, Object].asJava
    val auth = sys.env.get("PANDADB_USER") match
      case Some(user) => AuthTokens.basic(user, sys.env("PANDADB_PASSWORD"))
      case None => AuthTokens.none()
    Using.resource(GraphDatabase.driver(uri, auth)) { driver =>
      Using.resource(driver.session()) { session =>
        val result = session.run(query, params)
        val columns = result.keys().asScala
        if columns.nonEmpty then println(columns.mkString("\t"))
        while result.hasNext do println(result.next().values().asScala.mkString("\t"))
        result.consume()
      }
    }
