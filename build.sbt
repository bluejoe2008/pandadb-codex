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
  "org.neo4j.driver" % "neo4j-java-driver" % "5.28.8",
  "org.apache.httpcomponents.client5" % "httpclient5" % "5.7",
  "org.jline" % "jline-reader" % "3.27.1",
  "org.jline" % "jline-terminal-jni" % "3.27.1",
  "org.scalameta" %% "munit" % "1.0.4" % Test
)

Test / fork := true
scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked")
