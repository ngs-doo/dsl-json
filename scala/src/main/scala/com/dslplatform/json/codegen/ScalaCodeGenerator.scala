package com.dslplatform.json.codegen

import java.io.{File, PrintWriter}
import java.nio.charset.StandardCharsets

/**
 * Emits Scala source for compile-time converters, named by the convention DslJson's
 * ExternalConverterAnalyzer looks up: <package>._<Simple>_DslJsonConverter implementing
 * Configuration. The emitted code mirrors the Java annotation processor: attribute
 * loops, constructor-based (case classes) or no-arg-ctor + setter reads (plain
 * classes), the same omitDefaults/omitNulls write semantics, OBJECT/ARRAY/dual formats
 * and generic ConverterFactory converters. Null semantics follow
 * @JsonAttribute(nullable): unset is strict, true passes through, false coerces to the
 * type default. Delegate types resolve through the DslJson instance at configure time;
 * unsupported shapes are skipped with a warning — runtime reflection takes over.
 */
object ScalaCodeGenerator {

  def emit(shape: CaseClassShape, outDir: File, mixinParticipant: Boolean = false): File = {
    val simpleBinary = shape.binaryName.substring(shape.binaryName.lastIndexOf('.') + 1)
    val converterName = s"_${simpleBinary}_DslJsonConverter"
    val pkgDir = if (shape.packageName.isEmpty) outDir else new File(outDir, shape.packageName.replace('.', File.separatorChar))
    pkgDir.mkdirs()
    val file = new File(pkgDir, s"$converterName.scala")
    val pw = new PrintWriter(file, StandardCharsets.UTF_8.name())
    try pw.println(build(shape, converterName, mixinParticipant)) finally pw.close()
    file
  }

  def emitMixin(mixin: MixinShape, outDir: File): File = {
    val simpleBinary = mixin.binaryName.substring(mixin.binaryName.lastIndexOf('.') + 1)
    val converterName = s"_${simpleBinary}_DslJsonConverter"
    val packageName = mixinPackageName(mixin.binaryName)
    val pkgDir = if (packageName.isEmpty) outDir else new File(outDir, packageName.replace('.', File.separatorChar))
    pkgDir.mkdirs()
    val file = new File(pkgDir, s"$converterName.scala")
    val pw = new PrintWriter(file, StandardCharsets.UTF_8.name())
    try pw.println(buildMixin(mixin, converterName)) finally pw.close()
    file
  }

  private def mixinPackageName(binaryName: String): String = {
    val idx = binaryName.lastIndexOf('.')
    if (idx == -1) "" else binaryName.substring(0, idx)
  }

  /** FQN of a participant's generated Configuration class — the home of its mixin factories. */
  private def mixinConverterRef(binaryName: String): String = {
    val idx = binaryName.lastIndexOf('.')
    val name = s"_${binaryName.substring(idx + 1)}_DslJsonConverter"
    if (idx == -1) s"_root_.$name" else s"${binaryName.substring(0, idx)}.$name"
  }

  /**
   * Wiring for one mixin over the participants' FormatConverters (Java runtime classes
   * reused). A resolved `deserializeAs` target switches to write-only (MixinWriter);
   * participants whose delegates fail to resolve at configure time are dropped — an
   * all-null set registers nothing (the runtime rejects empty arrays).
   */
  private[codegen] def buildMixin(mixin: MixinShape, converterName: String): String = {
    val fq = mixin.binaryName.replace('$', '.')
    val packageName = mixinPackageName(mixin.binaryName)
    // EXCLUDE without a target leaves the mixin unreadable; a registering reader that fails
    // fast keeps consumer wiring generatable while writes keep working
    val writeOnly = mixin.deserializeAs.isDefined || mixin.typeSignature.contains("EXCLUDE")
    val sb = new StringBuilder
    if (packageName.nonEmpty) sb.append(s"package $packageName\n\n")
    sb.append(s"class $converterName extends com.dslplatform.json.Configuration {\n")
    if (!writeOnly) {
      sb.append(s"  class StrictReader(private val description: com.dslplatform.json.runtime.MixinDescription[$fq]) extends com.dslplatform.json.JsonReader.ReadObject[$fq] {\n")
      sb.append(s"    override def read(reader: com.dslplatform.json.JsonReader[_]): $fq = {\n")
      sb.append("      if (reader.wasNull()) throw reader.newParseError(\"Expecting '{' for object start\")\n")
      sb.append(s"      description.read(reader)\n")
      sb.append(s"    }\n")
      sb.append(s"  }\n\n")
    }
    sb.append("  override def configure(json: com.dslplatform.json.DslJson[_]): Unit = {\n")
    // a generic class needs its existential class token — bare classOf of a generic class
    // does not compile
    def classOfExpr(name: String): String =
      mixin.implementations.find(i => valueRef(i) == name) match {
        case Some(i) if i.typeParameters.nonEmpty => s"classOf[$name[${i.typeParameters.map(_ => "_").mkString(", ")}]]"
        case _ => s"classOf[$name]"
      }
    val parts = mixin.implementations.zipWithIndex.map { case (impl, i) =>
      // a module participant registers under its singleton type — classOf[models.TCents.type]
      // is the module class the participant converter registers under
      val implFq = valueRef(impl) + (if (impl.isModule) ".type" else "")
      val implTargs = if (impl.typeParameters.nonEmpty) s"[${impl.typeParameters.map(_ => "_").mkString(", ")}]" else ""
      val ref = mixinConverterRef(impl.binaryName)
      val hasObject = impl.formats.isEmpty || impl.formats.contains("OBJECT")
      val hasArray = impl.formats.contains("ARRAY")
      // OBJECT-only participants must be object-first: MixinDescription picks the write path
      // on isObjectFormatFirst and would hit a null array converter otherwise
      val objectFirst = impl.formats.isEmpty || impl.formats.headOption.contains("OBJECT")
      val obj = s"p${i}o"
      val arr = s"p${i}a"
      if (hasObject) sb.append(s"    val $obj = new $ref().mixinObjectFormat(json)\n")
      if (hasArray) sb.append(s"    val $arr = new $ref().mixinArrayFormat(json)\n")
      val objArg = if (hasObject) obj else "null"
      val arrArg = if (hasArray) arr else "null"
      val ofArg = if (hasObject && objectFirst) "true" else "false"
      val cond = Seq(if (hasObject) Some(s"$obj != null") else None, if (hasArray) Some(s"$arr != null") else None).flatten
      // the module wire name drops the trailing '$' of the module binary name
      val implWireName = if (impl.isModule) valueRef(impl) else impl.binaryName
      val typeName = if (mixin.nameAliases) impl.deserializeName.getOrElse(implWireName) else implWireName
      s"""      if (${cond.mkString(" && ")}) Some(new com.dslplatform.json.runtime.FormatDescription(classOf[$implFq$implTargs], $objArg, $arrArg, $ofArg, ${strLit(typeName)}, json).asInstanceOf[com.dslplatform.json.runtime.FormatDescription[$fq]]) else None"""
    }
    sb.append(s"    val descs = List[Option[com.dslplatform.json.runtime.FormatDescription[$fq]]](\n")
    sb.append(parts.mkString(",\n"))
    sb.append("\n    ).flatten\n")
    if (writeOnly) {
      sb.append("    if (descs.nonEmpty) {\n")
      sb.append(s"      val writer = new com.dslplatform.json.runtime.MixinWriter(classOf[$fq], json, descs.toArray)\n")
      sb.append(s"      json.registerWriter(classOf[$fq], writer)\n")
      sb.append("    }\n")
      mixin.deserializeAs match {
        case Some(target) =>
          // the reader is resolved through the registry so any target format (including dual)
          // aliases correctly; null means its own converter was gated off
          sb.append(s"    val targetReader = json.tryFindReader(${classOfExpr(target)}).asInstanceOf[com.dslplatform.json.JsonReader.ReadObject[$fq]]\n")
          sb.append(s"    if (targetReader != null) json.registerReader(classOf[$fq], targetReader)\n")
        case None =>
          sb.append(s"    json.registerReader(classOf[$fq], new com.dslplatform.json.JsonReader.ReadObject[$fq] {\n")
          sb.append(s"""      override def read(reader: com.dslplatform.json.JsonReader[_]): $fq = throw new com.dslplatform.json.ConfigurationException("Unable to find reader for $fq: write-only mixin (typeSignature = EXCLUDE without deserializeAs); add deserializeAs to enable deserialization")\n""")
          sb.append("    })\n")
      }
    } else {
      val discArg = mixin.discriminator.map(d => s"""${strLit(d)}, """).getOrElse("")
      sb.append("    if (descs.nonEmpty) {\n")
      sb.append(s"      val description = new com.dslplatform.json.runtime.MixinDescription(classOf[$fq], json, ${discArg}descs.toArray)\n")
      sb.append(s"      json.registerReader(classOf[$fq], new StrictReader(description))\n")
      sb.append(s"      json.registerWriter(classOf[$fq], description)\n")
      sb.append("    }\n")
    }
    sb.append("  }\n}\n")
    sb.toString()
  }

  /**
   * Scala value reference for a shape's type: a module's binary name ends with '$'
   * (models.TCents$) — the object reference drops it; inner '$' (nesting) becomes '.'.
   * Type positions use the singleton type (build()'s typeFq appends `.type`).
   */
  private def valueRef(shape: CaseClassShape): String =
    (if (shape.isModule) shape.binaryName.dropRight(1) else shape.binaryName).replace('$', '.')

