package com.dslplatform.json.codegen

import org.specs2.mutable.Specification

import scala.reflect.runtime.universe.runtimeMirror

/**
 * Unit-level coverage of the @JsonAttribute options beyond names/alternative names:
 * ignore, mandatory, index, includeToMinimal, per-property converters and converter
 * validation. End-to-end behavior is covered by GeneratorE2ESpec.
 */
class GeneratorAttributesSpec extends Specification {
  private val mirror = runtimeMirror(getClass.getClassLoader)
  private val loader = getClass.getClassLoader

  private def in(fullName: String): FieldKind = FieldKind.Inline(InlineTable.find(fullName).get)

  private def shapeOf(cls: Class[_]) = ModelShape.extract(mirror, cls)

  private def shapeOfChecked(cls: Class[_]) =
    shapeOf(cls).getOrElse(sys.error(s"expected a shape for ${cls.getName}"))

  /** A minimal shape referencing one converter — for validation pins without models. */
  private def converterShape(binary: String, converterFqcn: String): CaseClassShape =
    CaseClassShape(
      binaryName = s"com.dslplatform.json.codegen.models.$binary",
      scalaName = binary,
      packageName = "com.dslplatform.json.codegen.models",
      fields = Seq(FieldShape("x", "x", Nil, FieldKind.Custom(converterFqcn, "java.lang.String"))),
      isCase = true)

  private def build(cls: Class[_]): String =
    ScalaCodeGenerator.build(shapeOfChecked(cls), "_X_DslJsonConverter")

  private def stderrOf(block: => Any): String = {
    val buf = new java.io.ByteArrayOutputStream
    Console.withErr(new java.io.PrintStream(buf)) { block }
    new String(buf.toByteArray, "UTF-8")
  }

  "ModelShape attribute options" >> {
    "ignore removes the property from the shape" >> {
      val shape = shapeOfChecked(classOf[models.TIgnored])
      shape.fields.map(_.name) must_=== Seq("visible")
      shape.fields.head.jsonName must_=== "visible"
    }

    "a class with all properties ignored gets an empty shape" >> {
      val shape = shapeOfChecked(classOf[models.TAllIgnored])
      shape.fields must beEmpty
    }

    "ignored constructor parameters still get default arguments" >> {
      val shape = shapeOfChecked(classOf[models.TIgnoredPrimitive])
      shape.fields.map(_.name) must_=== Seq("name")
      shape.ctorArgs must_=== Seq("0", "false", "name")
    }

    "reads mandatory flags" >> {
      val shape = shapeOfChecked(classOf[models.TMandatory])
      shape.fields.map(f => (f.name, f.mandatory)) must_=== Seq("a" -> true, "b" -> true)
      val single = shapeOfChecked(classOf[models.TMandatorySingle])
      // both explicit; a case-class parameter without a constructor default is
      // inferred mandatory even without the annotation
      single.fields.map(f => (f.name, f.mandatory)) must_=== Seq("a" -> true, "b" -> true)
      val inferred = shapeOfChecked(classOf[models.TInferredSingle])
      inferred.fields.map(f => (f.name, f.mandatory)) must_=== Seq("a" -> false, "b" -> true)
    }

    "reads indexes with declaration order defaulting to -1" >> {
      val shape = shapeOfChecked(classOf[models.TIndexed])
      shape.fields.map(f => (f.name, f.index)) must_=== Seq("c" -> 2, "d" -> -1, "a" -> 1, "b" -> -1)
    }

    "reads includeToMinimal ALWAYS" >> {
      val shape = shapeOfChecked(classOf[models.TAlwaysAttr])
      shape.fields.map(f => (f.name, f.alwaysWrite)) must_=== Seq("always" -> true, "alwaysZero" -> true, "opt" -> false)
    }

    "classifies converter properties as Custom with the rendered declared type" >> {
      val shape = shapeOfChecked(classOf[models.TConv])
      shape.fields.head.kind must_=== FieldKind.Custom("com.dslplatform.json.codegen.models.ReversedString", "java.lang.String")
      shape.fields(1).kind must_=== in("scala.Int")
      val arr = shapeOfChecked(classOf[models.TConvArray])
      arr.fields.head.kind must_=== FieldKind.Custom("com.dslplatform.json.codegen.models.BytesConverter", "Array[Byte]")
    }

    "rejects converters on primitive types" >> {
      shapeOf(classOf[models.TConvPrimitive]) must beNone
      stderrOf(shapeOf(classOf[models.TConvPrimitive])) must contain("converter on primitive type")
    }

    "skips classes with duplicate JSON property names" >> {
      shapeOf(classOf[models.TDuplicate]) must beNone
      stderrOf(shapeOf(classOf[models.TDuplicate])) must contain("duplicate JSON property name 'x'")
    }

    "models nullable = false as default coercion for types with a default" >> {
      val shape = shapeOfChecked(classOf[models.TNullableIgnored])
      shape.fields.map(f => (f.name, f.nullable)) must_=== Seq("s" -> Some(false))
      val src = build(classOf[models.TNullableIgnored])
      src must contain("var s: String = " + "\"\"")
      src must contain("if (reader.wasNull()) \"\" else com.dslplatform.json.StringConverter.deserializeNullable(reader)")
      src must contain("if (instance.s == null) com.dslplatform.json.StringConverter.serialize(\"\", writer) else com.dslplatform.json.StringConverter.serializeNullable(instance.s, writer)")
      // no null checks are emitted — coercion replaces them
      src must not contain "not allowed to be null"
      src must not contain "ConfigurationException"
    }

    "plain classes read @JsonAttribute from backing fields" >> {
      val shape = shapeOfChecked(classOf[models.TPlainAttr])
      shape.isCase must beFalse
      val byName = shape.fields.map(f => f.name -> f).toMap
      byName.keySet.toList.sorted must_=== List("ordered", "other", "px")
      byName("px").jsonName must_=== "px_json"
      byName("px").mandatory must beTrue
      byName("ordered").index must_=== 1
      byName("other").index must_=== -1
    }
  }

