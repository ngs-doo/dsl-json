package com.dslplatform.json.codegen

import java.io.{File, PrintWriter}
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets

import com.dslplatform.json.DslJson

import scala.reflect.runtime.universe.runtimeMirror

/**
 * Build-time entry point, executed by the sbt plugin (forked JVM) or in-process by tests:
 *   Main <outDir> <classesDir> [<classesDir>...] [--unknown=ALLOW|ERROR|WARNING]
 *        [--jackson=true|false] [--jsonb=true|false] [--gson=true|false]
 *        [--annotation=IMPLICIT|EXPLICIT|NON_JAVA_OR_SCALA] [--services=<dir>] [--ignore=<ClassA,ClassB>]
 * Discovers @CompiledJson (and creator-annotated) classes, extracts shapes and emits
 * converters; annotated abstract types become mixins wired through a generated
 * MixinDescription. Scanned directories are loaded through a classloader of their own so
 * the generator does not need them on its classpath.
 *
 * `--annotation=` is Java's `dsljson.annotation` (how referenced types are handled) and the scan
 * flags are its `dsljson.jackson`/`dsljson.jsonb`.
 *
 * `--services=<dir>` writes the ServiceLoader registration for the generated converters, which
 * registers them eagerly instead of through the lazy naming-convention probe. Off by default: a
 * service file is a resource, so the build has to put its directory on the resource path.
 *
 * `--ignore=<ClassA,ClassB>` is an explicit opt-out: listed classes are filtered before extraction,
 * so they never reach the hard-error paths (unreachable @JsonCreator members, invalid converter
 * usage) — the runtime analyzers keep serving them. Names may use '.' or '$' for nesting.
 */