  private[codegen] def build(shape: CaseClassShape, converterName: String, mixinParticipant: Boolean = false): String = {
    val fq = valueRef(shape)
    // type positions: a module's type is its singleton type (models.TCents.type)
    val typeFq = if (shape.isModule) s"$fq.type" else fq
    val simple = shape.scalaName
    // Keep '$' (not '.') so inner-class reader/writer names stay valid Scala references.
    val declName = shape.binaryName.substring(shape.binaryName.lastIndexOf('.') + 1)
    val hasObject = shape.formats.isEmpty || shape.formats.contains("OBJECT")
    val hasArray = shape.formats.contains("ARRAY")
    val dual = hasObject && hasArray
    // instance-reuse binding: plain classes with a no-arg ctor and setter-bound properties
    // (the shape the runtime registers binders for), OBJECT format only
    val bindable = bindsInstance(shape) && !dual && !hasArray
    // delegate types (nested, Option, collections, maps), deduplicated by emitted Java type expression
    val delegates = shape.fields.map(_.kind).filter(isDelegate).distinctBy(javaTypeExpr)
    val delegateIndex: Map[String, Int] = delegates.map(javaTypeExpr).zipWithIndex.toMap

    val sb = new StringBuilder
    // a default-package model has no package clause to emit (the mixin path guards the same case)
    if (shape.packageName.nonEmpty) sb.append(s"package ${shape.packageName}\n\n")

    if (shape.typeParameters.nonEmpty) {
      emitGeneric(sb, shape, converterName, typeFq, delegates, delegateIndex, mixinParticipant)
      return sb.toString()
    }

    // ---- Configuration class ----
    sb.append(s"class $converterName extends com.dslplatform.json.Configuration {\n")
    sb.append("  override def configure(json: com.dslplatform.json.DslJson[_]): Unit = {\n")
    // lazy delegates are resolved by the converter classes, not here — the re-entrancy guard
    val eager = delegates.zipWithIndex.filterNot { case (k, _) => isLazyDelegate(k) }
    eager.foreach { case (k, i) =>
      val t = scalaTypeName(k)
      val expr = javaTypeExpr(k)
      sb.append(s"    val delegateReader$i: com.dslplatform.json.JsonReader.ReadObject[$t] = ${delegateLookup(k, expr, reading = true)}.asInstanceOf[com.dslplatform.json.JsonReader.ReadObject[$t]]\n")
      sb.append(s"    val delegateWriter$i: com.dslplatform.json.JsonWriter.WriteObject[$t] = ${delegateLookup(k, expr, reading = false)}.asInstanceOf[com.dslplatform.json.JsonWriter.WriteObject[$t]]\n")
    }
    // a class resolving lazy delegates itself takes json as well
    val readerArgs = eager.map { case (_, i) => s"delegateReader$i" }.mkString(", ")
    val readerCtor = {
      val args = (if (hasLazyDelegates(delegates)) Seq("json") else Nil) ++ (if (readerArgs.nonEmpty) Seq(readerArgs) else Nil)
      if (args.isEmpty) "" else s"(${args.mkString(", ")})"
    }
    val conds = eager.map { case (_, i) => s"delegateReader$i != null && delegateWriter$i != null" }
    val writerArgs = eager.map { case (_, i) => s"delegateWriter$i" }.mkString(", ")
    if (dual) {
      // both formats: register a FormatDescription dispatching on '{' / '[' like the Java processor does
      val gate = conds.nonEmpty
      if (gate) sb.append(s"    if (${conds.mkString(" && ")}) {\n")
      val pad = if (gate) "      " else "    "
      val extra = if (gate) s", $readerArgs, $writerArgs" else ""
      sb.append(s"${pad}val objectConverter = new TObjectFormatConverter(json$extra)\n")
      sb.append(s"${pad}val arrayConverter = new TArrayFormatConverter(json$extra)\n")
      val objectFirst = if (shape.formats.headOption.contains("OBJECT")) "true" else "false"
      val selfAlias = shape.deserializeName.getOrElse(simple)
      sb.append(s"""${pad}val description = new com.dslplatform.json.runtime.FormatDescription(classOf[$typeFq], objectConverter, arrayConverter, $objectFirst, ${strLit(selfAlias)}, json)\n""")
      sb.append(s"${pad}json.registerReader(classOf[$typeFq], description)\n")
      sb.append(s"${pad}json.registerWriter(classOf[$typeFq], description)\n")
      if (gate) sb.append("    }\n")
    } else if (eager.isEmpty) {
      if (bindable) {
        // instance reuse: the reader doubles as the binder (Java's FormatConverter +
        // BindObject pattern) — reader.next(Type, instance) binds into the given instance
        sb.append(s"    val __reader = new ${declName}Reader$readerCtor\n")
        sb.append(s"    json.registerReader(classOf[$typeFq], __reader)\n")
        sb.append(s"    json.registerBinder(classOf[$typeFq], __reader)\n")
      } else sb.append(s"    json.registerReader(classOf[$typeFq], new ${declName}Reader$readerCtor)\n")
      sb.append(s"    json.registerWriter(classOf[$typeFq], new ${declName}Writer(json))\n")
    } else {
      sb.append(s"    if (${conds.mkString(" && ")}) {\n")
      if (bindable) {
        sb.append(s"      val __reader = new ${declName}Reader$readerCtor\n")
        sb.append(s"      json.registerReader(classOf[$typeFq], __reader)\n")
        sb.append(s"      json.registerBinder(classOf[$typeFq], __reader)\n")
      } else {
        sb.append(s"      json.registerReader(classOf[$typeFq], new ${declName}Reader$readerCtor)\n")
      }
      sb.append(s"      json.registerWriter(classOf[$typeFq], new ${declName}Writer(json${if (writerArgs.nonEmpty) s", $writerArgs" else ""}))\n")
      sb.append("    }\n")
    }
    if (dual) {
      // nested inside the Configuration class so same-package models don't collide (like Java's inner classes)
      sb.append("  }\n")
      if (mixinParticipant) emitMixinFactories(sb, shape, typeFq, delegates)
      val nested = new StringBuilder
      emitObjectFormatConverter(nested, shape, typeFq, delegates, delegateIndex)
      emitArrayFormatConverter(nested, shape, typeFq, delegates, delegateIndex)
      nested.toString.split("\n", -1).foreach { line =>
        if (line.nonEmpty) sb.append("  ").append(line).append("\n")
      }
      sb.append("}\n")
    } else {
      sb.append("  }\n")
      if (mixinParticipant) {
        emitMixinFactories(sb, shape, typeFq, delegates)
        // participants need their FormatConverter even when single-format — the mixin
        // wiring builds its MixinDescription entries from them
        val nested = new StringBuilder
        if (hasObject) emitObjectFormatConverter(nested, shape, typeFq, delegates, delegateIndex)
        if (hasArray) emitArrayFormatConverter(nested, shape, typeFq, delegates, delegateIndex)
        nested.toString.split("\n", -1).foreach { line =>
          if (line.nonEmpty) sb.append("  ").append(line).append("\n")
        }
      }
      sb.append("}\n\n")
      if (hasArray) {
        emitArrayReader(sb, shape, typeFq, declName, delegates, delegateIndex)
        emitArrayWriter(sb, shape, typeFq, declName, delegates, delegateIndex)
      } else {
        emitObjectReader(sb, shape, typeFq, declName, delegates, delegateIndex, bindable)
        emitObjectWriter(sb, shape, typeFq, declName, delegates, delegateIndex)
      }
    }
    sb.toString()
  }

  /**
   * Factory methods for the mixin wiring: each resolves the participant's own delegates and
   * gates on them, returning the nested FormatConverter or null. Resolution stays in the
   * participant's file, so the trait's wiring only assembles.
   */
  private def emitMixinFactories(sb: StringBuilder, shape: CaseClassShape, fq: String, delegates: Seq[FieldKind]): Unit = {
    val hasObject = shape.formats.isEmpty || shape.formats.contains("OBJECT")
    val hasArray = shape.formats.contains("ARRAY")
    val eager = delegates.zipWithIndex.filterNot { case (k, _) => isLazyDelegate(k) }
    val args = (eager.map { case (_, i) => s"delegateReader$i" } ++ eager.map { case (_, i) => s"delegateWriter$i" }).mkString(", ")
    val conds = eager.map { case (_, i) => s"delegateReader$i != null && delegateWriter$i != null" }
    def factory(name: String, converter: String): Unit = {
      sb.append(s"  def $name(json: com.dslplatform.json.DslJson[_]): com.dslplatform.json.runtime.FormatConverter[$fq] = {\n")
      eager.foreach { case (k, i) =>
        val t = scalaTypeName(k)
        val expr = javaTypeExpr(k)
        sb.append(s"    val delegateReader$i: com.dslplatform.json.JsonReader.ReadObject[$t] = ${delegateLookup(k, expr, reading = true)}.asInstanceOf[com.dslplatform.json.JsonReader.ReadObject[$t]]\n")
        sb.append(s"    val delegateWriter$i: com.dslplatform.json.JsonWriter.WriteObject[$t] = ${delegateLookup(k, expr, reading = false)}.asInstanceOf[com.dslplatform.json.JsonWriter.WriteObject[$t]]\n")
      }
      if (conds.isEmpty) sb.append(s"    new $converter(json)\n")
      else sb.append(s"    if (${conds.mkString(" && ")}) new $converter(json, $args) else null\n")
      sb.append("  }\n")
    }
    if (hasObject) factory("mixinObjectFormat", "TObjectFormatConverter")
    if (hasArray) factory("mixinArrayFormat", "TArrayFormatConverter")
  }

