// Real-build e2e sample for the sbt-dsl-json plugin: published locally from the
// sibling builds (see ../run-e2e.sh), the models carry @CompiledJson, and the
// dslJsonGenerate task generates converters that the subsequent compile compiles.
ThisBuild / scalaVersion := "2.13.18"
ThisBuild / resolvers += Resolver.mavenLocal

lazy val root = (project in file("."))
  .enablePlugins(com.dslplatform.json.sbt.DslJsonPlugin)
  
  .settings(
    name := "dsl-json-sbt-e2e-sample",
    libraryDependencies += "com.dslplatform" %% "dsl-json-scala" % "2.2.0",
    // sbt 1.11 drops plugin-provided additions to the source directories — the build
    // adds the plugin's generated directory itself (see the plugin's scaladoc)
    Compile / unmanagedSourceDirectories += dslJsonGeneratedDirectory.value
  )
