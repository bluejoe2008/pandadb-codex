package pandadb

import java.awt.{Graphics2D, RenderingHints}
import java.awt.image.BufferedImage
import java.io.{ByteArrayInputStream, IOException}
import java.net.URI
import java.nio.file.{Files, Path}
import java.util.UUID
import javax.imageio.ImageIO
import org.neo4j.driver.{AuthToken, GraphDatabase, Session}
import scala.jdk.CollectionConverters.*
import scala.util.Using

private[pandadb] object VerifyMeeting:
  private val astronaut = URI.create(
    "https://raw.githubusercontent.com/scikit-image/scikit-image/v0.24.0/skimage/data/astronaut.png")
  private val hopper = URI.create(
    "https://raw.githubusercontent.com/matplotlib/matplotlib/v3.10.0/lib/matplotlib/mpl-data/sample_data/grace_hopper.jpg")
  private val imageSize = 320
  private val maxFixtureBytes = 4 * 1024 * 1024
  private val batchSize = 100
  private val memberLimit = 30

  def run(uri: String, auth: AuthToken, size: Int, imports: Path): Unit =
    require(size >= 2, "--size must be at least 2")
    Files.createDirectories(imports)
    val directory = Files.createTempDirectory(imports, "meeting-")
    Using.Manager { use =>
      use(new AutoCloseable:
        override def close(): Unit =
          Using.resource(Files.list(directory))(_.iterator().asScala.foreach(Files.delete))
          Files.delete(directory)
      )
      val driver = use(GraphDatabase.driver(uri, auth))
      driver.verifyConnectivity()
      val session = use(driver.session())
      val left = loadImage(astronaut)
      val right = loadImage(hopper)
      val montage = canvas(imageSize * 2) { graphics =>
        graphics.drawImage(left, 0, 0, null)
        graphics.drawImage(right, imageSize, 0, null)
      }
      def jpeg(name: String, image: BufferedImage): String =
        val file = directory.resolve(name)
        require(ImageIO.write(image, "JPEG", file.toFile), "JPEG encoding failed")
        imports.relativize(file).iterator().asScala.mkString("/")

      val portrait = jpeg("portrait.jpg", left)
      val other = jpeg("other.jpg", right)
      val group = jpeg("meeting.jpg", montage)

      val runId = UUID.randomUUID().toString
      use(new AutoCloseable:
        override def close(): Unit =
          session.run("MATCH (n {run:$run}) DETACH DELETE n", Map[String, Object]("run" -> runId).asJava).consume()
      )
      verify(session, runId, size, portrait, other, group)
    }.get

  private def loadImage(url: URI): BufferedImage =
    val bytes = ToolDownloads.read(url, 30000)(_.readNBytes(maxFixtureBytes + 1))
    require(bytes.length <= maxFixtureBytes, s"image exceeds 4 MiB: $url")
    val original = try ImageIO.read(new ByteArrayInputStream(bytes))
    catch case error: IOException => throw IOException(s"cannot decode $url: ${error.getMessage}", error)
    require(original != null, s"cannot decode $url")
    canvas(imageSize) { graphics =>
      graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
      graphics.drawImage(original, 0, 0, imageSize, imageSize, null)
    }

  private def canvas(width: Int)(draw: Graphics2D => Unit): BufferedImage =
    val image = new BufferedImage(width, imageSize, BufferedImage.TYPE_INT_RGB)
    val graphics = image.createGraphics()
    try draw(graphics)
    finally graphics.dispose()
    image

  private def verify(session: Session, runId: String, size: Int, portrait: String, other: String, group: String): Unit =
    def recordId(index: Int): String = s"$runId:$index"

    def insert(query: String, firstImage: String): Unit =
      Iterator.range(0, size).grouped(batchSize).foreach { indexes =>
        val rows = indexes.map { index =>
          Map("id" -> recordId(index), "file" -> (if index == 0 then firstImage else other)).asJava
        }.asJava
        session.run(query, Map[String, Object]("rows" -> rows, "run" -> runId).asJava).consume()
      }

    val start = System.nanoTime()
    insert("UNWIND $rows AS row CREATE (:Person {id:row.id, portrait:BLOB.load(row.file), run:$run})", portrait)
    insert("UNWIND $rows AS row CREATE (:Event {id:row.id, image:BLOB.load(row.file), run:$run})", group)

    val members = (0 until math.min(memberLimit, size)).map(recordId).toVector
    session.run(
      """CREATE (o:Organization {id:$run, run:$run})
        |WITH o
        |UNWIND $members AS member
        |MATCH (p:Person {id:member})
        |CREATE (p)-[:WORKS_AT]->(o)""".stripMargin,
      Map[String, Object]("run" -> runId, "members" -> members.asJava).asJava
    ).consume()

    val loaded = System.nanoTime()
    val matches = session.run(
      """MATCH (:Event {id:$id})-[:CONTAINS]->(p:Person)-[:WORKS_AT]->(:Organization {id:$office})
        |RETURN DISTINCT p.id AS person""".stripMargin,
      Map[String, Object]("id" -> recordId(0), "office" -> runId).asJava
    ).list(_.get("person").asString()).asScala.toSet
    val matched = System.nanoTime()

    require(matches == members.toSet, s"expected all ${members.size} scoped matches, got ${matches.size}")
    def appears(event: Int): Boolean =
      session.run(
        """MATCH (a:Event {id:$event}), (p:Person {id:$person})
          |RETURN EXISTS { MATCH (a)-[:CONTAINS]->(p) } AS appears""".stripMargin,
        Map[String, Object]("event" -> recordId(event), "person" -> recordId(0)).asJava
      ).single().get("appears").asBoolean()
    require(appears(0), "the first portrait should appear in the group photo")
    require(!appears(1), "the first portrait should not match the other person's photo")

    def seconds(nanos: Long): Double = nanos / 1e9
    println(s"$size people + $size events; ${matches.size} scoped matches")
    println(f"Load: ${seconds(loaded - start)}%.3fs; first scoped query: ${seconds(matched - loaded)}%.3fs")
    println(f"From initial insert through first result: ${seconds(matched - start)}%.3fs")
    println("Positive and negative queries passed")