  /**
   * Emission for generic case classes: a nested ConverterFactory registered for both
   * directions (Java's factoryForGenericConverter parity). A ParameterizedType manifest
   * gets a converter specialized on its actual type arguments; a raw-class manifest gets
   * Object-filled arguments gated on an Object converter. Unresolvable delegates fail
   * converter construction — the factory turns that into null and DslJson falls through
   * to the runtime analyzers. Formats: OBJECT-only, ARRAY-only (direct) and dual (per-
   * manifest FormatDescription dispatching on '{' / '['; writes go to the primary format).
   */
  private def emitGeneric(sb: StringBuilder, shape: CaseClassShape, converterName: String, fq: String, delegates: Seq[FieldKind], delegateIndex: Map[String, Int], mixinParticipant: Boolean): Unit = {
    val targs = shape.typeParameters.map(_ => "_").mkString(", ")
    sb.append(s"class $converterName extends com.dslplatform.json.Configuration {\n")
    sb.append("  override def configure(json: com.dslplatform.json.DslJson[_]): Unit = {\n")
    sb.append("    val factory = new ConverterFactory\n")
    sb.append("    json.registerReaderFactory(factory.asInstanceOf[com.dslplatform.json.DslJson.ConverterFactory[com.dslplatform.json.JsonReader.ReadObject[_]]])\n")
    sb.append("    json.registerWriterFactory(factory.asInstanceOf[com.dslplatform.json.DslJson.ConverterFactory[com.dslplatform.json.JsonWriter.WriteObject[_]]])\n")
    sb.append("  }\n\n")
    sb.append("  private class ConverterFactory extends com.dslplatform.json.DslJson.ConverterFactory[java.lang.Object] {\n")
    sb.append("    override def tryCreate(manifest: java.lang.reflect.Type, json: com.dslplatform.json.DslJson[_]): java.lang.Object = manifest match {\n")
    sb.append("      case pt: java.lang.reflect.ParameterizedType =>\n")
    sb.append(s"        if (pt.getRawType == classOf[$fq[$targs]]) createConverter(json, manifest, pt.getActualTypeArguments) else null\n")
    sb.append("      case _ =>\n")
    sb.append(s"        if (manifest == classOf[$fq[$targs]]) {\n")
    sb.append("          // raw class lookup: unknown arguments are filled with Object, gated on an Object converter existing\n")
    val unknownArgs = List.fill(shape.typeParameters.length)("classOf[Object]").mkString(", ")
    sb.append(s"          val unknownArgs = Array[java.lang.reflect.Type]($unknownArgs)\n")
    sb.append("          if (json.tryFindReader(classOf[Object]) != null && json.tryFindWriter(classOf[Object]) != null) createConverter(json, manifest, unknownArgs) else null\n")
    sb.append("        } else null\n")
    sb.append("    }\n\n")
    sb.append("    private def createConverter(json: com.dslplatform.json.DslJson[_], manifest: java.lang.reflect.Type, actualTypes: Array[java.lang.reflect.Type]): java.lang.Object =\n")
    sb.append("      try\n")
    val hasArray = shape.formats.contains("ARRAY")
    val hasObject = shape.formats.isEmpty || shape.formats.contains("OBJECT")
    if (hasObject && hasArray) {
      // dual: a per-manifest FormatDescription dispatching on '{' / '[' — writes go to
      // the primary format, mirroring the non-generic dual registration
      val objectFirst = if (shape.formats.headOption.contains("OBJECT")) "true" else "false"
      val selfAlias = shape.deserializeName.getOrElse(shape.scalaName)
      sb.append(s"""        new com.dslplatform.json.runtime.FormatDescription(manifest, new TObjectFormatConverter(json, actualTypes), new TArrayFormatConverter(json, actualTypes), $objectFirst, ${strLit(selfAlias)}, json)
""")
    } else if (hasArray) {
      // ARRAY-only: the array converter serves the lookup directly (no dispatch), like
      // the non-generic ARRAY path — no allowArrayFormat requirement
      sb.append("        new TArrayFormatConverter(json, actualTypes)\n")
    } else {
      sb.append("        new TObjectFormatConverter(json, actualTypes)\n")
    }
    sb.append("      catch { case _: com.dslplatform.json.ConfigurationException => null } // delegate unresolvable — runtime reflection takes over\n")
    sb.append("  }\n\n")
    val nested = new StringBuilder
    emitObjectFormatConverter(nested, shape, fq, delegates, delegateIndex, generic = true)
    if (hasArray) emitArrayFormatConverter(nested, shape, fq, delegates, delegateIndex, generic = true)
    nested.toString.split("\n", -1).foreach { line =>
      if (line.nonEmpty) sb.append("  ").append(line).append("\n")
    }
    if (mixinParticipant) emitGenericMixinFactories(sb, shape, fq)
    sb.append("}\n")
  }

  /**
   * Mixin wiring factories for generic participants: `$type` dispatch is manifest-free
   * (erasure), so the participant serves Object-filled delegates gated on an Object
   * converter. Without one it drops out of the wiring (an all-dropped trait stays
   * unregistered) and runtime reflection takes over.
   */
  private def emitGenericMixinFactories(sb: StringBuilder, shape: CaseClassShape, fq: String): Unit = {
    val targs = shape.typeParameters.map(_ => "_").mkString(", ")
    val unknownArgs = List.fill(shape.typeParameters.length)("classOf[Object]").mkString(", ")
    val hasObject = shape.formats.isEmpty || shape.formats.contains("OBJECT")
    val hasArray = shape.formats.contains("ARRAY")
    def factory(name: String, converter: String): Unit = {
      sb.append(s"  def $name(json: com.dslplatform.json.DslJson[_]): com.dslplatform.json.runtime.FormatConverter[$fq[$targs]] = {\n")
      sb.append("    if (json.tryFindReader(classOf[Object]) != null && json.tryFindWriter(classOf[Object]) != null) {\n")
      sb.append(s"      try new $converter(json, Array[java.lang.reflect.Type]($unknownArgs))\n")
      sb.append("      catch { case _: com.dslplatform.json.ConfigurationException => null } // delegate unresolvable — the participant drops out\n")
      sb.append("    } else null\n")
      sb.append("  }\n")
    }
    if (hasObject) factory("mixinObjectFormat", "TObjectFormatConverter")
    if (hasArray) factory("mixinArrayFormat", "TArrayFormatConverter")
  }

  // ---- object format reader ----

  private def emitObjectReader(sb: StringBuilder, shape: CaseClassShape, fq: String, simple: String, delegates: Seq[FieldKind], delegateIndex: Map[String, Int], bindable: Boolean): Unit = {
    val readerParams = readerClassParams(delegates)
    val withBind = if (bindable) s" with com.dslplatform.json.JsonReader.BindObject[$fq]" else ""
    sb.append(s"class ${simple}Reader(${if (readerParams.isEmpty) "" else readerParams}) extends com.dslplatform.json.JsonReader.ReadObject[$fq]$withBind {\n")
    sb.append(lazyDelegateDecls(delegates, "  "))
    if (bindable) {
      // Java's FormatConverter pattern: read binds into a fresh instance, bind fills the
      // given one — the property loop is shared (objectParseBody in bind mode)
      sb.append(s"  override def read(reader: com.dslplatform.json.JsonReader[_]): $fq = {\n")
      sb.append(s"    bind(reader, new $fq())\n")
      sb.append("  }\n\n")
      sb.append(s"  override def bind(reader: com.dslplatform.json.JsonReader[_], inst: $fq): $fq = {\n")
      sb.append("    if (reader.last() != '{') throw reader.newParseError(\"Expecting '{' for object start\")\n")
      sb.append("    reader.getNextToken()\n")
      objectParseBody(sb, shape, fq, delegateIndex, bindMode = true)
      sb.append("  }\n}\n\n")
    } else {
      sb.append(s"  override def read(reader: com.dslplatform.json.JsonReader[_]): $fq = {\n")
      sb.append("    if (reader.last() != '{') throw reader.newParseError(\"Expecting '{' for object start\")\n")
      sb.append("    reader.getNextToken()\n")
      objectParseBody(sb, shape, fq, delegateIndex)
      sb.append("  }\n}\n\n")
    }
  }

  /**
   * Instance-reuse (bind) support: plain classes with a no-arg ctor and setter-bound
   * properties — the shape the runtime analyzer registers binders for. Case classes,
   * modules, generics and ctor/factory/creator/builder construction cannot rebind an
   * existing instance and stay reader-only.
   */
  private def bindsInstance(shape: CaseClassShape): Boolean =
    !shape.isCase && !shape.isModule && shape.typeParameters.isEmpty && shape.ctorArgs.isEmpty &&
      shape.factory.isEmpty && shape.creatorArgs.isEmpty && shape.builder.isEmpty