object Main {
  def main(args: Array[String]): Unit = {
    if (args.length < 2) {
      System.err.println("usage: Main <outDir> <classesDir> [<classesDir>...] [--unknown=ALLOW|ERROR|WARNING] [--jackson=true|false] [--jsonb=true|false] [--gson=true|false] [--annotation=IMPLICIT|EXPLICIT|NON_JAVA_OR_SCALA] [--naming=<NamingStrategy class>] [--ignore=ClassA,ClassB]")
      sys.exit(2)
    }
    val unknownMode = args.find(_.startsWith("--unknown=")).map(_.substring("--unknown=".length)).getOrElse("WARNING")
    if (!Set("ALLOW", "ERROR", "WARNING").contains(unknownMode))
      sys.error(s"invalid --unknown value: '$unknownMode' (ALLOW|ERROR|WARNING)")
    def flag(name: String, default: Boolean): Boolean =
      args.find(_.startsWith(s"--$name=")).map(_.substring(name.length + 3)).map(_.trim.toLowerCase).getOrElse(default.toString) match {
        case "true" => true
        case "false" => false
        case other => sys.error(s"invalid --$name value: '$other' (true|false)")
      }
    val usageName = args.find(_.startsWith("--annotation=")).map(_.substring("--annotation=".length).trim.toUpperCase).getOrElse(AnnotationUsage.Implicit.flag)
    val usage = usageName match {
      case AnnotationUsage.Implicit.flag => AnnotationUsage.Implicit
      case AnnotationUsage.Explicit.flag => AnnotationUsage.Explicit
      case AnnotationUsage.NonJavaOrScala.flag => AnnotationUsage.NonJavaOrScala
      case other => sys.error(s"invalid --annotation value: '$other' (${AnnotationUsage.Implicit.flag}|${AnnotationUsage.Explicit.flag}|${AnnotationUsage.NonJavaOrScala.flag})")
    }
    val scan = ScanOptions(
      jackson = flag("jackson", ScanOptions.None.jackson),
      jsonb = flag("jsonb", ScanOptions.None.jsonb),
      gson = flag("gson", ScanOptions.None.gson))
    // build wide naming strategy; a class level namingStrategy on @CompiledJson overrides it
    val defaultNaming = args.find(_.startsWith("--naming=")).map(_.substring("--naming=".length).trim).filter(_.nonEmpty)
    val servicesDir = args.find(_.startsWith("--services=")).map(_.substring("--services=".length).trim).filter(_.nonEmpty)
    val ignoredClasses = args.find(_.startsWith("--ignore=")).toList
      .flatMap(_.substring("--ignore=".length).split(','))
      .map(_.trim).filter(_.nonEmpty).map(_.replace('$', '.')).toSet
    val positional = args.filterNot(_.startsWith("--")).toList
    val outDir = new File(positional(0))
    val classDirs = positional.drop(1).map(new File(_))
    val loader = new URLClassLoader(classDirs.map(_.toURI.toURL).toArray, Main.getClass.getClassLoader)
    val scanned = ClassFileScanner.scan(classDirs, scan)
    val mirror = runtimeMirror(loader)
    // creator annotations on companion methods land in the companion's class file —
    // redirect to the model class (the companion would extract as a module converter),
    // but only when its companion actually carries the creator — case-object modules
    // share the name and keep their own discovery
    def companionHasFactory(discovered: String): Boolean =
      try { ModelShape.findFactory(mirror, Class.forName(discovered.dropRight(1), false, loader), scan).isDefined }
      catch { case _: Throwable => false }
    val (companions, models) = scanned.partition { n => n.endsWith("$") && companionHasFactory(n) }
    // ignore-list filtering happens before extraction, so a listed class never reaches the
    // hard-error paths either — the runtime analyzers keep serving it
    val (ignoredHits, candidates) =
      (models ++ companions.map(_.dropRight(1))).distinct.partition(n => ignoredClasses.contains(n.replace('$', '.')))
    ignoredHits.foreach(n =>
      println(s"[dsl-json] WARNING: converter for $n skipped: the class is in the ignore list (--ignore); runtime reflection will handle this class"))
    val loaded = candidates.flatMap { binaryName =>
      try Some((binaryName, Class.forName(binaryName, false, loader)))
      catch { case _: Throwable => None }
    }
    // standalone @JsonConverter classes: build the type-level association registry and
    // keep them out of model extraction — a converter class is not a model
    val converterRegistry = ModelShape.buildConverterRegistry(mirror, loaded.map(_._2), loader)
    val converterClasses = converterRegistry.values.map(_.fqcn).toSet

    // annotated abstract types (traits/abstract classes) get mixin wiring instead of converters;
    // enum-pattern traits belong to the runtime ScalaEnumAsTraitAnalyzer ("Name" wire) instead
    val mixins = loaded.collect { case (_, cls) if ModelShape.isMixin(mirror, cls) && !ModelShape.isSealedTraitEnum(mirror, cls) => cls }
    val mixinClasses = mixins.toSet
    // TypeSupport-style probe (like the Java processor): delegate and array types are
    // validated against a live DslJson during classification
    val probe =
      try Some(new DslJson[Any](new DslJson.Settings[Any]().includeServiceLoader(loader)))
      catch {
        case e: Throwable =>
          println(s"[dsl-json] WARNING: converter probe unavailable (${e.getMessage}); delegate types will not be validated")
          None
      }
    val errors = scala.collection.mutable.ArrayBuffer.empty[String]
    val extracted = loaded.flatMap { case (_, cls) =>
      // Java enums are not extractable shapes — their converters come from the composed
      // Java baseline (EnumAnalyzer) or the Java processor, never from codegen
      if (mixinClasses.contains(cls) || cls.isEnum || converterClasses.contains(cls.getName)) None
      else
        try {
          for {
            shape <- ModelShape.extract(mirror, cls, probe, mixinClasses, unknownMode, loader, converterRegistry, scan, usage)
            if ModelShape.checkConverters(shape, loader)
            named <- ModelShape.applyNaming(shape, loader, defaultNaming)
          } yield (cls, named)
        } catch {
          case e: CodegenErrorException =>
            errors += e.getMessage
            None
          // batch resilience: one pathological model must not kill the run — it skips
          // with a warning and runtime reflection takes over. Stack overflow is caught
          // explicitly; other fatal errors (OOM, linkage) still propagate
          case _: StackOverflowError =>
            println(s"[dsl-json] WARNING: converter for ${cls.getName} skipped: extraction overflowed the stack (recursive shape); runtime reflection will handle this class")
            None
          case scala.util.control.NonFatal(e) =>
            val detail = if (e.getMessage != null) s": ${e.getMessage}" else ""
            println(s"[dsl-json] WARNING: converter for ${cls.getName} skipped: extraction failed (${e.getClass.getSimpleName}$detail); runtime reflection will handle this class")
            None
        }
    }
    // Java-processor parity: hard errors fail the whole run before anything is emitted —
    // the forked generator exits non-zero, so the sbt build fails with the errors listed
    if (errors.nonEmpty) {
      errors.foreach(msg => println(s"[dsl-json] ERROR: $msg"))
      throw new RuntimeException(s"converter generation failed: ${errors.length} error(s)")
    }
    val implsOf = mixins.map(m => m -> extracted.collect { case (cls, shape) if ModelShape.implements(m, cls) => shape })
    // generic classes are emitted as ConverterFactory-based converters and can be mixin
    // participants: the wiring serves erased values ($type dispatch and the instance-class
    // match are manifest-free) through Object-filled factories, gated on an Object converter
    val wiredImplsOf = implsOf
    val wiredParticipants = wiredImplsOf.flatMap(_._2).map(_.binaryName).toSet
    // annotation strings may use slashes or '$' for nesting — match on the normalized name
    def normalizedName(n: String): String = n.replace('/', '.').replace('$', '.')
    val byNormalizedName = loaded.iterator.map { case (_, cls) => normalizedName(cls.getName) -> cls }.toMap
    val emitted = scala.collection.mutable.ArrayBuffer.empty[File]
    var generated = 0
    extracted.foreach { case (_, shape) =>
      emitted += ScalaCodeGenerator.emit(shape, outDir, wiredParticipants.contains(shape.binaryName))
      generated += 1
    }
    // re-extracted with the full context rather than reused from the reference-mode shapes,
    // which skip converter defaults
    if (usage == AnnotationUsage.Implicit) {
      val annotated = extracted.map(_._2.binaryName).toSet
      val referenced = ModelShape.referencedShapes(extracted.map(_._2))
        .filterNot(s => annotated.contains(s.binaryName) || ignoredClasses.contains(s.binaryName.replace('$', '.')))
      referenced.foreach { ref =>
        // nested classes carry '$' in the binary name
        val cls = try Some(Class.forName(ref.binaryName, false, loader)) catch { case _: Throwable => None }
        val refShape: Option[CaseClassShape] = cls.flatMap(c =>
          try ModelShape.extract(mirror, c, probe, mixinClasses, unknownMode, loader, converterRegistry, scan)
            .filter(s => !mixinClasses.contains(c) && !c.isEnum)
            .flatMap(s => ModelShape.applyNaming(s, loader, defaultNaming))
          catch {
            case e: CodegenErrorException =>
              println(s"[dsl-json] WARNING: implicit converter for ${ref.binaryName} skipped: ${e.getMessage}; runtime reflection will handle this class")
              None
            case scala.util.control.NonFatal(e) =>
              println(s"[dsl-json] WARNING: implicit converter for ${ref.binaryName} skipped: extraction failed (${e.getClass.getSimpleName}); runtime reflection will handle this class")
              None
        })
        refShape match {
          case Some(shape) =>
            emitted += ScalaCodeGenerator.emit(shape, outDir, wiredParticipants.contains(shape.binaryName))
            generated += 1
          case None =>
            println(s"[dsl-json] WARNING: implicit converter for ${ref.binaryName} skipped: not an extractable shape; runtime reflection will handle this class")
        }
      }
      if (referenced.nonEmpty) println(s"[dsl-json] implicit discovery: ${referenced.length} referenced type(s) considered")
    }
    wiredImplsOf.foreach { case (mixinCls, impls) =>
      if (impls.isEmpty) println(s"[dsl-json] WARNING: mixin ${mixinCls.getName} has no supported @CompiledJson implementations; skipped")
      else {
        val opts = ModelShape.mixinOptions(mirror, mixinCls)
        // deserializeAs mirrors the Java processor: target must be concrete, assignable and
        // extracted; anything else warns and falls back to the normal $type wiring
        val target = opts.deserializeAs.flatMap(raw => byNormalizedName.get(normalizedName(raw)))
        if (opts.deserializeAs.isDefined && target.isEmpty)
          println(s"[dsl-json] WARNING: deserializeAs target '${opts.deserializeAs.get}' for mixin ${mixinCls.getName} has no generated converter; add @CompiledJson to the target type, ignoring deserializeAs")
        val validated = target.filter { t =>
          val concrete = !t.isInterface && !java.lang.reflect.Modifier.isAbstract(t.getModifiers)
          val assignable = mixinCls.isAssignableFrom(t)
          val extractedImpl = impls.exists(_.binaryName == t.getName)
          if (!concrete) println(s"[dsl-json] WARNING: deserializeAs target ${t.getName} for mixin ${mixinCls.getName} must be concrete; ignoring deserializeAs")
          if (concrete && !assignable) println(s"[dsl-json] WARNING: deserializeAs target ${t.getName} is not assignable to ${mixinCls.getName}; ignoring deserializeAs")
          if (concrete && assignable && !extractedImpl) println(s"[dsl-json] WARNING: deserializeAs target ${t.getName} for mixin ${mixinCls.getName} has no extractable shape; ignoring deserializeAs")
          concrete && assignable && extractedImpl
        }
        val targetName = validated.map(t => t.getName.replace('$', '.'))
        // MixinDescription rejects an empty or quote-bearing discriminator and embeds it raw
        // into the objectStart prefix, so anything outside printable ASCII would emit invalid JSON
        val discriminator = opts.discriminator.filter { d =>
          val chars = d.nonEmpty && d.forall(c => c >= 32 && c <= 126 && c != '"' && c != '\\')
          if (!chars) println(s"[dsl-json] WARNING: invalid discriminator '$d' for mixin ${mixinCls.getName}; using the default $$type")
          chars
        }.filter { d =>
          val conflict = impls.exists(_.fields.exists(f => f.jsonName == d || f.altNames.contains(d)))
          if (conflict) println(s"[dsl-json] WARNING: discriminator '$d' collides with a property of an implementation of ${mixinCls.getName}; using the default $$type")
          !conflict
        }
        // name aliases must stay unique across implementations, or $type dispatch is ambiguous
        val duplicateAlias = impls.groupBy(i => i.deserializeName.getOrElse(i.binaryName)).exists(_._2.size > 1)
        if (duplicateAlias) println(s"[dsl-json] WARNING: duplicate deserialization names for mixin ${mixinCls.getName}; falling back to type names")
        if (opts.typeSignature.contains("EXCLUDE") && targetName.isEmpty)
          println(s"[dsl-json] WARNING: TypeSignature.EXCLUDE without deserializeAs makes mixin ${mixinCls.getName} write-only; it can be serialized without '$$type' but never deserialized")
        emitted += ScalaCodeGenerator.emitMixin(MixinShape(mixinCls.getName, impls, targetName, discriminator, opts.typeSignature, !duplicateAlias), outDir)
        generated += 1
      }
    }
    val skipped = candidates.length - generated
    println(s"[dsl-json] generated $generated converter(s) from ${candidates.length} annotated class(es)" +
      (if (skipped > 0) s", $skipped skipped (see warnings above)" else ""))
    servicesDir.foreach(writeServiceFile(_, emitted, outDir))
  }

  /**
   * Rewritten every run, so a model that stopped generating drops out. Names come from the
   * emitted paths — nested (`$`) converters listed exactly as `Class.forName` sees them.
   */
  private def writeServiceFile(dir: String, emitted: scala.collection.Iterable[File], outDir: File): Unit = {
    val services = new File(new File(dir, "META-INF"), "services")
    services.mkdirs()
    val file = new File(services, "com.dslplatform.json.Configuration")
    val pw = new PrintWriter(file, StandardCharsets.UTF_8.name())
    val names = emitted.map(f => configurationName(f, outDir)).toList
    try names.foreach(pw.println) finally pw.close()
    println(s"[dsl-json] registered ${names.length} configuration(s) in ${file}")
  }

  private def configurationName(file: File, outDir: File): String = {
    val rel = outDir.toPath.relativize(file.toPath).toString
    rel.substring(0, rel.length - ".scala".length).replace(File.separatorChar, '.')
  }
}
