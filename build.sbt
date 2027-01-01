ThisBuild / organization := "io.github.bluejoe2008"
ThisBuild / scalaVersion := "3.3.6"
ThisBuild / version := "0.1.0-SNAPSHOT"

name := "pandadb"
Compile / mainClass := Some("pandadb.Main")
Compile / run / fork := true

libraryDependencies ++= Seq(
  "org.rocksdb" % "rocksdbjni" % "9.11.2",
  "org.scala-lang.modules" %% "scala-parser-combinators" % "2.4.0",
  "org.yaml" % "snakeyaml" % "2.4",
  "com.fasterxml.jackson.core" % "jackson-databind" % "2.18.3",
  "org.neo4j.driver" % "neo4j-java-driver" % "5.28.8",
  "io.netty" % "netty-buffer" % "4.2.2.Final",
  "org.apache.httpcomponents.client5" % "httpclient5" % "5.7",
  "org.jline" % "jline-reader" % "3.27.1",
  "org.jline" % "jline-terminal-jni" % "3.27.1",
  "org.opencypher" % "tck-api_2.13" % "1.0.0-M23" % Test,
  "org.scalameta" %% "munit" % "1.0.4" % Test
)

Test / fork := true
scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked")

lazy val pluginZip = taskKey[File]("Build an installable PandaDB plugin ZIP")

def distributionSettings(id: String) = Seq(
  pluginZip := {
    val outputDir = target.value
    val pluginVersion = version.value
    val jar = (Compile / packageBin).value
    val resources = (Compile / resourceDirectory).value
    val classpath = (Runtime / externalDependencyClasspath).value.map(_.data)
    val dependencies = classpath.filterNot { dependency =>
      val name = dependency.getName
      name.startsWith("scala-library-") || name.startsWith("scala3-library_3-")
    }
    val distribution = baseDirectory.value / "distribution"
    val provider = IO.read(resources / "META-INF/services/pandadb.spi.PluginProvider").trim
    val manifest = outputDir / "pandadb-plugin.yaml"
    IO.write(manifest, s"id: $id\nversion: '$pluginVersion'\nprovider: $provider\n")
    val files = (Seq("README.md", "README_zh.md") ++ Seq("logo.png").filter(name => (distribution / name).isFile)).map(name => (distribution / name) -> name)
    val jars = (jar +: dependencies).map(file => file -> s"lib/${file.getName}")
    val destination = outputDir / s"pandadb-$id-$pluginVersion.zip"
    val zipEpoch = java.time.Instant.parse("1980-01-01T00:00:00Z").toEpochMilli
    IO.zip((manifest -> "pandadb-plugin.yaml") +: (files ++ jars), destination, Some(zipEpoch))
    streams.value.log.info(s"Plugin package: $destination")
    destination
  }
)

lazy val pluginApi = project.in(file("plugin-api")).settings(name := "pandadb-plugin-api")

lazy val dnaPlugin = project.in(file("plugins/dna")).dependsOn(pluginApi)
  .settings(name := "pandadb-dna-plugin").settings(distributionSettings("dna"))

lazy val imagePlugin = project.in(file("plugins/image")).dependsOn(pluginApi)
  .settings(name := "pandadb-image-plugin").settings(distributionSettings("image"))

lazy val chemistryPlugin = project.in(file("plugins/chemistry")).dependsOn(pluginApi)
  .settings(
    name := "pandadb-chemistry-plugin",
    libraryDependencies ++= Seq("cdk-silent", "cdk-smiles", "cdk-smarts", "cdk-ctab", "cdk-atomtype", "cdk-valencycheck",
      "cdk-depict")
      .map("org.openscience.cdk" % _ % "2.12")
  ).settings(distributionSettings("chemistry"))

lazy val facePlugin = project.in(file("plugins/face")).dependsOn(pluginApi)
  .settings(name := "pandadb-face-match-plugin").settings(distributionSettings("face_match"))

lazy val root = (project in file("."))
  .aggregate(pluginApi, dnaPlugin, imagePlugin, chemistryPlugin, facePlugin)
  .dependsOn(pluginApi, dnaPlugin % "runtime->compile", imagePlugin % "runtime->compile",
    chemistryPlugin % "runtime->compile", facePlugin % "test->compile;runtime->compile")

// Optional package. Only an installed ZIP brings the OCR runtime into a server.
lazy val platePlugin = project.in(file("plugins/plate")).dependsOn(pluginApi)
  .settings(name := "pandadb-plate-plugin").settings(distributionSettings("plate_recognition"))