  /** The name-driven object parse: vars, bindAttr chain, mandatory check and construction. */
  private def objectParseBody(sb: StringBuilder, shape: CaseClassShape, fq: String, delegateIndex: Map[String, Int], bindMode: Boolean = false): Unit = {
    // plain classes never infer mandatory (no constructor parameters) — their
    // explicit @JsonAttribute(mandatory = true) flags still apply
    val mandatoryFields = shape.fields.filter(_.mandatory)
    val generic = shape.typeParameters.nonEmpty
    if (shape.isCase) {
      shape.fields.foreach(f => sb.append(s"    ${varDecl(f, generic)}\n"))
    } else if (generic) {
      // generic plain class: explicit Any type arguments — setters take the Any-substituted types (see emitConstruction)
      val anyArgs = shape.typeParameters.map(_ => "Any").mkString(", ")
      sb.append(s"    val inst = new $fq[$anyArgs]()\n")
    } else if (shape.ctorArgs.nonEmpty || shape.factory.nonEmpty || shape.creatorArgs.nonEmpty || shape.builder.isDefined) {
      // plain class with ctor parameters: everything reads into vars — ctor args can
      // only be passed at construction (see emitConstruction)
      shape.fields.foreach(f => sb.append(s"    ${varDecl(f, false)}\n"))
    } else if (!bindMode) {
      sb.append(s"    val inst = new $fq()\n")
    }
    mandatoryFields.foreach(f => sb.append(s"    var __seen_${f.name} = false\n"))
    sb.append("    if (reader.last() != '}') {\n")
    val unknownCase = unknownStmt(shape)
    // (hash, wire name, read body, fullMatch) — the hash groups the case labels, the flag says
    // whether the name must still be verified
    val entries = scala.collection.mutable.ArrayBuffer.empty[(Int, String, String, Boolean)]
    shape.fields.foreach { f =>
      val target = if (shape.isCase || shape.ctorArgs.nonEmpty || shape.factory.nonEmpty || shape.creatorArgs.nonEmpty || shape.builder.isDefined) ident(f.name) else s"inst.${ident(f.name)}"
      val seenSet = if (f.mandatory) s"__seen_${f.name} = true; " else ""
      val assignCast = if (!shape.isCase && generic && FieldKind.containsTypeParam(f.kind)) {
        val w = widenToAny(f.kind)
        if (w != scalaTypeName(f.kind)) s".asInstanceOf[$w]" else ""
      } else ""
      val body = s"$seenSet reader.getNextToken(); ${nullCheck(f)}$target = ${readExpr(f, delegateIndex, bindMode, target)}$assignCast; reader.getNextToken()"
      (f.jsonName +: f.altNames).foreach(n => entries += ((fnv32(n), n, body, f.fullMatch)))
    }
    // hintBody verifies the hint's own value, so no group check is needed
    shape.discriminator.foreach(d => entries += ((fnv32(d), d, hintBody(shape), false)))
    val order = scala.collection.mutable.ArrayBuffer.empty[Int]
    val byHash = scala.collection.mutable.HashMap.empty[Int, scala.collection.mutable.ArrayBuffer[(String, String, Boolean)]]
    entries.foreach { case (h, n, b, e) =>
      if (!byHash.contains(h)) order += h
      byHash.getOrElseUpdate(h, scala.collection.mutable.ArrayBuffer.empty[(String, String, Boolean)]) += ((n, b, e))
    }
    sb.append("      def bindAttr(nameHash: Int): Unit = nameHash match {\n")
    order.foreach { h =>
      val distinctEntries = byHash(h).distinct
      val bodies = distinctEntries.map(_._2).distinct
      // the hash decides while it is unambiguous; several names behind it (alternative names or
      // a collision) or a fullMatch property verify the wire names on top
      val verify = distinctEntries.length > 1 || distinctEntries.exists(_._3)
      if (!verify) {
        sb.append(s"""        case $h => { ${distinctEntries.head._2} }\n""")
      } else if (bodies.length == 1) {
        val conds = distinctEntries.map(_._1).map(n => s"""reader.wasLastName(${strLit(n)})""").mkString(" || ")
        sb.append(s"""        case $h => { if ($conds) { ${distinctEntries.head._2} } else { $unknownCase } }\n""")
      } else {
        val chain = distinctEntries.zipWithIndex.map { case ((n, b, _), i) =>
          val kw = if (i == 0) "if" else "else if"
          s"""$kw(reader.wasLastName(${strLit(n)})) { $b }"""
        }.mkString(" ")
        sb.append(s"""        case $h => { $chain else { $unknownCase } }\n""")
      }
    }
    sb.append(s"""        case _ => { $unknownCase }\n""")
    sb.append("      }\n")
    sb.append("      bindAttr(reader.fillName())\n")
    sb.append("      while (reader.last() == ',') {\n")
    sb.append("        reader.getNextToken()\n")
    sb.append("        bindAttr(reader.fillName())\n")
    sb.append("      }\n")
    sb.append(s"""      if (reader.last() != '}') throw reader.newParseError("Expecting '}' in object ${valueRef(shape)}")\n""")
    sb.append("    }\n")
    emitMandatoryCheck(mandatoryFields, sb)
    emitConstruction(sb, shape, fq)
  }

  private def emitConstruction(sb: StringBuilder, shape: CaseClassShape, fq: String): Unit = {
    if (shape.isModule) {
      sb.append(s"    ${valueRef(shape)}\n")
    } else if (shape.factory.isDefined) {
      val fc = shape.factory.get
      val args = fc.params.flatMap { p =>
        shape.fields.find(f => f.name == p.name || p.wireName.contains(f.jsonName)).map(f => s"${ident(p.name)} = ${ident(f.name)}")
      }
      val call = s"$fq.${ident(fc.methodName)}(${args.mkString(", ")})"
      if (!shape.isCase) {
        sb.append(s"    val inst = $call\n")
        shape.fields.filterNot(f => fc.params.exists(p => f.name == p.name || p.wireName.contains(f.jsonName)))
          .foreach(f => sb.append(s"    inst.${ident(f.name)} = ${ident(f.name)}\n"))
        sb.append("    inst\n")
      } else sb.append(s"    $call\n")
    } else if (!shape.isCase) {
      shape.builder match {
        case Some(b) =>
          val chain = shape.fields.map(f => s".${ident(f.name)}(${ident(f.name)})").mkString
          val start = b.factory.map(f => s"$fq.${ident(f)}()").getOrElse(s"new ${b.builderFq}()")
          sb.append(s"    val inst = $start$chain.${ident(b.build)}()\n")
        case None =>
          if (shape.creatorArgs.nonEmpty || shape.ctorArgs.nonEmpty) {
            val args = if (shape.creatorArgs.nonEmpty) shape.creatorArgs else shape.ctorArgs
            sb.append(s"    val inst = new $fq(${args.map(identCtorArg(shape, _)).mkString(", ")})\n")
            shape.fields.filterNot(f => args.contains(f.name)).foreach(f => sb.append(s"    inst.${ident(f.name)} = ${ident(f.name)}\n"))
          }
      }
      sb.append("    inst\n")
    } else if (shape.typeParameters.nonEmpty) {
      val anyArgs = shape.typeParameters.map(_ => "Any").mkString(", ")
      val byName = shape.fields.map(f => f.name -> f.kind).toMap
      // a cast is only needed when the var's widened type differs from the Any-substituted
      // ctor parameter type (bare type params are already `Any`)
      val args = shape.ctorArgs.map {
        case name if byName.get(name).exists(k => FieldKind.containsTypeParam(k) && widenToAny(k) != scalaTypeName(k)) =>
          s"${ident(name)}.asInstanceOf[${widenToAny(byName(name))}]"
        case other => identCtorArg(shape, other)
      }
      if (genericArrayElementIndices(shape).nonEmpty) {
        // primitive array elements (int[]) fail the typed ctor's checkcast — for those
        // manifests construct reflectively through the erased ctor (uncast args erase to
        // Object); __primArr resolved once at construction. Args go straight into the Java
        // varargs newInstance — wrapping them in Array[Object] would double-wrap
        val rawArgs = shape.ctorArgs.map(a => s"${identCtorArg(shape, a)}.asInstanceOf[AnyRef]").mkString(", ")
        val targs = shape.typeParameters.map(_ => "_").mkString(", ")
        sb.append(s"""    if (__primArr) __arrCtor.newInstance($rawArgs).asInstanceOf[$fq[$targs]] else new $fq[$anyArgs](${args.mkString(", ")})
""")
      } else {
        sb.append(s"    new $fq[$anyArgs](${args.mkString(", ")})\n")
      }
    } else {
      sb.append(s"    new $fq(${shape.ctorArgs.map(identCtorArg(shape, _)).mkString(", ")})\n")
    }
  }

  private def genericArrayElementIndices(shape: CaseClassShape): Seq[Int] =
    if (shape.typeParameters.isEmpty) Nil
    else shape.fields.flatMap {
      case f if f.kind.isInstanceOf[FieldKind.ArrayOf] =>
        f.kind.asInstanceOf[FieldKind.ArrayOf].element match {
          case FieldKind.TypeParam(i) => Some(i)
          case _ => None
        }
      case _ => None
    }.distinct

  private def hintValue(shape: CaseClassShape): String =
    shape.deserializeName.getOrElse(valueRef(shape))

  private def emitHintWrite(sb: StringBuilder, shape: CaseClassShape, resetFirst: Boolean): Unit =
    shape.discriminator.foreach { d =>
      // both halves are plain text, so the pair escapes as one literal
      sb.append(s"""      writer.writeAscii(${strLit(s"\"${jsonEscaped(d)}\":\"${jsonEscaped(hintValue(shape))}\"")})\n""")
      if (resetFirst) sb.append("      first = false\n")
    }

  private def hintBody(shape: CaseClassShape): String =
    if (shape.onUnknown == "FAIL") {
      val name = strLit(hintValue(shape))
      s"""reader.getNextToken(); reader.calcHash(); if (!reader.wasLastName($name)) throw reader.newParseErrorWith("Unknown property detected", reader.getLastName.length + 3, "", "Unknown property detected", reader.getLastName, ""); reader.getNextToken()"""
    } else "reader.getNextToken(); reader.skip()"

  private def unknownStmt(shape: CaseClassShape): String =
    if (shape.onUnknown == "FAIL")
      """val __unknown = reader.getLastName; throw reader.newParseErrorWith("Unknown property detected", __unknown.length + 3, "", "Unknown property detected", __unknown, "")"""
    else "reader.getNextToken(); reader.skip()"

  /**
   * A Scala string literal for an annotation-supplied name, which can carry quotes, backslashes
   * or control characters that would otherwise end the literal.
   */
  private def strLit(s: String): String = {
    val sb = new StringBuilder(s.length + 8)
    sb.append('"')
    s.foreach {
      case '\\' => sb.append("\\\\")
      case '"' => sb.append("\\\"")
      case '\n' => sb.append("\\n")
      case '\r' => sb.append("\\r")
      case '\t' => sb.append("\\t")
      case '\b' => sb.append("\\b")
      case '\f' => sb.append("\\f")
      case c if c < 0x20 => sb.append("\\u").append(String.format("%04x", c.toInt))
      case c => sb.append(c)
    }
    sb.append('"')
    sb.toString
  }

