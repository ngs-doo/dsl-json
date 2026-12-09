sbtPlugin := true

name := "sbt-dsl-json"
organization := "com.dslplatform"
version := "2.2.0"

description := "sbt plugin generating dsl-json converters for @CompiledJson annotated Scala classes at build time"

licenses += ("BSD-3-Clause", url("https://opensource.org/licenses/BSD-3-Clause"))

homepage := Some(url("https://github.com/ngs-doo/dsl-json"))

scalacOptions ++= Seq("-deprecation", "-feature")