  "converter validation" >> {
    "accepts shapes without converters" >> {
      ModelShape.checkConverters(shapeOfChecked(classOf[models.TAll]), loader) must beTrue
    }

    "accepts valid Scala object converters (static forwarders)" >> {
      ModelShape.checkConverters(shapeOfChecked(classOf[models.TConv]), loader) must beTrue
      ModelShape.checkConverters(shapeOfChecked(classOf[models.TConvArray]), loader) must beTrue
    }

    "rejects converters missing JSON_WRITER" >> {
      val shape = shapeOfChecked(classOf[models.TBadConverter])
      val err = stderrOf(ModelShape.checkConverters(shape, loader))
      err must contain("NoWriteConverter")
      err must contain("JSON_WRITER")
      ModelShape.checkConverters(shape, loader) must beFalse
    }

    "rejects converters that cannot be loaded" >> {
      val shape = CaseClassShape(
        binaryName = "com.dslplatform.json.codegen.models.TGhost",
        scalaName = "TGhost",
        packageName = "com.dslplatform.json.codegen.models",
        fields = Seq(FieldShape("x", "x", Nil, FieldKind.Custom("com.dslplatform.json.codegen.models.MissingConverter", "java.lang.String"))),
        isCase = true)
      val err = stderrOf(ModelShape.checkConverters(shape, loader))
      err must contain("MissingConverter")
      err must contain("not found")
      ModelShape.checkConverters(shape, loader) must beFalse
    }

    "accepts the Java declaration forms — legacy read/write and getJSON_* accessors" >> {
      ModelShape.converterForm("com.dslplatform.json.codegen.models.TLegacyConv", loader) must_=== "legacy"
      ModelShape.converterForm("com.dslplatform.json.codegen.models.TGetterConv", loader) must_=== "getter"
      ModelShape.converterForm("com.dslplatform.json.codegen.models.TBinderConv", loader) must_=== "modern"
      // Scala object converters keep their modern form (static forwarders on the class)
      ModelShape.converterForm("com.dslplatform.json.codegen.models.ReversedString", loader) must_=== "modern"
      ModelShape.converterForm("com.dslplatform.json.codegen.models.MissingConverter", loader) must_===("")
      val legacy = converterShape("TLegacyFieldConv", "com.dslplatform.json.codegen.models.TLegacyConv")
      ModelShape.checkConverters(legacy, loader) must beTrue
      val getter = converterShape("TGetterFieldConv", "com.dslplatform.json.codegen.models.TGetterConv")
      ModelShape.checkConverters(getter, loader) must beTrue
    }

    "validates a declared JSON_BINDER — well-formed is accepted, invalid is rejected" >> {
      val binder = converterShape("TBinderField", "com.dslplatform.json.codegen.models.TBinderConv")
      ModelShape.checkConverters(binder, loader) must beTrue
      val bad = converterShape("TBadBinderField", "com.dslplatform.json.codegen.models.TBadBinderConv")
      val err = stderrOf(ModelShape.checkConverters(bad, loader))
      err must contain("TBadBinderConv")
      err must contain("JSON_BINDER")
      ModelShape.checkConverters(bad, loader) must beFalse
    }

    "detects the converter binder member form for bind delegation" >> {
      ModelShape.converterBinderForm("com.dslplatform.json.codegen.models.TBinderConv", loader) must_=== "modern"
      ModelShape.converterBinderForm("com.dslplatform.json.codegen.models.TBadBinderConv", loader) must_=== "invalid"
      ModelShape.converterBinderForm("com.dslplatform.json.codegen.models.TLegacyBindConv", loader) must_=== "legacy"
      // no binder member declared — the bind path stays on the read expression
      ModelShape.converterBinderForm("com.dslplatform.json.codegen.models.TLegacyConv", loader) must_=== ""
      ModelShape.converterBinderForm("com.dslplatform.json.codegen.models.ReversedString", loader) must_=== ""
    }
  }