  /**
   * JSON escaping for a name going on the wire — the reader decodes it back to the same name, so
   * dispatch still lines up. Java writes the raw name here, which is not valid JSON.
   */
  private def jsonEscaped(s: String): String = {
    val sb = new StringBuilder(s.length + 8)
    s.foreach {
      case '\\' => sb.append("\\\\")
      case '"' => sb.append("\\\"")
      case '\n' => sb.append("\\n")
      case '\r' => sb.append("\\r")
      case '\t' => sb.append("\\t")
      case '\b' => sb.append("\\b")
      case '\f' => sb.append("\\f")
      case c if c < 0x20 => sb.append("\\u").append(String.format("%04x", c.toInt))
      case c => sb.append(c)
    }
    sb.toString
  }

  private def fnv32(name: String): Int = {
    val bytes = name.getBytes(StandardCharsets.UTF_8)
    var h = 0x811c9dc5
    var i = 0
    while (i < bytes.length) {
      h ^= bytes(i)
      h *= 0x1000193
      i += 1
    }
    h
  }

  private def emitObjectWriter(sb: StringBuilder, shape: CaseClassShape, fq: String, simple: String, delegates: Seq[FieldKind], delegateIndex: Map[String, Int]): Unit = {
    val writerParams = ("json: com.dslplatform.json.DslJson[_]" +: writerParamList(delegates)).mkString(", ")
    sb.append(s"class ${simple}Writer($writerParams) extends com.dslplatform.json.JsonWriter.WriteObject[$fq] {\n")
    sb.append(lazyDelegateDecls(delegates, "  "))
    val (omit, always) = policyFlags(shape)
    sb.append(s"  private val omitDefaults = $omit\n")
    sb.append(s"  private val alwaysSerialize = $always\n")
    sb.append(s"  override def write(writer: com.dslplatform.json.JsonWriter, instance: $fq): Unit = {\n")
    sb.append("    if (instance == null) writer.writeNull()\n")
    sb.append("    else {\n")
    sb.append("      writer.writeByte('{')\n")
    sb.append("      var first = true\n")
    sb.append("      def writeSep(): Unit = { if (!first) writer.writeByte(','); first = false }\n")
    emitHintWrite(sb, shape, resetFirst = true)
    objectWriteFields(sb, shape, delegateIndex, fullParam = None)
    sb.append("      writer.writeByte('}')\n")
    sb.append("    }\n")
    sb.append("  }\n}\n\n")
  }

  private def objectWriteFields(sb: StringBuilder, shape: CaseClassShape, delegateIndex: Map[String, Int], fullParam: Option[String]): Unit = {
    val writeOrder = shape.fields.sortBy(f => if (f.index != -1) f.index else Int.MaxValue)
    writeOrder.foreach { f =>
      val wroteSuffix = if (fullParam.isDefined) "; wrote = true" else ""
      val body = s"""writeSep(); writer.writeAscii(${strLit(s"\"${jsonEscaped(f.jsonName)}\":")}); ${writeValue(f, delegateIndex)}$wroteSuffix"""
      val cond = f.kind match {
        case FieldKind.Inline(s) if s.primitive => s"!omitDefaults || instance.${ident(f.name)} != ${s.init}"
        case _ => s"instance.${ident(f.name)} != null || alwaysSerialize"
      }
      // Explicit mandatory (like includeToMinimal = ALWAYS) bypasses the omit gate; inferred mandatory is read-only.
      if (f.alwaysWrite || f.explicitMandatory) {
        if (fullParam.isDefined) sb.append(s"      { $body }\n")
        else sb.append(s"      $body\n")
      } else fullParam match {
        case None => sb.append(s"      if ($cond) { $body }\n")
        case Some(p) => sb.append(s"      if ($p || $cond) { $body }\n")
      }
    }
  }

  private def policyFlags(shape: CaseClassShape): (String, String) = shape.objectFormatPolicy match {
    case "MINIMAL" => ("true", "false")
    case "FULL" => ("false", "true")
    case "NON_NULL" => ("false", "false")
    case _ => ("json.omitDefaults", "!json.omitDefaults && !json.omitNulls")
  }

  private def emitArrayReader(sb: StringBuilder, shape: CaseClassShape, fq: String, simple: String, delegates: Seq[FieldKind], delegateIndex: Map[String, Int]): Unit = {
    val readerParams = readerClassParams(delegates)
    sb.append(s"class ${simple}Reader(${if (readerParams.isEmpty) "" else readerParams}) extends com.dslplatform.json.JsonReader.ReadObject[$fq] {\n")
    sb.append(lazyDelegateDecls(delegates, "  "))
    sb.append(s"  override def read(reader: com.dslplatform.json.JsonReader[_]): $fq = {\n")
    sb.append("    if (reader.last() != '[') throw reader.newParseError(\"Expecting '[' for object start\")\n")
    arrayReadBody(sb, shape, fq, delegateIndex)
    sb.append("  }\n}\n\n")
  }

  private def arrayReadBody(sb: StringBuilder, shape: CaseClassShape, fq: String, delegateIndex: Map[String, Int]): Unit = {
    val generic = shape.typeParameters.nonEmpty
    if (shape.isCase) {
      shape.fields.foreach(f => sb.append(s"    ${varDecl(f, generic)}\n"))
    } else if (generic) {
      val anyArgs = shape.typeParameters.map(_ => "Any").mkString(", ")
      sb.append(s"    val inst = new $fq[$anyArgs]()\n")
    } else if (shape.ctorArgs.nonEmpty || shape.factory.nonEmpty || shape.creatorArgs.nonEmpty || shape.builder.isDefined) {
      shape.fields.foreach(f => sb.append(s"    ${varDecl(f, false)}\n"))
    } else {
      sb.append(s"    val inst = new $fq()\n")
    }
    val writeOrder = shape.fields.sortBy(f => if (f.index != -1) f.index else Int.MaxValue)
    writeOrder.zipWithIndex.foreach { case (f, i) =>
      val target = if (shape.isCase || shape.ctorArgs.nonEmpty || shape.factory.nonEmpty || shape.creatorArgs.nonEmpty || shape.builder.isDefined) ident(f.name) else s"inst.${ident(f.name)}"
      sb.append("    reader.getNextToken()\n")
      val assignCast = if (!shape.isCase && generic && FieldKind.containsTypeParam(f.kind)) {
        val w = widenToAny(f.kind)
        if (w != scalaTypeName(f.kind)) s".asInstanceOf[$w]" else ""
      } else ""
      sb.append(s"    ${nullCheck(f)}$target = ${readExpr(f, delegateIndex)}$assignCast\n")
      if (i < writeOrder.length - 1)
        sb.append("    if (reader.getNextToken() != ',') throw reader.newParseError(\"Expecting ',' for other object elements\")\n")
      else
        sb.append("    if (reader.getNextToken() != ']') throw reader.newParseError(\"Expecting ']' for object end\")\n")
    }
    if (shape.fields.isEmpty)
      sb.append("    if (reader.getNextToken() != ']') throw reader.newParseError(\"Expecting ']' for object end\")\n")
    emitConstruction(sb, shape, fq)
  }

  private def emitArrayWriter(sb: StringBuilder, shape: CaseClassShape, fq: String, simple: String, delegates: Seq[FieldKind], delegateIndex: Map[String, Int]): Unit = {
    val writerParams = ("json: com.dslplatform.json.DslJson[_]" +: writerParamList(delegates)).mkString(", ")
    sb.append(s"class ${simple}Writer($writerParams) extends com.dslplatform.json.JsonWriter.WriteObject[$fq] {\n")
    sb.append(lazyDelegateDecls(delegates, "  "))
    sb.append(s"  override def write(writer: com.dslplatform.json.JsonWriter, instance: $fq): Unit = {\n")
    sb.append("    if (instance == null) writer.writeNull()\n")
    sb.append("    else {\n")
    sb.append("      writer.writeByte('[')\n")
    arrayWriteBody(sb, shape, delegateIndex)
    sb.append("      writer.writeByte(']')\n")
    sb.append("    }\n")
    sb.append("  }\n}\n\n")
  }

  private def arrayWriteBody(sb: StringBuilder, shape: CaseClassShape, delegateIndex: Map[String, Int]): Unit = {
    val writeOrder = shape.fields.sortBy(f => if (f.index != -1) f.index else Int.MaxValue)
    if (writeOrder.nonEmpty) {
      sb.append("      var first = true\n")
      sb.append("      def writeSep(): Unit = { if (!first) writer.writeByte(','); first = false }\n")
    }
    writeOrder.foreach { f =>
      sb.append(s"      writeSep(); ${writeValue(f, delegateIndex)}\n")
    }
  }

