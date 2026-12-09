package com.dslplatform.json.codegen

import java.io.File
import java.net.URLClassLoader

import com.dslplatform.json.DslJson

import scala.reflect.runtime.universe.runtimeMirror

/**
 * Build-time entry point, executed by the sbt plugin (forked JVM) or in-process by tests:
 *   Main <outDir> <classesDir> [<classesDir>...]
 * Discovers @CompiledJson (and creator-annotated) classes, extracts shapes and emits
 * converters; annotated abstract types become mixins wired through a generated
 * MixinDescription. Scanned directories are loaded through a classloader of their own so
 * the generator does not need them on its classpath.
 */
object Main {
  def main(args: Array[String]): Unit = {
    if (args.length < 2) {
      System.err.println("usage: Main <outDir> <classesDir> [<classesDir>...]")
      sys.exit(2)
    }
    // --unknown=ALLOW|ERROR|WARNING — the Java processor's UnknownTypes setting; the
    // default WARNING keeps the runtime-reflection fallback (warn + skip the class)
    val unknownMode = args.find(_.startsWith("--unknown=")).map(_.substring("--unknown=".length)).getOrElse("WARNING")
    if (!Set("ALLOW", "ERROR", "WARNING").contains(unknownMode))
      sys.error(s"invalid --unknown value: '$unknownMode' (ALLOW|ERROR|WARNING)")
    val positional = args.filterNot(_.startsWith("--")).toList
    val outDir = new File(positional(0))
    val classDirs = positional.drop(1).map(new File(_))
    val loader = new URLClassLoader(classDirs.map(_.toURI.toURL).toArray, Main.getClass.getClassLoader)
    val scanned = ClassFileScanner.scan(classDirs)
    val mirror = runtimeMirror(loader)
    // creator annotations on companion methods land in the companion's class file —
    // redirect to the model class (the companion would extract as a module converter),
    // but only when its companion actually carries the creator — case-object modules
    // share the name and keep their own discovery
    def companionHasFactory(discovered: String): Boolean =
      try { ModelShape.findFactory(mirror, Class.forName(discovered.dropRight(1), false, loader)).isDefined }
      catch { case _: Throwable => false }
    val (companions, models) = scanned.partition { n => n.endsWith("$") && companionHasFactory(n) }
    val candidates = (models ++ companions.map(_.dropRight(1))).distinct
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
            shape <- ModelShape.extract(mirror, cls, probe, mixinClasses, unknownMode, loader, converterRegistry)
            if ModelShape.checkConverters(shape, loader)
            named <- ModelShape.applyNaming(shape, loader)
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
    var generated = 0
    extracted.foreach { case (_, shape) =>
      ScalaCodeGenerator.emit(shape, outDir, wiredParticipants.contains(shape.binaryName))
      generated += 1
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
        // the discriminator must be JSON-safe and must not collide with implementation
        // properties, or MixinDescription cannot consume it as the first field
        val discriminator = opts.discriminator.filter { d =>
          val chars = d.forall(c => c >= 32 && c <= 126 && c != '"' && c != '\\')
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
        ScalaCodeGenerator.emitMixin(MixinShape(mixinCls.getName, impls, targetName, discriminator, opts.typeSignature, !duplicateAlias), outDir)
        generated += 1
      }
    }
    val skipped = candidates.length - generated
    println(s"[dsl-json] generated $generated converter(s) from ${candidates.length} annotated class(es)" +
      (if (skipped > 0) s", $skipped skipped (see warnings above)" else ""))
  }
}
