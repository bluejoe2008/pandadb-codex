package pandadb

import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File.pathSeparator
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.zip.{ZipEntry, ZipOutputStream}
import javax.tools.ToolProvider
import pandadb.spi.PluginProvider
import scala.jdk.CollectionConverters.*
import scala.util.Using

// Simulate a distribution without the optional external Python and ONNX dependencies.
private[pandadb] object TestPluginClasspath extends ClassLoader(classOf[PluginProvider].getClassLoader):
  override def getResources(name: String): java.util.Enumeration[java.net.URL] =
    val resources = super.getResources(name)
    if name != "META-INF/services/pandadb.spi.PluginProvider" then resources
    else resources.asScala.filterNot { url =>
      Using.resource(scala.io.Source.fromURL(url, "UTF-8"))(_.getLines().exists(_.trim == "pandadb.plugins.face.FaceMatchPlugin"))
    }.asJavaEnumeration

class PluginPackagesSuite extends munit.FunSuite:
  private val provider = "external.ManagedProvider"
  private val pluginId = "managed_test"
  private val manifest = s"id: $pluginId\nversion: '1.2.3'\nprovider: $provider\n".getBytes(UTF_8)

  private def zip(entries: (String, Array[Byte])*): Array[Byte] =
    val bytes = new ByteArrayOutputStream()
    Using.resource(new ZipOutputStream(bytes)) { out =>
      entries.foreach { (name, content) =>
        out.putNextEntry(new ZipEntry(name))
        out.write(content)
        out.closeEntry()
      }
    }
    bytes.toByteArray

  private def withDirectory(run: Path => Unit): Unit =
    val directory = Files.createTempDirectory("pandadb-plugin-packages-")
    try run(directory)
    finally Using.resource(Files.walk(directory))(_.iterator().asScala.toVector.reverseIterator.foreach(Files.delete))

  private def providerJar(directory: Path, name: String = provider, id: String = pluginId): Array[Byte] =
    val packageName = name.take(name.lastIndexOf('.'))
    val simpleName = name.drop(packageName.length + 1)
    val path = name.replace('.', '/')
    val source = Files.writeString(directory.resolve(s"$simpleName.java"),
      s"""package $packageName;
         |import java.nio.file.Files;
         |import pandadb.spi.Plugin;
         |import pandadb.spi.PluginProvider;
         |import pandadb.spi.PluginSettings;
         |public class $simpleName implements PluginProvider {
         |  static {
         |    if (!Boolean.getBoolean("pandadb.test.load-managed-provider")) {
         |      throw new IllegalStateException("provider initialized before startup");
         |    }
         |  }
         |  public String id() { return "$id"; }
         |  public Plugin open(PluginSettings settings) {
         |    try { Files.writeString(settings.directory().resolve("provider-opened"), "yes"); }
         |    catch (java.io.IOException ex) { throw new java.io.UncheckedIOException(ex); }
         |    return new Plugin() {};
         |  }
         |}
         |""".stripMargin)
    val classpath = Vector(classOf[PluginProvider], classOf[scala.collection.immutable.Vector[?]], classOf[scala.Option[?]])
      .map(cls => Path.of(cls.getProtectionDomain.getCodeSource.getLocation.toURI).toString).distinct.mkString(pathSeparator)
    val classes = Files.createDirectory(directory.resolve("classes"))
    val compiler = ToolProvider.getSystemJavaCompiler
    val exit = compiler.run(null, null, null, "-classpath", classpath, "-d", classes.toString, source.toString)
    assertEquals(exit, 0)
    val implementation = s"$path.class"
    val contribution = s"$path$$1.class"
    zip("META-INF/services/pandadb.spi.PluginProvider" -> s"$name\n".getBytes(UTF_8),
      implementation -> Files.readAllBytes(classes.resolve(implementation)),
      contribution -> Files.readAllBytes(classes.resolve(contribution)))

  private def cli(args: String*): String =
    val output = new ByteArrayOutputStream()
    Console.withOut(output)(Main.main(("plugins" +: args).toArray))
    output.toString(UTF_8)

  test("install, list, load and uninstall a ZIP from a local path or an HTTP redirect") {
    withDirectory { directory =>
      val config = Files.writeString(directory.resolve("pandadb.yaml"),
        "bolt:\n  user: admin\n  password_env: PANDADB_TEST_UNSET_PASSWORD\n").toString
      val bytes = zip("pandadb-plugin.yaml" -> manifest, "lib/provider.jar" -> providerJar(directory))
      val archive = Files.write(directory.resolve("plugin bundle.zip"), bytes)
      val packageDirectory = Configuration.localPluginsDirectory(Path.of(config))
      assertEquals(packageDirectory, directory.resolve("external-plugins"))
      val packages = new PluginPackages(packageDirectory)
      assert(cli("list", config).contains("No plugin packages installed"))
      assert(cli("install", config, archive.toString).contains(s"Installed $pluginId 1.2.3"))
      assert(cli("list", config).contains(s"$pluginId\t1.2.3\t$provider"))
      interceptMessage[IllegalArgumentException](s"requirement failed: plugin already installed: $pluginId") {
        packages.install(archive.toString)
      }
      val serverConfig = Files.writeString(directory.resolve("server.yaml"), "{}")
      val plugins = Configuration.load(serverConfig).plugins
      assert(!Files.exists(directory.resolve("provider-opened")))
      val key = "pandadb.test.load-managed-provider"
      System.setProperty(key, "true")
      try Using.resource(Plugins.load(plugins, TestPluginClasspath))(_ => ())
      finally System.clearProperty(key)
      assertEquals(Files.readString(directory.resolve("provider-opened")), "yes")
      assert(cli("uninstall", config, pluginId).contains(s"Uninstalled $pluginId"))
      assertEquals(packages.list(), Vector.empty)
      Files.delete(directory.resolve("provider-opened"))
      Using.resource(Plugins.load(plugins, TestPluginClasspath))(_ => ())
      assert(!Files.exists(directory.resolve("provider-opened")))

      val explicitConfig = Files.writeString(directory.resolve("explicit.yaml"), "plugins:\n  directory: extensions\n")
      val http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      http.createContext("/release", exchange => {
        exchange.getResponseHeaders.set("Location", "/files/provider.zip")
        exchange.sendResponseHeaders(302, -1)
        exchange.close()
      })
      http.createContext("/files/provider.zip", exchange => {
        exchange.sendResponseHeaders(200, bytes.length.toLong)
        Using.resource(exchange.getResponseBody)(_.write(bytes))
        exchange.close()
      })
      http.start()
      try assert(cli("install", explicitConfig.toString, s"http://127.0.0.1:${http.getAddress.getPort}/release")
        .contains(s"Installed $pluginId 1.2.3"))
      finally http.stop(0)
      assertEquals(new PluginPackages(directory.resolve("extensions")).list().map(_.id), Vector(pluginId))
      assertEquals(packages.list(), Vector.empty)
      Files.delete(directory.resolve(s"extensions/packages/$pluginId/lib/provider.jar"))
      assert(cli("uninstall", explicitConfig.toString, pluginId).contains(s"Uninstalled $pluginId"))
      assert(!Files.exists(directory.resolve(s"extensions/packages/$pluginId")))
    }
  }

  test("a managed ZIP with branding and usage docs takes precedence over the bundled provider") {
    withDirectory { directory =>
      val config = Files.writeString(directory.resolve("pandadb.yaml"),
        "{}")
      val settings = Configuration.load(config).plugins
      Using.resource(Plugins.load(settings, TestPluginClasspath))(plugins => assertEquals(plugins.propertyTypes.map(_.name).toSet, Set("IMAGE", "CHEM", "DNA")))
      val packageProvider = "pandadb.plugins.image.ImagePlugin"
      val archive = Files.write(directory.resolve("image.zip"), zip(
        "pandadb-plugin.yaml" -> s"id: image\nversion: '1.0.0'\nprovider: $packageProvider\n".getBytes(UTF_8),
        "lib/provider.jar" -> providerJar(directory, packageProvider, "image"),
        "logo.png" -> Array[Byte](1, 2, 3),
        "README.md" -> "Usage".getBytes(UTF_8),
        "README_zh.md" -> "使用说明".getBytes(UTF_8)))
      val packages = new PluginPackages(Configuration.localPluginsDirectory(config))
      assertEquals(packages.install(archive.toString).id, "image")
      val key = "pandadb.test.load-managed-provider"
      System.setProperty(key, "true")
      try Using.resource(Plugins.load(settings, TestPluginClasspath))(plugins => assertEquals(plugins.propertyTypes.map(_.name).toSet, Set("CHEM", "DNA")))
      finally System.clearProperty(key)
      assertEquals(Files.readString(directory.resolve("provider-opened")), "yes")
      packages.uninstall("image")
      Using.resource(Plugins.load(settings, TestPluginClasspath))(plugins => assertEquals(plugins.propertyTypes.map(_.name).toSet, Set("IMAGE", "CHEM", "DNA")))
    }
  }

  test("discovery starts loose providers on every startup without configuration") {
    withDirectory { directory =>
      val extensions = Files.createDirectory(directory.resolve("external-plugins"))
      Files.write(extensions.resolve("provider.jar"), providerJar(directory))
      val config = Files.writeString(directory.resolve("pandadb.yaml"), "{}")
      val settings = Configuration.load(config).plugins
      val opened = directory.resolve("provider-opened")
      val key = "pandadb.test.load-managed-provider"
      System.setProperty(key, "true")
      try
        Using.resource(Plugins.load(settings, TestPluginClasspath))(_ => ())
        assertEquals(Files.readString(opened), "yes")
        Files.delete(opened)
        Using.resource(Plugins.load(settings, TestPluginClasspath))(_ => ())
        assertEquals(Files.readString(opened), "yes")
      finally System.clearProperty(key)
    }
  }

  test("plugin configuration accepts only directory and settings") {
    withDirectory { directory =>
      val path = Files.writeString(directory.resolve("pandadb.yaml"), "{}")
      val config = Configuration.load(path).plugins
      assertEquals(config.directory, None)
      assert(config.settings.isEmpty)
      intercept[IllegalArgumentException] {
        Plugins.load(config.copy(settings = Map("absent" -> Map.empty)))
      }
      for invalid <- Vector("disabled: []", "disabled: [image]", "enabled: []", "enabled: [image]") do
        Files.writeString(path, s"plugins:\n  $invalid\n")
        intercept[IllegalArgumentException](Configuration.load(path))
        intercept[IllegalArgumentException](Configuration.localPluginsDirectory(path))
    }
  }

  test("invalid ZIP paths and provider declarations leave no installed packages or staging files") {
    withDirectory { directory =>
      val destination = directory.resolve("extensions")
      val packages = new PluginPackages(destination)
      val archive = directory.resolve("bad.zip")
      def reject(bytes: Array[Byte], message: String): Unit =
        Files.write(archive, bytes)
        val error = intercept[IllegalArgumentException](packages.install(archive.toString))
        assert(error.getMessage.contains(message), error.getMessage)
        assertEquals(packages.list(), Vector.empty)
        assert(!Files.exists(directory.resolve("escape.jar")))
        Using.resource(Files.list(destination.resolve("packages"))) { entries =>
          assert(entries.iterator().asScala.forall(_.getFileName.toString == ".lock"))
        }

      reject(zip("pandadb-plugin.yaml" -> manifest, "lib/../../escape.jar" -> Array[Byte](1)), "unsupported path")
      reject(zip("pandadb-plugin.yaml" -> manifest, "lib/no-provider.jar" -> zip()), "declaration")
      intercept[IllegalArgumentException](packages.uninstall("../other"))
      intercept[IllegalArgumentException](packages.uninstall("missing"))
    }
  }