  private def emitObjectFormatConverter(sb: StringBuilder, shape: CaseClassShape, fq: String, delegates: Seq[FieldKind], delegateIndex: Map[String, Int], generic: Boolean = false): Unit = {
    if (generic) {
      val targs = shape.typeParameters.map(_ => "_").mkString(", ")
      sb.append(s"private class TObjectFormatConverter(json: com.dslplatform.json.DslJson[_], actualTypes: Array[java.lang.reflect.Type]) extends com.dslplatform.json.runtime.FormatConverter[$fq[$targs]] {\n")
      emitGenericConverterPreamble(sb, shape, fq, delegates)
    } else {
      sb.append(s"class TObjectFormatConverter(${converterParams(delegates)}) extends com.dslplatform.json.runtime.FormatConverter[$fq] {\n")
      sb.append(lazyDelegateDecls(delegates, "  "))
    }
    // generic models are referenced with existential type arguments: the converter serves
    // every instantiation, the actual ones arrive via actualTypes at construction
    val modelTpe = if (generic) s"$fq[${shape.typeParameters.map(_ => "_").mkString(", ")}]" else fq
    val (omit, always) = policyFlags(shape)
    sb.append(s"  private val omitDefaults = $omit\n")
    sb.append(s"  private val alwaysSerialize = $always\n")
    sb.append(s"  override def read(reader: com.dslplatform.json.JsonReader[_]): $modelTpe = {\n")
    sb.append("    if (reader.last() != '{') throw reader.newParseError(\"Expecting '{' for object start\")\n")
    sb.append("    reader.getNextToken()\n")
    sb.append("    readContent(reader)\n")
    sb.append("  }\n\n")
    sb.append(s"  override def readContent(reader: com.dslplatform.json.JsonReader[_]): $modelTpe = {\n")
    objectParseBody(sb, shape, fq, delegateIndex)
    sb.append("  }\n\n")
    sb.append(s"  override def write(writer: com.dslplatform.json.JsonWriter, instance: $modelTpe): Unit = {\n")
    sb.append("    if (instance == null) writer.writeNull()\n")
    sb.append("    else {\n")
    sb.append("      writer.writeByte('{')\n")
    emitHintWrite(sb, shape, resetFirst = false)
    sb.append(s"      writeFields(writer, instance, alwaysSerialize, ${shape.discriminator.isDefined})\n")
    sb.append("      writer.writeByte('}')\n")
    sb.append("    }\n")
    sb.append("  }\n\n")
    sb.append(s"  override def writeContentFull(writer: com.dslplatform.json.JsonWriter, instance: $modelTpe): Unit = {\n")
    sb.append("    writeFields(writer, instance, true, false)\n")
    sb.append("  }\n\n")
    sb.append(s"  override def writeContentMinimal(writer: com.dslplatform.json.JsonWriter, instance: $modelTpe): Boolean = {\n")
    sb.append("    writeFields(writer, instance, false, false)\n")
    sb.append("  }\n\n")
    sb.append(s"  private def writeFields(writer: com.dslplatform.json.JsonWriter, instance: $modelTpe, full: Boolean, prefixed: Boolean): Boolean = {\n")
    sb.append("    var first = !prefixed\n")
    sb.append("    var wrote = false\n")
    sb.append("    def writeSep(): Unit = { if (!first) writer.writeByte(','); first = false }\n")
    objectWriteFields(sb, shape, delegateIndex, fullParam = Some("full"))
    sb.append("    wrote\n")
    sb.append("  }\n")
    sb.append("}\n\n")
  }

  private def emitGenericConverterPreamble(sb: StringBuilder, shape: CaseClassShape, fq: String, delegates: Seq[FieldKind]): Unit = {
    val targs = shape.typeParameters.map(_ => "_").mkString(", ")
      if (shape.fields.exists(f => f.kind.isInstanceOf[FieldKind.Custom] && f.kind.asInstanceOf[FieldKind.Custom].erased))
        // erased Custom fields write through this helper: the converter's value type is
        // not spellable in emitted source, so the cast target is inferred from the write
        // parameter's expected type (B := A) instead
        sb.append("  private def __cast[B](v: Any): B = v.asInstanceOf[B]\n")
      // delegates resolve from the lookup's actual type arguments; a missing one fails
      // construction (the factory turns that into null — runtime reflection takes over)
      // primitive array elements (Int, …) produce int[] that cannot pass the typed
      // Any-instantiated ctor (checkcast Object[] fails) — for those manifests construct
      // reflectively through the erased ctor (its parameter erases to Object); reference
      // elements keep the typed path. The condition resolves once per construction.
      val arrIdx = genericArrayElementIndices(shape)
      if (arrIdx.nonEmpty) {
        val primCheck = arrIdx.map(i => s"actualTypes($i).isInstanceOf[java.lang.Class[_]] && actualTypes($i).asInstanceOf[java.lang.Class[_]].isPrimitive").mkString(" || ")
        sb.append(s"""  private val __primArr: Boolean = $primCheck
""")
        sb.append(s"""  private val __arrCtor: java.lang.reflect.Constructor[_] = if (__primArr) classOf[$fq[$targs]].getDeclaredConstructors.find(_.getParameterCount == ${shape.ctorArgs.length}).getOrElse(throw new com.dslplatform.json.ConfigurationException("No constructor with ${shape.ctorArgs.length} parameter(s) for reflective array construction")) else null
""")
      }
      delegates.zipWithIndex.foreach { case (k, i) =>
        val t = scalaTypeName(k)
        val expr = javaTypeExpr(k)
        // the factory constructs per manifest, so a self-reference resolved here would hit the
        // re-entrancy guard
        val lazyPrefix = if (isLazyDelegate(k)) "lazy " else ""
        sb.append(s"""  private ${lazyPrefix}val delegateReader$i: com.dslplatform.json.JsonReader.ReadObject[$t] = { val r = ${delegateLookup(k, expr, reading = true)}.asInstanceOf[com.dslplatform.json.JsonReader.ReadObject[$t]]; if (r == null) throw new com.dslplatform.json.ConfigurationException("Unable to find reader for delegate $expr") ; r }""").append("\n")
        sb.append(s"""  private ${lazyPrefix}val delegateWriter$i: com.dslplatform.json.JsonWriter.WriteObject[$t] = { val r = ${delegateLookup(k, expr, reading = false)}.asInstanceOf[com.dslplatform.json.JsonWriter.WriteObject[$t]]; if (r == null) throw new com.dslplatform.json.ConfigurationException("Unable to find writer for delegate $expr") ; r }""").append("\n")
      }
      // ctor defaults of a generic class are polymorphic companion getters scalac cannot
      // resolve from emitted code: the closure resolves the static forwarder once (the
      // converter is constructed once per type) and invokes the Method per parse —
      // non-deterministic defaults stay fresh. The use site casts to the widened field type.
      shape.fields.foreach { f =>
        f.defaultGetter.foreach { g =>
          val method = g.substring(g.lastIndexOf('.') + 1)
          sb.append(s"""  private val __def_${f.name}: () => Any = { val m = classOf[$fq[$targs]].getMethod("$method"); () => m.invoke(null) }""").append("\n")
        }
      }  }

  private def emitArrayFormatConverter(sb: StringBuilder, shape: CaseClassShape, fq: String, delegates: Seq[FieldKind], delegateIndex: Map[String, Int], generic: Boolean = false): Unit = {
    val targs = shape.typeParameters.map(_ => "_").mkString(", ")
    if (generic) {
      // generic models are referenced with existential type arguments: the converter serves
      // every instantiation, the actual ones arrive via actualTypes at construction
      sb.append(s"private class TArrayFormatConverter(json: com.dslplatform.json.DslJson[_], actualTypes: Array[java.lang.reflect.Type]) extends com.dslplatform.json.runtime.FormatConverter[$fq[$targs]] {\n")
      emitGenericConverterPreamble(sb, shape, fq, delegates)
    } else {
      sb.append(s"class TArrayFormatConverter(${converterParams(delegates)}) extends com.dslplatform.json.runtime.FormatConverter[$fq] {\n")
      sb.append(lazyDelegateDecls(delegates, "  "))
    }
    val modelTpe = if (generic) s"$fq[$targs]" else fq
    sb.append(s"  override def read(reader: com.dslplatform.json.JsonReader[_]): $modelTpe = {\n")
    sb.append("    if (reader.last() != '[') throw reader.newParseError(\"Expecting '[' for object start\")\n")
    sb.append("    readContent(reader)\n")
    sb.append("  }\n\n")
    sb.append(s"  override def readContent(reader: com.dslplatform.json.JsonReader[_]): $modelTpe = {\n")
    arrayReadBody(sb, shape, fq, delegateIndex)
    sb.append("  }\n\n")
    sb.append(s"  override def write(writer: com.dslplatform.json.JsonWriter, instance: $modelTpe): Unit = {\n")
    sb.append("    if (instance == null) writer.writeNull()\n")
    sb.append("    else {\n")
    sb.append("      writer.writeByte('[')\n")
    arrayWriteBody(sb, shape, delegateIndex)
    sb.append("      writer.writeByte(']')\n")
    sb.append("    }\n")
    sb.append("  }\n\n")
    sb.append(s"  override def writeContentFull(writer: com.dslplatform.json.JsonWriter, instance: $modelTpe): Unit = {\n")
    arrayWriteBody(sb, shape, delegateIndex)
    sb.append("  }\n\n")
    sb.append(s"  override def writeContentMinimal(writer: com.dslplatform.json.JsonWriter, instance: $modelTpe): Boolean = {\n")
    if (shape.fields.isEmpty) sb.append("    false\n")
    else {
      sb.append("    writeContentFull(writer, instance)\n")
      sb.append("    true\n")
    }
    sb.append("  }\n")
    sb.append("}\n\n")
  }

  private def converterParams(delegates: Seq[FieldKind]): String =
    ("json: com.dslplatform.json.DslJson[_]" +: (readerParamList(delegates) ++ writerParamList(delegates))).mkString(", ")

  private def readerParamList(delegates: Seq[FieldKind]): Seq[String] =
    delegates.zipWithIndex.collect { case (k, i) if !isLazyDelegate(k) => s"delegateReader$i: com.dslplatform.json.JsonReader.ReadObject[${scalaTypeName(k)}]" }

  private def writerParamList(delegates: Seq[FieldKind]): Seq[String] =
    delegates.zipWithIndex.collect { case (k, i) if !isLazyDelegate(k) => s"delegateWriter$i: com.dslplatform.json.JsonWriter.WriteObject[${scalaTypeName(k)}]" }

