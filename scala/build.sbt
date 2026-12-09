lazy val root = (project in file(".")
  settings (commonSettings ++ publishSettings)
  settings(
    version := "2.2.0",
    libraryDependencies ++= Seq(
      "com.dslplatform" % "dsl-json" % "2.2.0",
      "org.scala-lang" % "scala-reflect" % scalaVersion.value,
      "org.specs2" %% "specs2-scalacheck" % "4.5.1" % Test,
      "org.scala-lang" % "scala-compiler" % scalaVersion.value % Test,
      "javax.json.bind" % "javax.json.bind-api" % "1.0" % Test,
      "com.fasterxml.jackson.core" % "jackson-annotations" % "2.16.1" % Test
    ),
    name := "DSL-JSON Scala",
    Test / fork := true
  )
)

ThisBuild / useCoursier := false
resolvers += Resolver.mavenLocal

// ### COMMON SETTINGS ###

lazy val commonSettings = Defaults.coreDefaultSettings ++ Seq(
  organization := "com.dslplatform",
  name := baseDirectory.value.getName,
  scalaVersion := crossScalaVersions.value.head,
  crossScalaVersions := Seq("2.13.18"),
  scalacOptions ++= Seq(
    "-deprecation",
    "-encoding", "UTF-8",
    "-feature",
    "-language:_",
    "-target:jvm-1.8",
    "-unchecked",
    "-Xlint:_",
    "-Xverify",
    "-Yrangepos",
    "-Ywarn-dead-code",
    "-Ywarn-numeric-widen",
    "-Ywarn-unused",
    "-opt:_"
  )
)

// ### PUBLISH SETTINGS ###

val publishSettings = Seq(
  scalacOptions in(Compile, doc) ++= Seq(
    "-no-link-warnings",
    "-sourcepath", baseDirectory.value.toString,
    "-doc-source-url", if (isSnapshot.value) {
      s"""https://github.com/ngs-doo/dsl-json/tree/master/scala/\u20AC{FILE_PATH}.scala"""
    } else {
      s"""https://github.com/ngs-doo/dsl-json/blob/${version.value}/scala/\u20AC{FILE_PATH}.scala"""
    }
  ),

  packageOptions := Seq(Package.ManifestAttributes(
    ("Implementation-Vendor", "New Generation Software Ltd.")
  )),

  publishTo := {
    val centralSnapshots = "https://central.sonatype.com/repository/maven-snapshots/"
    if (isSnapshot.value) Some("central-snapshots" at centralSnapshots)
    else localStaging.value
  },
  publishArtifact in Test := false,
  publishMavenStyle := true,
  pomIncludeRepository := { _ => false },
  useGpg := true,

  credentials ++= {
    val creds = Path.userHome / ".config" / "dsl-json" / "nexus.config"
    if (creds.exists) Some(Credentials(creds)) else None
  }.toSeq,

  pomExtra :=
    <inceptionYear>2013</inceptionYear>
      <url>https://github.com/ngs-doo/dsl-json</url>
      <licenses>
        <license>
          <name>BSD 3-clause "New" or "Revised" License</name>
          <url>https://spdx.org/licenses/BSD-3-Clause.html</url>
          <distribution>repo</distribution>
        </license>
      </licenses>
      <scm>
        <url>git@github.com:ngs-doo/dsl-json.git</url>
        <connection>scm:git:git@github.com:ngs-doo/dsl-json.git</connection>
      </scm>
      <developers>
        <developer>
          <id>zapov</id>
          <name>Rikard Paveli&#263;
          </name>
          <url>https://github.com/zapov</url>
        </developer>
      </developers>
)
