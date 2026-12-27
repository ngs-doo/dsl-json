name := "DSL-JSON Scala codegen example"
version := "2.2.0"
organization := "com.dslplatform.json.example"
scalaVersion := "2.13.18"

ThisBuild / useCoursier := false
resolvers += Resolver.mavenCentral

lazy val root = (project in file("."))
  //generates converters for @CompiledJson classes at build time instead of runtime reflection
  .enablePlugins(com.dslplatform.json.sbt.DslJsonPlugin)
  .settings(
    libraryDependencies += "com.dslplatform" %% "dsl-json-scala" % "2.2.0",
    //generated converters are compiled as part of this project.
    //sbt 1.11 drops plugin-provided additions to the source directories, so the build adds them itself
    Compile / unmanagedSourceDirectories += dslJsonGeneratedDirectory.value
  )