  /** `json` comes along only when the class resolves lazy delegates itself */
  private def readerClassParams(delegates: Seq[FieldKind]): String = {
    val all = (if (hasLazyDelegates(delegates)) Seq("json: com.dslplatform.json.DslJson[_]") else Seq.empty) ++ readerParamList(delegates)
    all.mkString(", ")
  }

  private def isDelegate(kind: FieldKind): Boolean = kind match {
    case _: FieldKind.Nested | _: FieldKind.LazyNested | _: FieldKind.Option | _: FieldKind.Collection | _: FieldKind.Map2 |
        _: FieldKind.ArrayOf | _: FieldKind.Delegate | _: FieldKind.TypeParam => true
    case _ => false
  }

  /**
   * Delegates touching a recursive element resolve on first use — eagerly they would walk into
   * the lookup still being configured. Containers count: `Option[Node]` resolves its element too.
   */
  private def isLazyDelegate(kind: FieldKind): Boolean = kind match {
    case _: FieldKind.LazyNested => true
    case FieldKind.Option(inner) => isLazyDelegate(inner)
    case FieldKind.Collection(el, _) => isLazyDelegate(el)
    case FieldKind.Map2(k, v) => isLazyDelegate(k) || isLazyDelegate(v)
    case FieldKind.ArrayOf(el) => isLazyDelegate(el)
    case _ => false
  }

  private def hasLazyDelegates(delegates: Seq[FieldKind]): Boolean = delegates.exists(isLazyDelegate)

  /**
   * A tuple's existential element resolves through an Object converter the runtime builds lazily,
   * so the lookup succeeds even with none registered — gate here or the converter registers and
   * fails at read time.
   */
  private def needsObjectGuard(kind: FieldKind): Boolean = kind match {
    case n: FieldKind.Nested => n.scalaName.startsWith("scala.Tuple") && FieldKind.containsExistential(n)
    case _ => false
  }

  /**
   * Nulls the whole delegate when the guarded Object converter is missing, so the class stays
   * gated by its `!= null` condition instead of registering a converter that would fail later.
   */
  private def delegateLookup(kind: FieldKind, expr: String, reading: Boolean): String = {
    val find = if (reading) s"json.tryFindReader($expr)" else s"json.tryFindWriter($expr)"
    if (!needsObjectGuard(kind)) find
    else {
      val probe = if (reading) "json.tryFindReader(classOf[Object]) != null" else "json.tryFindWriter(classOf[Object]) != null"
      s"(if ($probe) $find else null)"
    }
  }

  /**
   * Lazy delegate members, named like the configure-time parameters so the read/write
   * expressions do not care which kind they came from.
   */
  private def lazyDelegateDecls(delegates: Seq[FieldKind], indent: String): String = {
    val sb = new StringBuilder
    delegates.zipWithIndex.foreach { case (k, i) =>
      if (isLazyDelegate(k)) {
        val t = scalaTypeName(k)
        val expr = javaTypeExpr(k)
        sb.append(s"""$indent private lazy val delegateReader$i: com.dslplatform.json.JsonReader.ReadObject[$t] = { val r = json.tryFindReader($expr).asInstanceOf[com.dslplatform.json.JsonReader.ReadObject[$t]]; if (r == null) throw new com.dslplatform.json.ConfigurationException("Unable to find reader for delegate $expr") ; r }""").append("\n")
        sb.append(s"""$indent private lazy val delegateWriter$i: com.dslplatform.json.JsonWriter.WriteObject[$t] = { val r = json.tryFindWriter($expr).asInstanceOf[com.dslplatform.json.JsonWriter.WriteObject[$t]]; if (r == null) throw new com.dslplatform.json.ConfigurationException("Unable to find writer for delegate $expr") ; r }""").append("\n")
      }
    }
    sb.toString
  }

  private def emitMandatoryCheck(mandatoryFields: Seq[FieldShape], sb: StringBuilder): Unit = {
    if (mandatoryFields.isEmpty) return
    sb.append(s"    if (${mandatoryFields.map(f => s"!__seen_${f.name}").mkString(" || ")}) {\n")
    sb.append("      val __names = new StringBuilder\n")
    sb.append("      var __missing = 0\n")
    mandatoryFields.foreach(f => sb.append(s"""      if (!__seen_${f.name}) { __names.append(${strLit(f.name + ", ")}); __missing += 1 }\n"""))
    sb.append("      __names.setLength(__names.length - 2)\n")
    sb.append("      throw reader.newParseErrorAt((if (__missing == 1) \"Mandatory property\" else \"Mandatory properties\") + \" (\" + __names.toString + \") not found\", 1)\n")
    sb.append("    }\n")
  }

  private def javaTypeExpr(kind: FieldKind): String = kind match {
    case FieldKind.Inline(s) => s"classOf[${s.scalaType}]"
    case FieldKind.TypeParam(i) => s"actualTypes($i)"
    case n: FieldKind.Nested =>
      if (n.args.isEmpty) s"classOf[${n.scalaName}]"
      else {
        val targs = n.args.map(_ => "_").mkString(", ")
        s"com.dslplatform.json.runtime.Generics.makeParameterizedType(classOf[${n.scalaName}[$targs]], ${n.args.map(javaTypeExpr).mkString(", ")})"
      }
    case l: FieldKind.LazyNested =>
      if (l.args.isEmpty) s"classOf[${l.scalaName}]"
      else {
        val targs = l.args.map(_ => "_").mkString(", ")
        s"com.dslplatform.json.runtime.Generics.makeParameterizedType(classOf[${l.scalaName}[$targs]], ${l.args.map(javaTypeExpr).mkString(", ")})"
      }
    case o: FieldKind.Option => s"com.dslplatform.json.runtime.Generics.makeParameterizedType(classOf[Option[_]], ${javaTypeExpr(o.inner)})"
    case c: FieldKind.Collection => s"com.dslplatform.json.runtime.Generics.makeParameterizedType(classOf[${c.fqName}[_]], ${javaTypeExpr(c.element)})"
    case m: FieldKind.Map2 => s"com.dslplatform.json.runtime.Generics.makeParameterizedType(classOf[scala.collection.immutable.Map[_,_]], ${javaTypeExpr(m.key)}, ${javaTypeExpr(m.value)})"
    case a: FieldKind.ArrayOf =>
      if (FieldKind.containsTypeParam(a))
        s"com.dslplatform.json.runtime.Generics.makeArrayType(${javaTypeExpr(a.element)})"
      else s"classOf[${scalaTypeName(a)}]"
    case d: FieldKind.Delegate => s"classOf[${d.scalaType}]"
    // a @JsonConverter target inside a wrapper (Option/Collection/…): the wrapper resolves
    // through the runtime analyzer, so the target needs one there — or a registered converter
    case c: FieldKind.Custom => s"classOf[${c.declaredType}]"
    case _ => sys.error(s"not a delegate type: $kind")
  }

  private def scalaTypeName(kind: FieldKind): String = kind match {
    case FieldKind.Inline(s) => s.scalaType
    case FieldKind.TypeParam(_) => "Any"
    case n: FieldKind.Nested =>
      if (n.args.isEmpty) n.scalaName
      else if (n.args.exists(FieldKind.containsTypeParam))
        s"${n.scalaName}[${n.args.map(a => if (FieldKind.containsTypeParam(a)) "_" else scalaTypeName(a)).mkString(", ")}]"
      else s"${n.scalaName}[${n.args.map(scalaTypeName).mkString(", ")}]"
    case l: FieldKind.LazyNested =>
      if (l.args.isEmpty) l.scalaName
      else if (l.args.exists(FieldKind.containsTypeParam))
        s"${l.scalaName}[${l.args.map(a => if (FieldKind.containsTypeParam(a)) "_" else scalaTypeName(a)).mkString(", ")}]"
      else s"${l.scalaName}[${l.args.map(scalaTypeName).mkString(", ")}]"
    case o: FieldKind.Option =>
      if (FieldKind.containsTypeParam(o.inner)) "Option[_]"
      else s"Option[${scalaTypeName(o.inner)}]"
    case c: FieldKind.Collection =>
      if (FieldKind.containsTypeParam(c.element)) s"${c.fqName}[_]"
      else s"${c.fqName}[${scalaTypeName(c.element)}]"
    case m: FieldKind.Map2 =>
      val k = if (FieldKind.containsTypeParam(m.key)) "_" else scalaTypeName(m.key)
      val v = if (FieldKind.containsTypeParam(m.value)) "_" else scalaTypeName(m.value)
      s"scala.collection.immutable.Map[$k, $v]"
    case a: FieldKind.ArrayOf =>
      // existential like the other containers: Array[Any] erases to Object[] (a primitive
      // element fails the checkcast) while Array[_] erases to Object, accepting any array class
      if (FieldKind.containsTypeParam(a)) "Array[_]"
      else s"Array[${scalaTypeName(a.element)}]"
    case d: FieldKind.Delegate => d.scalaType
    case cu: FieldKind.Custom => cu.declaredType
    case _ => sys.error(s"no Scala type name for $kind")
  }

  /**
   * The exact Any-substituted rendering of a kind — cast target for generic construction
   * arguments and reflective ctor defaults.
   */
  private def widenToAny(kind: FieldKind): String = FieldKind.widen(kind)

