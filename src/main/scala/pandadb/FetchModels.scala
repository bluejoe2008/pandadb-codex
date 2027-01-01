package pandadb

import java.io.OutputStream
import java.net.URI
import java.nio.file.{Files, Path}
import java.nio.file.StandardCopyOption.{ATOMIC_MOVE, REPLACE_EXISTING}
import java.security.{DigestInputStream, MessageDigest}
import java.util.HexFormat
import scala.util.Using

private[pandadb] object FetchModels:
  private val revision = "48b10fa505aeb51fbd127fc60a5c660040e823b7"
  private val base = s"https://media.githubusercontent.com/media/opencv/opencv_zoo/$revision/models"
  private val models = Vector(
    ("face_detection_yunet", "face_detection_yunet_2023mar.onnx",
      "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4"),
    ("face_recognition_sface", "face_recognition_sface_2021dec.onnx",
      "0ba9fbfa01b5270c96627c4ef784da859931e02f04419c829e83484087c34e79")
  )

  def run(directory: Path): Unit =
    Files.createDirectories(directory)
    for (model, filename, expected) <- models do
      val target = directory.resolve(filename)
      if Files.isRegularFile(target) && sha256(target) == expected then println(s"Verified $target")
      else
        val partial = Files.createTempFile(directory, s".$filename-", ".part")
        try
          val url = URI.create(s"$base/$model/$filename")
          ToolDownloads.read(url, 90000) { input =>
            Using.resource(Files.newOutputStream(partial))(input.transferTo)
          }
          require(sha256(partial) == expected, s"unexpected SHA-256 for $filename")
          Files.move(partial, target, ATOMIC_MOVE, REPLACE_EXISTING)
          println(s"Downloaded and verified $target")
        finally Files.deleteIfExists(partial)

  private def sha256(file: Path): String =
    val digest = MessageDigest.getInstance("SHA-256")
    Using.resource(new DigestInputStream(Files.newInputStream(file), digest)) { input =>
      input.transferTo(OutputStream.nullOutputStream())
    }
    HexFormat.of().formatHex(digest.digest())