  "generated code for attribute options" >> {
    "emits seen-flags and an aggregated mandatory check" >> {
      val src = build(classOf[models.TMandatory])
      src must contain("var __seen_a = false")
      src must contain("var __seen_b = false")
      src must contain("__seen_a = true; ")
      src must contain("if (!__seen_a || !__seen_b) {")
      src must contain("""__names.append("a, "); __missing += 1""")
      src must contain("__names.setLength(__names.length - 2)")
      src must contain("\"Mandatory property\"")
      src must contain("\"Mandatory properties\"")
      src must contain("newParseErrorAt(")
      // the check runs after the object parsing, before the instance construction
      val checkPos = src.indexOf("if (!__seen_a || !__seen_b)")
      val ctorPos = src.indexOf("new com.dslplatform.json.codegen.models.TMandatory(")
      (checkPos > 0) must beTrue
      (checkPos < ctorPos) must beTrue
    }

    "emits a single-property mandatory check without aggregation branches" >> {
      // both parameters explicit-mandatory → aggregated check
      val both = build(classOf[models.TMandatorySingle])
      both must contain("if (!__seen_a || !__seen_b) {")
      // an inferred-mandatory parameter (no constructor default) gets the same
      // single-property check; the defaulted sibling stays out of it
      val inferred = build(classOf[models.TInferredSingle])
      inferred must contain("if (!__seen_b) {")
      inferred must not contain "__seen_a"
    }

    "writes indexed properties first in ascending index order" >> {
      val src = build(classOf[models.TIndexed])
      val order = Seq(
        src.indexOf("""writer.writeAscii("\"a\":")"""),
        src.indexOf("""writer.writeAscii("\"c\":")"""),
        src.indexOf("""writer.writeAscii("\"d\":")"""),
        src.indexOf("""writer.writeAscii("\"b\":")"""))
      order.foreach(p => (p > 0) must beTrue)
      // declaration order was c, d, a, b — indexed a (1) and c (2) come first, then the rest
      order must_=== order.sorted
      (order.head < order(2)) must beTrue
    }

    "writes includeToMinimal ALWAYS properties unconditionally" >> {
      val src = build(classOf[models.TAlwaysAttr])
      src must contain("""
      writeSep(); writer.writeAscii("\"always\":"); com.dslplatform.json.StringConverter.serializeNullable(instance.always, writer)""")
      src must contain("writeSep(); writer.writeAscii(\"\\\"alwaysZero\\\":\"); com.dslplatform.json.NumberConverter.serialize(instance.alwaysZero, writer)")
      src must contain("if (instance.opt != null || alwaysSerialize)")
    }

    "references per-property converters directly" >> {
      val src = build(classOf[models.TConv])
      src must contain("var s: java.lang.String = null")
      src must contain("com.dslplatform.json.codegen.models.ReversedString.JSON_READER.read(reader)")
      src must contain("com.dslplatform.json.codegen.models.ReversedString.JSON_WRITER.write(writer, instance.s)")
      // no DslJson delegate lookup for converter properties
      src must not contain "tryFindReader"
    }

    "renders array types for converter properties" >> {
      val src = build(classOf[models.TConvArray])
      src must contain("var bytes: Array[Byte] = null")
      src must contain("BytesConverter.JSON_READER.read(reader)")
    }

    "passes defaults for ignored constructor parameters" >> {
      val src = build(classOf[models.TIgnoredPrimitive])
      src must contain("new com.dslplatform.json.codegen.models.TIgnoredPrimitive(0, false, name)")
      src must not contain "secret"
    }

    "handles classes without generated properties" >> {
      val src = build(classOf[models.TEmpty])
      src must contain("""def bindAttr(nameHash: Int): Unit = nameHash match {
        case _ => { reader.getNextToken(); reader.skip() }
      }""")
      src must contain("new com.dslplatform.json.codegen.models.TEmpty()")
      val src2 = build(classOf[models.TAllIgnored])
      src2 must contain("""def bindAttr(nameHash: Int): Unit = nameHash match {
        case _ => { reader.getNextToken(); reader.skip() }
      }""")
    }

    "emits plain class attributes with custom names and mandatory checks" >> {
      val src = build(classOf[models.TPlainAttr])
      src must contain("""writer.writeAscii("\"px_json\":")""")
      src must contain("inst.px = com.dslplatform.json.NumberConverter.deserializeInt(reader)")
      src must contain("var __seen_px = false")
      src must contain("if (!__seen_px) {")
      src must not contain "hidden"
    }

    "emits binder delegation in the bind path for every binder form" >> {
      // bindable plain-class shapes with one converter field per binder form — the
      // bind method delegates to the converter's binder with the current field value
      // (Java's ConverterTemplate), the read method stays construction-based
      val p = "com.dslplatform.json.codegen.models."
      def srcFor(converter: String, form: String, binder: String): String =
        ScalaCodeGenerator.build(
          CaseClassShape(
            binaryName = s"${p}TBindSrc",
            scalaName = "TBindSrc",
            packageName = p.stripSuffix("."),
            fields = Seq(FieldShape("x", "x", Nil,
              FieldKind.Custom(converter, "java.lang.String", form = form, binder = binder))),
            isCase = false),
          "_TBindSrc_DslJsonConverter")
      val modern = srcFor(p + "TBinderConv", "modern", "modern")
      modern must contain(s"${p}TBinderConv.JSON_BINDER.bind(reader, inst.x)")
      modern must contain(s"bind(reader, new ${p}TBindSrc())")
      val getter = srcFor(p + "TGetterConv", "getter", "getter")
      getter must contain(s"${p}TGetterConv.getJSON_BINDER.bind(reader, inst.x)")
      val legacy = srcFor(p + "TLegacyBindConv", "legacy", "legacy")
      legacy must contain(s"${p}TLegacyBindConv.bind(reader, inst.x)")
      // no binder declared — the bind path stays on the read expression
      val none = srcFor(p + "ReversedString", "modern", "")
      none must contain(s"${p}ReversedString.JSON_READER.read(reader)")
      none must not contain "JSON_BINDER.bind"
    }
  }
}
