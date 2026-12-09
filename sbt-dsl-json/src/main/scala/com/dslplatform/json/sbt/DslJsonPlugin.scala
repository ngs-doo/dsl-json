package com.dslplatform.json.sbt

import sbt._
import sbt.Keys._

import scala.sys.process._

/**
 * Generates dsl-json converters for `@CompiledJson` annotated Scala classes at build time.
 *
 * Usage: addSbtPlugin + enablePlugins(DslJsonPlugin) + the annotations +
 * `Compile / unmanagedSourceDirectories += dslJsonGeneratedDirectory.value` (sbt drops
 * plugin-provided source-directory additions — the build must add it), then
 * `sbt dslJsonGenerate compile`. Generation runs in two phases because the generator
 * reflects over compiled classes: models compile first, the generated converter sources
 * are compiled by the following `compile`.
 *
 * Generated converters are picked up at runtime by dsl-json's naming convention
 * (`_<ClassName>_DslJsonConverter` implementing `Configuration`) — no service
 * registration. Unsupported shapes are skipped with a warning; runtime reflection
 * handles them.
 */
object DslJsonPlugin extends AutoPlugin {
  override def trigger = noTrigger
  override def requires = empty

  // internal ordering step: sbt hoists every `.value` dependency ahead of the task
  // body, so the output clean must itself be a dependency placed before the
  // phase-1 compile — an IO.delete written in the body would run too late
  private val dslJsonCleanGenerated = taskKey[Unit]("Delete previously generated converter sources (internal ordering step of dslJsonGenerate)")

  object autoImport {
    val dslJsonGenerate = taskKey[Seq[File]]("Generate dsl-json converters for @CompiledJson classes")
    val dslJsonGeneratedDirectory = settingKey[File]("Directory where generated converter sources are written")
    val dslJsonUnknownTypes = settingKey[String](
      "Unknown-type policy passed to the generator: ALLOW (generate without the unknown properties, as Java's UnknownTypes.ALLOW does) | ERROR (fail generation) | WARNING or empty (default: warn and fall back to runtime reflection)")
  }

  import autoImport._

  override def projectSettings: Seq[Setting[_]] = Seq(
    dslJsonUnknownTypes := "",
    // sbt silently drops plugin-provided additions to unmanagedSourceDirectories
    // (verified empirically) — the build adds the directory itself:
    //   Compile / unmanagedSourceDirectories += dslJsonGeneratedDirectory.value
    dslJsonGeneratedDirectory := target.value / "dsl-json-generated",
    dslJsonCleanGenerated := { IO.delete(dslJsonGeneratedDirectory.value); () },

    dslJsonGenerate := {
      val log = streams.value.log
      val outDir = dslJsonGeneratedDirectory.value

      // generation owns the output directory: clean first
      val _clean = dslJsonCleanGenerated.value

      // phase 1: compile the model classes (the generator reflects over compiled bytecode)
      val _compiled = (Compile / compile).value

      val classDir = (Compile / classDirectory).value
      // the generator ships in dsl-json-scala. The project's own classes ride along on
      // the forked classpath: the runtime analyzers the probe validates delegates with
      // reflect through currentMirror — bound to the loader that loaded THEM
      val forkCp = ((Compile / dependencyClasspath).value.map(_.data) :+ classDir).distinct.mkString(java.io.File.pathSeparator)
      val javaCmd = sys.props("java.home") + java.io.File.separator + "bin" + java.io.File.separator + "java"
      val unknownFlag = if (dslJsonUnknownTypes.value.trim.nonEmpty) Seq("--unknown=" + dslJsonUnknownTypes.value.trim.trim.toUpperCase) else Seq.empty
      val cmd = Seq(
        javaCmd, "-cp", forkCp,
        "com.dslplatform.json.codegen.Main",
        outDir.getAbsolutePath, classDir.getAbsolutePath) ++ unknownFlag

      log.info("[dsl-json] generating converters into " + outDir)
      val out = new StringBuilder
      val err = new StringBuilder
      val exitCode = Process(cmd) ! ProcessLogger(
        line => { out.append(line).append('\n'); log.info(line) },
        line => { err.append(line).append('\n'); log.warn(line) })
      if (exitCode != 0) {
        sys.error("[dsl-json] converter generation failed with exit code " + exitCode + ":\n" + err.toString)
      }

      val generated = (outDir ** "*.scala").get
      log.info("[dsl-json] " + generated.length + " converter source(s) generated — run 'compile' to compile them")
      generated
    }
  )
}
