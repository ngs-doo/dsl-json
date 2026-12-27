sbtPlugin := true

name := "sbt-dsl-json"
organization := "com.dslplatform"
version := "2.2.0"

description := "sbt plugin generating dsl-json converters for @CompiledJson annotated Scala classes at build time"

licenses += ("BSD-3-Clause", url("https://opensource.org/licenses/BSD-3-Clause"))

homepage := Some(url("https://github.com/ngs-doo/dsl-json"))

scalacOptions ++= Seq("-deprecation", "-feature")

// ### PUBLISH SETTINGS ###
//
// Mirrors scala/build.sbt — the two are released together. `licenses` and `homepage` above
// already fill the POM's <licenses> and <url>, so pomExtra adds only what a setting cannot
// express: inception year, SCM coordinates and the developer.

packageOptions := Seq(Package.ManifestAttributes(
  ("Implementation-Vendor", "New Generation Software Ltd.")
))

publishTo := {
  val centralSnapshots = "https://central.sonatype.com/repository/maven-snapshots/"
  if (isSnapshot.value) Some("central-snapshots" at centralSnapshots)
  else localStaging.value
}
publishArtifact in Test := false
publishMavenStyle := true
pomIncludeRepository := { _ => false }
useGpg := true

credentials ++= {
  val creds = Path.userHome / ".config" / "dsl-json" / "nexus.config"
  if (creds.exists) Some(Credentials(creds)) else None
}.toSeq

pomExtra :=
  <inceptionYear>2013</inceptionYear>
    <scm>
      <url>git@github.com:ngs-doo/dsl-json.git</url>
      <connection>scm:git:git@github.com:ngs-doo/dsl-json.git</connection>
    </scm>
    <developers>
      <developer>
        <id>zapov</id>
        <name>Rikard Paveli&#263;</name>
        <url>https://github.com/zapov</url>
      </developer>
    </developers>
