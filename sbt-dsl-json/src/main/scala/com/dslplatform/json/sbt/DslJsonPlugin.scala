package com.dslplatform.json.sbt

import sbt._
import sbt.Keys._

import scala.sys.process._

/**
 * The generator's `--unknown=` policy, typed. Declared here rather than reusing the library enum
 * so the plugin stays dependency-free — a plugin depending on dsl-json could not be published
 * before the library itself.
 */
sealed trait UnknownTypes { def flag: String }

object UnknownTypes {
  /** Warn and skip — runtime reflection handles it */
  case object Warning extends UnknownTypes { val flag = "WARNING" }
  /** Generate without the unsupported properties (Java's UnknownTypes.ALLOW) */
  case object Allow extends UnknownTypes { val flag = "ALLOW" }
  /** Fail generation — the build breaks */
  case object Error extends UnknownTypes { val flag = "ERROR" }
}

/** The generator's `--annotation=` policy, typed — see UnknownTypes for why it is not the library's */
sealed trait AnnotationUsage { def flag: String }

object AnnotationUsage {
  /** Generate converters for referenced, unannotated types too — Java's default */
  case object Implicit extends AnnotationUsage { val flag = "IMPLICIT" }
  /** Fail generation when a referenced type carries no annotation of its own */
  case object Explicit extends AnnotationUsage { val flag = "EXPLICIT" }
  /** Implicit, except an unservable `java.*`/`scala.*` type fails generation */
  case object NonJavaOrScala extends AnnotationUsage { val flag = "NON_JAVA_OR_SCALA" }
}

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
  private val dslJsonCleanGenerated = taskKey[Unit]("Delete previously generated converter sources and the service file (internal ordering step of dslJsonGenerate)")

  object autoImport {
    // re-exported so build.sbt needs no import once the plugin is enabled
    type UnknownTypes = com.dslplatform.json.sbt.UnknownTypes
    val UnknownTypes = com.dslplatform.json.sbt.UnknownTypes
    type AnnotationUsage = com.dslplatform.json.sbt.AnnotationUsage
    val AnnotationUsage = com.dslplatform.json.sbt.AnnotationUsage

    val dslJsonGenerate = taskKey[Seq[File]]("Generate dsl-json converters for @CompiledJson classes")
    val dslJsonGeneratedDirectory = settingKey[File]("Directory where generated converter sources are written")
    val dslJsonUnknownTypes = settingKey[UnknownTypes](
      "Unknown-type policy: Warning (default — warn and fall back to runtime reflection) | Allow (generate without the unsupported properties, as Java's UnknownTypes.ALLOW does) | Error (fail generation)")
    val dslJsonJackson = settingKey[Boolean](
      "Scan Jackson annotations (@JsonProperty/@JsonIgnore/@JsonCreator/@JacksonInject). Default false — the runtime reads no external annotations, so the generator matches it; true opts in (Java's dsljson.jackson)")
    val dslJsonJsonb = settingKey[Boolean](
      "Scan JSON-B annotations (@JsonbProperty/@JsonbTransient/@JsonbCreator). Default false, as dslJsonJackson (Java's dsljson.jsonb)")
    val dslJsonGson = settingKey[Boolean](
      "Scan gson annotations (@SerializedName). Default false, as dslJsonJackson — no Java counterpart")
    val dslJsonAnnotationUsage = settingKey[AnnotationUsage](
      "How referenced types are handled: Implicit (default — generate converters for them too, Java's AnnotationUsage.IMPLICIT) | Explicit (fail generation when a referenced type has no annotation of its own) | NonJavaOrScala (Implicit, but a java.*/scala.* type without a converter fails generation)")
    val dslJsonServices = settingKey[Boolean](
      "Also write META-INF/services/com.dslplatform.json.Configuration listing the generated converters — eager registration through includeServiceLoader() instead of the lazy naming-convention probe. Off by default: the convention needs no build wiring. When on, the build must put dslJsonServiceDirectory on the resource path (Compile / unmanagedResourceDirectories)")
    val dslJsonServiceDirectory = settingKey[File](
      "Resource root the service file is written into (kept apart from dslJsonGeneratedDirectory, whose .scala sources must not reach the classpath)")
    val dslJsonNaming = settingKey[Option[String]](
      "Build wide property naming strategy — FQCN of a com.dslplatform.json.processor.NamingStrategy implementation with a no-arg constructor, applied to every @CompiledJson class. A class level namingStrategy on @CompiledJson overrides it. Built ins: com.dslplatform.json.processor.MinifiedNaming|PascalCaseNaming|SnakeCaseNaming|CamelCaseNaming")
    val dslJsonIgnoreClasses = settingKey[Seq[String]](
      "Classes the generator skips entirely — listed FQCNs are filtered before extraction, so even hard-error shapes (unreachable @JsonCreator members, invalid converter usage) stay out of the build and the runtime analyzers keep serving them. Names may use '.' or '$' for nesting; also excludes them from implicit discovery")
  }

  import autoImport._

  override def projectSettings: Seq[Setting[_]] = Seq(
    // qualified: `sbt` is this package here, so `import sbt._` collides with the re-export
    dslJsonUnknownTypes := com.dslplatform.json.sbt.UnknownTypes.Warning,
    // off unless opted in — the runtime reads no external annotations either
    dslJsonJackson := false,
    dslJsonJsonb := false,
    dslJsonGson := false,
    dslJsonAnnotationUsage := com.dslplatform.json.sbt.AnnotationUsage.Implicit,
    dslJsonNaming := None,
    dslJsonIgnoreClasses := Seq.empty,
    dslJsonServices := false,
    // sbt silently drops plugin-provided additions to unmanagedSourceDirectories
    // (verified empirically) — the build adds the directory itself:
    //   Compile / unmanagedSourceDirectories += dslJsonGeneratedDirectory.value
    dslJsonGeneratedDirectory := target.value / "dsl-json-generated",
    // its own root: the generated .scala sources must not reach the classpath
    dslJsonServiceDirectory := target.value / "dsl-json-services",
    dslJsonCleanGenerated := { IO.delete(dslJsonGeneratedDirectory.value); IO.delete(dslJsonServiceDirectory.value); () },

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
      val unknownFlag = Seq("--unknown=" + dslJsonUnknownTypes.value.flag)
      val scanFlags = Seq("--jackson=" + dslJsonJackson.value, "--jsonb=" + dslJsonJsonb.value, "--gson=" + dslJsonGson.value)
      val serviceDir = dslJsonServiceDirectory.value
      val usageFlag = Seq("--annotation=" + dslJsonAnnotationUsage.value.flag)
      val namingFlag = dslJsonNaming.value.toList.map("--naming=" + _)
      val ignoreFlag =
        if (dslJsonIgnoreClasses.value.isEmpty) Seq.empty
        else Seq("--ignore=" + dslJsonIgnoreClasses.value.mkString(","))
      val serviceFlags = if (dslJsonServices.value) {
        log.info("[dsl-json] service file enabled — add to your build: Compile / unmanagedResourceDirectories += dslJsonServiceDirectory.value")
        Seq("--services=" + serviceDir.getAbsolutePath)
      } else Seq.empty
      val cmd = Seq(
        javaCmd, "-cp", forkCp,
        "com.dslplatform.json.codegen.Main",
        outDir.getAbsolutePath, classDir.getAbsolutePath) ++ unknownFlag ++ scanFlags ++ usageFlag ++ namingFlag ++ serviceFlags ++ ignoreFlag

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
