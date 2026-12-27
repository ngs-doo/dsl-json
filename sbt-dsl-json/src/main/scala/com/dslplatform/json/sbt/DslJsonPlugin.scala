package com.dslplatform.json.sbt

import sbt._
import sbt.Keys._

import java.nio.file.Files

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

  // internal ordering steps: sbt hoists every `.value` dependency ahead of the task body, so
  // work that has to happen before the phase-1 compile is a dependency of it — code written
  // in the body would run too late.
  //
  // dslJsonStageOut must stay free of *task* dependencies (settings only, see there): the
  // phase-1 compile scans the source set once per execution and sbt caches that scan, so a
  // wipe reached through other tasks lets the scan happen first — and the compile then reads
  // converters the wipe already deleted.
  private val dslJsonOptionStamp = settingKey[Seq[String]]("Generation settings that shape the output, as fingerprint input (internal)")
  private val dslJsonStageOut = taskKey[Unit]("Clear the previous output so the phase-1 compile never sees a stale converter (internal ordering step of dslJsonGenerate)")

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
    val dslJsonCheck = taskKey[Unit](
      "Report whether @CompiledJson models have generated converters — never generated, stale, incomplete or up to date. " +
        "`compile` cannot depend on generation and sbt gives a plugin no pre-compile hook to warn from, so this is " +
        "the check to run from CI")
    val dslJsonScanDirectories = settingKey[Seq[File]](
      "Extra class directories the generator scans, on top of this project's own compile classes — models " +
        "compiled in another module, say. Their converters are emitted into this project's output, so the " +
        "types have to be on its compile classpath to compile at all. Generating in the module that owns the " +
        "models is usually the better wiring: scanning the same classes from two projects emits two " +
        "registrations for one type and ServiceLoader order decides which one wins")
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
    dslJsonScanDirectories := Seq.empty,
    dslJsonServices := false,
    // sbt silently drops plugin-provided additions to unmanagedSourceDirectories
    // (verified empirically) — the build adds the directory itself:
    //   Compile / unmanagedSourceDirectories += dslJsonGeneratedDirectory.value
    dslJsonGeneratedDirectory := target.value / "dsl-json-generated",
    // its own root: the generated .scala sources must not reach the classpath
    dslJsonServiceDirectory := target.value / "dsl-json-services",

    // The settings that shape the output, as fingerprint input. A setting, so both the wipe
    // gate below and the regenerate decision in dslJsonGenerate read the same values without
    // either of them depending on a task.
    dslJsonOptionStamp := Seq(
      "unknown=" + dslJsonUnknownTypes.value.flag,
      "jackson=" + dslJsonJackson.value,
      "jsonb=" + dslJsonJsonb.value,
      "gson=" + dslJsonGson.value,
      "annotation=" + dslJsonAnnotationUsage.value.flag,
      "naming=" + dslJsonNaming.value.getOrElse(""),
      "services=" + dslJsonServices.value,
      "serviceDirectory=" + dslJsonServiceDirectory.value,
      "ignore=" + dslJsonIgnoreClasses.value.sorted.mkString(",")),

    // The previous output is cleared before the phase-1 compile: a converter left over from
    // a removed or reshaped model would fail that compile and block regeneration itself. It
    // is copied aside first — the copies keep the stamps that let the compile after generation
    // skip converters whose output did not change.
    //
    // Settings and file stamps only, no task dependencies (see the key's comment): the model
    // sources are walked from `unmanagedSourceDirectories` rather than read through
    // (Compile / sources), whose result sbt caches for the whole execution — a snapshot taken
    // before the wipe would hand the phase-1 compile a source set listing files that are no
    // longer there. The generated directory is excluded: its converters are an output, and
    // hashing them would move the fingerprint every run so generation never settles.
    dslJsonStageOut := {
      val outDir = dslJsonGeneratedDirectory.value
      val sources = modelSources(outDir, (Compile / unmanagedSourceDirectories).value) ++ scannedFiles(dslJsonScanDirectories.value)
      val fingerprint = sourceFingerprint(dslJsonOptionStamp.value, sources)
      // a recorded converter that is no longer there regenerates too — a half-cleaned target
      val wipe = readStamp(outDir).forall { case (_, recorded, outputs) =>
        recorded != fingerprint || !outputs.forall(_.isFile)
      }
      if (wipe) {
        if (outDir.isDirectory) {
          val staging = stagingOf(target.value)
          IO.delete(staging)
          copyTree(outDir, staging)
        }
        IO.delete(dslJsonServiceDirectory.value)
        IO.delete(outDir)
      }
    },

    dslJsonGenerate := {
      val log = streams.value.log
      val outDir = dslJsonGeneratedDirectory.value

      // the previous output is cleared before the phase-1 compile (a no-op when up to date):
      // a converter left over from a removed or reshaped model would fail that compile and
      // block regeneration itself
      val _staged = dslJsonStageOut.value

      // What a regeneration would change. The classpath joins here rather than in the wipe
      // gate above: a dependency swap does not invalidate the emitted converters' sources, so
      // it needs no wipe — but the generator resolves delegates through it, so the output is
      // still regenerated. (dslJsonStageOut stays task-free; see its comment.)
      val classpathFiles = (Compile / dependencyClasspath).value.map(_.data)
      val sources = modelSources(outDir, (Compile / unmanagedSourceDirectories).value) ++ scannedFiles(dslJsonScanDirectories.value)
      val fingerprint = sha1((dslJsonOptionStamp.value ++ sources.map(stampOf) ++ classpathFiles.flatMap(expand).map(stampOf)).mkString("\n"))
      // a wiped output left no stamp, which is the "regenerate" answer on its own
      val stale = readStamp(outDir).forall { case (full, _, outputs) => full != fingerprint || !outputs.forall(_.isFile) }

      // phase 1: compile the model classes (the generator reflects over compiled bytecode)
      val _compiled = (Compile / compile).value

      // hoisted out of the branch below: a task `.value` inside an `if` is evaluated either way
      val classDir = (Compile / classDirectory).value
      // the generator ships in dsl-json-scala. The project's own classes ride along on
      // the forked classpath: the runtime analyzers the probe validates delegates with
      // reflect through currentMirror — bound to the loader that loaded THEM
      val forkCp = ((Compile / dependencyClasspath).value.map(_.data) :+ classDir).distinct.mkString(java.io.File.pathSeparator)

      if (!stale) {
        val upToDate = scalaFilesUnder(outDir)
        log.info("[dsl-json] inputs unchanged — " + upToDate.length + " converter source(s) up to date")
        upToDate
      } else {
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
        // one output directory, then any number of class directories to scan
        val cmd = Seq(
          javaCmd, "-cp", forkCp,
          "com.dslplatform.json.codegen.Main",
          outDir.getAbsolutePath, classDir.getAbsolutePath) ++
          dslJsonScanDirectories.value.map(_.getAbsolutePath) ++
          unknownFlag ++ scanFlags ++ usageFlag ++ namingFlag ++ serviceFlags ++ ignoreFlag

        log.info("[dsl-json] generating converters into " + outDir)
        val out = new StringBuilder
        val err = new StringBuilder
        val exitCode = Process(cmd) ! ProcessLogger(
          line => {
            out.append(line).append('\n')
            // the generator writes its diagnostics to stdout, so the stream alone says nothing
            // about severity: an ERROR line is a failing build in the making and a WARNING a
            // silent fallback to runtime reflection — neither is chatter
            if (line.startsWith("[dsl-json] ERROR:")) log.error(line)
            else if (line.startsWith("[dsl-json] WARNING:")) log.warn(line)
            else log.info(line)
          },
          line => { err.append(line).append('\n'); log.warn(line) })
        if (exitCode != 0) {
          // the generator ships in dsl-json-scala; without it on the classpath the fork dies
          // with a bare ClassNotFoundException and nothing pointing at the fix
          val detail = out.toString + err.toString
          val hint =
            if (detail.contains("com.dslplatform.json.codegen.Main") &&
              (detail.contains("Could not find or load main class") || detail.contains("ClassNotFoundException")))
              "\n\n[dsl-json] the generator is not on this project's compile classpath. It ships in\n" +
                "dsl-json-scala, which the plugin deliberately does not depend on (so that it can be\n" +
                "published before the library). Add it to your build:\n\n" +
                "  libraryDependencies += \"com.dslplatform\" %% \"dsl-json-scala\" % <dsl-json version>\n"
            else ""
          sys.error("[dsl-json] converter generation failed with exit code " + exitCode + ":" + hint + "\n" + err.toString)
        }

        // the generator rewrites every file it emits; putting the byte-identical ones back
        // with their previous stamp keeps the compile below incremental
        val staging = stagingOf(target.value)
        restoreUnchanged(staging, outDir)
        IO.delete(staging)
        if (!outDir.isDirectory) outDir.mkdirs()
        val generated = scalaFilesUnder(outDir)
        writeStamp(outDir, fingerprint, sourceFingerprint(dslJsonOptionStamp.value, sources), generated)
        log.info("[dsl-json] " + generated.length + " converter source(s) generated — run 'compile' to compile them")
        generated
      }
    },

    // A plain `compile` cannot depend on generation — generation reflects over compiled
    // classes, so the dependency would cycle — and neither can it be hooked: sbt drops
    // plugin-provided additions to `sourceGenerators` and `unmanagedSourceDirectories`
    // (verified; `scalacOptions` additions survive, these do not), and `Compile / compile`
    // itself is too internal to override. So the omission stays possible, and this task is
    // what makes it visible: run it from CI, or next to `dslJsonGenerate`.
    dslJsonCheck := {
      val log = streams.value.log
      val outDir = dslJsonGeneratedDirectory.value
      val generated = scalaFilesUnder(outDir)
      val annotated = (Compile / unmanagedSources).value.count(mentionsCompiledJson)
      if (annotated == 0) log.info("[dsl-json] no @CompiledJson sources in this project")
      else {
        val current = sourceFingerprint(dslJsonOptionStamp.value,
          modelSources(outDir, (Compile / unmanagedSourceDirectories).value) ++ scannedFiles(dslJsonScanDirectories.value))
        val state = readStamp(outDir) match {
          case None if generated.isEmpty => "never generated"
          case None => "unrecorded"
          case Some((_, recorded, outputs)) if recorded != current => "stale"
          case Some((_, _, outputs)) if !outputs.forall(_.isFile) => "incomplete"
          case _ => "up to date"
        }
        if (state == "up to date") log.info("[dsl-json] " + generated.length + " converter source(s) up to date")
        else log.warn("[dsl-json] generated converters are " + state + " (" + annotated +
          " annotated source file(s), " + generated.length + " converter source(s)) — run 'dslJsonGenerate'")
      }
      ()
    }
  )

  // ---- incremental generation ----

  /** Where the previous output waits while the models compile and the generator runs */
  private def stagingOf(targetDir: File): File = targetDir / "dsl-json-staging"

  /** Records the fingerprint and the converters a run produced, next to its output */
  private def stampFile(outDir: File): File = new File(outDir, ".dsl-json-inputs")

  /** The recorded fingerprints (full, then sources) and the converters a run produced */
  private def readStamp(outDir: File): Option[(String, String, Seq[File])] = {
    val file = stampFile(outDir)
    if (!file.isFile) None
    else {
      val lines = IO.read(file).split("\n").toList
      if (lines.length < 2) None
      else Some((lines.head, lines(1), lines.drop(2).filter(_.nonEmpty).map(p => new File(outDir, p))))
    }
  }

  private def writeStamp(outDir: File, full: String, sources: String, generated: Seq[File]): Unit = {
    val root = outDir.toPath
    val body = (full +: sources +: generated.map(f => root.relativize(f.toPath).toString)).mkString("\n")
    IO.write(stampFile(outDir), body + "\n")
  }

  /** The model sources generation reads: the source directories minus the generated one */
  private def modelSources(outDir: File, sourceDirs: Seq[File]): Seq[File] =
    sourceDirs.filterNot(_.toPath.startsWith(outDir.toPath))
      .flatMap(dir => filesUnder(dir, isSourceFile)).sortBy(_.getPath)

  /**
   * What the extra scan directories contribute to the fingerprint: every file under them, not
   * just sources — generation reads their .class files, so a recompile there changes the output
   */
  private def scannedFiles(dirs: Seq[File]): Seq[File] =
    dirs.flatMap(dir => filesUnder(dir, _ => true)).sortBy(_.getPath)

  /** Fingerprint of the settings and the model sources — what the wipe gate keys on */
  private def sourceFingerprint(options: Seq[String], sources: Seq[File]): String =
    sha1((options ++ sources.map(stampOf)).mkString("\n"))

  /**
   * Replaces the freshly emitted copies of unchanged converters with the previous ones, so
   * their stamps survive: the generator writes every file it emits, and a new mtime on
   * unchanged sources would make the following compile rebuild all of them.
   */
  private def restoreUnchanged(staging: File, outDir: File): Unit = {
    val root = staging.toPath
    scalaFilesUnder(staging).foreach { previous =>
      val emitted = new File(outDir, root.relativize(previous.toPath).toString)
      if (emitted.isFile && java.util.Arrays.equals(IO.readBytes(previous), IO.readBytes(emitted))) {
        // attributes carry the previous lastModified, which is what the compile keys on
        Files.copy(previous.toPath, emitted.toPath,
          java.nio.file.StandardCopyOption.COPY_ATTRIBUTES, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
      }
    }
  }

  /** Copies a tree file by file, keeping each file's attributes (lastModified included) */
  private def copyTree(from: File, to: File): Unit = {
    val root = from.toPath
    filesUnder(from, _ => true).foreach { f =>
      val target = new File(to, root.relativize(f.toPath).toString)
      Option(target.getParentFile).foreach(_.mkdirs())
      Files.copy(f.toPath, target.toPath, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES)
    }
  }

  private def scalaFilesUnder(dir: File): Seq[File] =
    filesUnder(dir, _.getName.endsWith(".scala")).sortBy(_.getPath)

  private def isSourceFile(file: File): Boolean = {
    val name = file.getName
    name.endsWith(".scala") || name.endsWith(".java")
  }

  /** A textual scan is enough to know whether a project uses the annotation at all */
  private def mentionsCompiledJson(file: File): Boolean =
    file.isFile && new String(IO.readBytes(file), "UTF-8").contains("CompiledJson")

  private def filesUnder(dir: File, keep: File => Boolean): Seq[File] = {
    val found = scala.collection.mutable.ArrayBuffer.empty[File]
    def walk(current: File): Unit = Option(current.listFiles()).foreach(_.foreach { f =>
      if (f.isDirectory) walk(f) else if (keep(f)) found += f
    })
    if (dir.isDirectory) walk(dir)
    found.toSeq
  }

  /** A classpath entry: a jar is one file, an internal dependency's classes directory is walked */
  private def expand(file: File): Seq[File] =
    if (file.isDirectory) filesUnder(file, _ => true) else if (file.isFile) Seq(file) else Nil

  /** Path, last modified and length — enough to notice an edit, a rebuild or a re-resolution */
  private def stampOf(file: File): String = file.getPath + ":" + file.lastModified + ":" + file.length

  private def sha1(text: String): String = {
    val digest = java.security.MessageDigest.getInstance("SHA-1").digest(text.getBytes("UTF-8"))
    digest.map(b => String.format("%02x", Integer.valueOf(b.toInt & 0xff))).mkString
  }
}