  private def varDecl(f: FieldShape, generic: Boolean): String = f.kind match {
    case cu: FieldKind.Custom if cu.defaultValue.isDefined && !generic =>
      s"var ${ident(f.name)}: ${cu.declaredType} = ${cu.defaultValue.get}"
    case _ => f.defaultGetter match {
    case Some(getter) if !generic => s"var ${ident(f.name)} = $getter"
    case Some(_) =>
      // generic class: the companion getter is polymorphic — scalac cannot resolve it from
      // emitted code; the __def_ closure invokes the resolved forwarder per parse (fresh
      // non-deterministic defaults), cast to the var's (possibly widened) type
      val vt = f.kind match {
        case cu: FieldKind.Custom => cu.declaredType
        case _ => scalaTypeName(f.kind)
      }
      s"var ${ident(f.name)}: $vt = __def_${f.name}().asInstanceOf[${widenToAny(f.kind)}]"
    case None => f.kind match {
      case FieldKind.Inline(s) => s"var ${ident(f.name)}: ${s.scalaType} = ${nullDefaultLiteral(f).getOrElse(s.init)}"
      case a: FieldKind.ArrayOf => s"var ${ident(f.name)}: ${scalaTypeName(a)} = ${nullDefaultLiteral(f).getOrElse("null")}"
      case d: FieldKind.Delegate => s"var ${ident(f.name)}: ${d.scalaType} = null"
      case n: FieldKind.Nested => s"var ${ident(f.name)}: ${scalaTypeName(n)} = null"
      case l: FieldKind.LazyNested => s"var ${ident(f.name)}: ${scalaTypeName(l)} = null"
      case o: FieldKind.Option => s"var ${ident(f.name)}: ${scalaTypeName(o)} = None"
      case c: FieldKind.Collection => s"var ${ident(f.name)}: ${scalaTypeName(c)} = ${nullDefaultLiteral(f).getOrElse("null")}"
      case m: FieldKind.Map2 => s"var ${ident(f.name)}: ${scalaTypeName(m)} = ${nullDefaultLiteral(f).getOrElse("null")}"
      case cu: FieldKind.Custom => s"var ${ident(f.name)}: ${cu.declaredType} = ${cu.defaultValue.getOrElse("null")}"
      case _: FieldKind.TypeParam => s"var ${ident(f.name)}: Any = null"
        case _ => sys.error(s"unhandled field kind ${f.kind}")
      }
    }
  }

  private def nullDefaultLiteral(f: FieldShape): Option[String] =
    if (!isCoercing(f)) None
    else f.kind match {
      case FieldKind.Inline(s) => s.nullDefault
      case a: FieldKind.ArrayOf => Some(s"Array.empty[${scalaTypeName(a.element)}]")
      case c: FieldKind.Collection => Some(emptyLiteral(c.fqName))
      case _: FieldKind.Map2 => Some("Map.empty")
      case _ => None
    }

  private def emptyLiteral(fqName: String): String = fqName match {
    case "scala.collection.Iterator" => "Nil.iterator"
    case "scala.collection.immutable.Vector" => "Vector.empty"
    case "scala.collection.immutable.Set" => "Set.empty"
    case "scala.collection.mutable.ArrayBuffer" => "scala.collection.mutable.ArrayBuffer.empty"
    case _ => "Nil" // List, Seq
  }

  private def isOptionKind(kind: FieldKind): Boolean = kind match {
    case _: FieldKind.Option => true
    case _ => false
  }

  private def canBeNullKind(kind: FieldKind): Boolean = kind match {
    case _: FieldKind.Option => false
    case FieldKind.Inline(s) => !s.primitive
    case _ => true
  }

  private def isPassthrough(f: FieldShape): Boolean = f.nullable.contains(true) || isOptionKind(f.kind)

  private def isCoercing(f: FieldShape): Boolean =
    f.nullable.contains(false) && nullDefaultKind(f).isDefined

  private def isStrict(f: FieldShape): Boolean = !isPassthrough(f) && !isCoercing(f)

  private def nullDefaultKind(f: FieldShape): Option[FieldKind] = f.kind match {
    case FieldKind.Inline(s) if s.nullDefault.isDefined => Some(f.kind)
    case _: FieldKind.ArrayOf | _: FieldKind.Collection | _: FieldKind.Map2 => Some(f.kind)
    case _ => None
  }

  private def nullCheck(f: FieldShape): String =
    if (isStrict(f))
      s"""if (reader.wasNull()) throw reader.newParseErrorWith("Null value found for non-null attribute", ${strLit(f.name)}); """
    else ""

  private def readExpr(f: FieldShape, idx: Map[String, Int], bindMode: Boolean = false, target: String = ""): String = f.kind match {
    case FieldKind.Inline(s) =>
      if (s.nullCoalesce || (s.nullDefault.isDefined && isCoercing(f)))
        s"if (reader.wasNull()) ${nullDefaultLiteral(f).getOrElse("null")} else ${s.read}"
      else s.read
    case c: FieldKind.Custom =>
      if (bindMode && delegatesViaBinder(c)) converterBind(c, target) else converterRead(c)
    case _ => coalesceNull(f, s"delegateReader${idx(javaTypeExpr(f.kind))}.read(reader)")
  }

  private def converterRead(c: FieldKind.Custom): String = c.form match {
    case ConverterForms.Legacy => s"${c.converterFqcn}.read(reader)"
    case ConverterForms.Getter => s"${c.converterFqcn}.getJSON_READER.read(reader)"
    case _ => s"${c.converterFqcn}.JSON_READER.read(reader)"
  }

  private def delegatesViaBinder(c: FieldKind.Custom): Boolean =
    c.binder == ConverterForms.Modern || c.binder == ConverterForms.Getter || c.binder == ConverterForms.Legacy

  private def converterBind(c: FieldKind.Custom, target: String): String = c.binder match {
    case ConverterForms.Getter => s"${c.converterFqcn}.getJSON_BINDER.bind(reader, $target)"
    case ConverterForms.Legacy => s"${c.converterFqcn}.bind(reader, $target)"
    case _ => s"${c.converterFqcn}.JSON_BINDER.bind(reader, $target)"
  }

  private def converterWrite(c: FieldKind.Custom): String = c.form match {
    case ConverterForms.Legacy => s"${c.converterFqcn}.write"
    case ConverterForms.Getter => s"${c.converterFqcn}.getJSON_WRITER.write"
    case _ => s"${c.converterFqcn}.JSON_WRITER.write"
  }

  /**
   * Identifier emission guard: Scala keywords and non-identifier names must be backticked
   * wherever emitted as identifiers (locals, member selections, named arguments, builder/
   * factory methods) — real models hit this (revenj maps a property named `type`). Wire
   * names are string literals and never pass through; __seen_/__def_ carry safe prefixes.
   */
  private val ScalaKeywords = Set(
    "abstract", "case", "catch", "class", "def", "do", "else", "extends", "false", "final",
    "finally", "for", "forSome", "if", "implicit", "import", "lazy", "match", "new", "null",
    "object", "override", "package", "private", "protected", "return", "sealed", "super",
    "this", "throw", "trait", "true", "try", "type", "val", "var", "while", "with", "yield")

  private def ident(name: String): String =
    if (ScalaKeywords.contains(name) || !name.matches("[a-zA-Z_][a-zA-Z0-9_]*")) s"`${name}`" else name

  private def identCtorArg(shape: CaseClassShape, a: String): String =
    if (shape.fields.exists(_.name == a)) ident(a) else a

  private def coalesceNull(f: FieldShape, expr: String): String =
    nullDefaultLiteral(f) match {
      case Some(d) => s"if (reader.wasNull()) $d else $expr"
      case None if isPassthrough(f) && delegateRejectsNull(f.kind) => s"if (reader.wasNull()) null else $expr"
      case None => expr
    }

  /**
   * Delegates that reject JSON null. A generated reader starts with `if (reader.last() != '{')
   * throw`, while the runtime descriptions return null on `wasNull` — so the generated ones and
   * the collection decoders need a guard, the rest do not.
   */
  private def delegateRejectsNull(kind: FieldKind): Boolean = kind match {
    case _: FieldKind.Collection | _: FieldKind.Map2 | _: FieldKind.ArrayOf => true
    case _: FieldKind.Nested | _: FieldKind.LazyNested => true
    case _ => false
  }

  private def writeValue(f: FieldShape, idx: Map[String, Int]): String = {
    val plain = f.kind match {
      case FieldKind.Inline(s) => s.write.replace("%s", s"instance.${ident(f.name)}")
      // the field slot is widened (Any) for erased Custom kinds but WriteObject takes the
      // converter's value type — __cast infers it from the write parameter
      case c: FieldKind.Custom =>
        val w = converterWrite(c)
        if (c.erased) s"$w(writer, __cast(instance.${ident(f.name)}))" else s"$w(writer, instance.${ident(f.name)})"
      case _ =>
        // an existential container does not conform to its widened delegate type
        // (List[_] is not List[Object]) — cast on write; erasure-safe (checkcast)
        val value =
          if (FieldKind.containsExistential(f.kind)) s"instance.${ident(f.name)}.asInstanceOf[${scalaTypeName(f.kind)}]"
          else s"instance.${ident(f.name)}"
        s"delegateWriter${idx(javaTypeExpr(f.kind))}.write(writer, $value)"
    }
    if (isPassthrough(f)) {
      f.kind match {
        case FieldKind.Inline(s) if s.writeGuard => s"if (instance.${ident(f.name)} == null) writer.writeNull() else $plain"
        case _ => plain
      }
    } else if (isCoercing(f)) {
      s"if (instance.${ident(f.name)} == null) ${defaultWriteExpr(f, idx)} else $plain"
    } else if (canBeNullKind(f.kind)) {
      s"""if (instance.${ident(f.name)} == null) throw new com.dslplatform.json.ConfigurationException("Property '${f.name}' is not allowed to be null"); $plain"""
    } else {
      plain
    }
  }

  private def defaultWriteExpr(f: FieldShape, idx: Map[String, Int]): String = f.kind match {
    case FieldKind.Inline(s) => s.defaultWrite.getOrElse("writer.writeNull()")
    case _ => s"delegateWriter${idx(javaTypeExpr(f.kind))}.write(writer, ${nullDefaultLiteral(f).get})"
  }
}
