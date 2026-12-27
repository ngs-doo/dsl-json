package com.dslplatform.json.codegen

import org.specs2.mutable.Specification

import scala.reflect.runtime.universe.runtimeMirror

/**
 * Unit-level coverage of the class-level @CompiledJson options: onUnknown=FAIL,
 * objectFormatPolicy, formats (ARRAY/dual) and naming strategies. End-to-end
 * behavior is covered by GeneratorE2ESpec.
 */
class GeneratorClassOptionsSpec extends Specification {
  private val mirror = runtimeMirror(getClass.getClassLoader)
  private val loader = getClass.getClassLoader

  private def shapeOf(cls: Class[_]) = ModelShape.extract(mirror, cls)

  private def shapeOfChecked(cls: Class[_]) =
    shapeOf(cls).getOrElse(sys.error(s"expected a shape for ${cls.getName}"))

  private def build(cls: Class[_]): String =
    ScalaCodeGenerator.build(shapeOfChecked(cls), "_X_DslJsonConverter")

  private def stderrOf(block: => Any): String = {
    val buf = new java.io.ByteArrayOutputStream
    Console.withErr(new java.io.PrintStream(buf)) { block }
    new String(buf.toByteArray, "UTF-8")
  }

  "class-level options extraction" >> {
    "reads onUnknown" >> {
      shapeOfChecked(classOf[models.TUnknownFail]).onUnknown must_=== "FAIL"
      shapeOfChecked(classOf[models.TAll]).onUnknown must_=== "DEFAULT"
    }

    "reads objectFormatPolicy" >> {
      shapeOfChecked(classOf[models.TPolicyFull]).objectFormatPolicy must_=== "FULL"
      shapeOfChecked(classOf[models.TPolicyMinimal]).objectFormatPolicy must_=== "MINIMAL"
      shapeOfChecked(classOf[models.TPolicyNonNull]).objectFormatPolicy must_=== "NON_NULL"
      shapeOfChecked(classOf[models.TExplicitPolicy]).objectFormatPolicy must_=== "EXPLICIT"
      shapeOfChecked(classOf[models.TAll]).objectFormatPolicy must_=== "DEFAULT"
    }

    "reads formats" >> {
      shapeOfChecked(classOf[models.TArrayOnly]).formats must_=== Seq("ARRAY")
      shapeOfChecked(classOf[models.TDualObjectFirst]).formats must_=== Seq("OBJECT", "ARRAY")
      shapeOfChecked(classOf[models.TDualArrayFirst]).formats must_=== Seq("ARRAY", "OBJECT")
      shapeOfChecked(classOf[models.TAll]).formats must beEmpty
    }

    "reads naming strategy options" >> {
      // the deprecated minified flag is folded into the naming strategy at extraction time
      shapeOfChecked(classOf[models.TMinified]).namingStrategy must_=== Some("com.dslplatform.json.processor.MinifiedNaming")
      shapeOfChecked(classOf[models.TStrategy]).namingStrategy must_=== Some("com.dslplatform.json.codegen.models.SuffixNaming")
      shapeOfChecked(classOf[models.TAll]).namingStrategy must beNone
    }
  }

  "objectFormatPolicy code generation" >> {
    "MINIMAL forces the minimal writer flags" >> {
      val src = build(classOf[models.TPolicyMinimal])
      src must contain("private val omitDefaults = true")
      src must contain("private val alwaysSerialize = false")
    }

    "FULL forces the full writer flags" >> {
      val src = build(classOf[models.TPolicyFull])
      src must contain("private val omitDefaults = false")
      src must contain("private val alwaysSerialize = true")
    }

    "NON_NULL keeps primitives but omits null references" >> {
      val src = build(classOf[models.TPolicyNonNull])
      src must contain("private val omitDefaults = false")
      src must contain("private val alwaysSerialize = false")
      src must contain("!omitDefaults || instance.i != 0")
    }

    "DEFAULT inherits the runtime settings" >> {
      val src = build(classOf[models.TAll])
      src must contain("private val omitDefaults = json.omitDefaults")
      src must contain("private val alwaysSerialize = !json.omitDefaults && !json.omitNulls")
    }
  }

  "onUnknown=FAIL code generation" >> {
    "emits the Java processor's unknown-property error" >> {
      val src = build(classOf[models.TUnknownFail])
      src must contain("""throw reader.newParseErrorWith("Unknown property detected", __unknown.length + 3, "", "Unknown property detected", __unknown, "")""")
      src must not contain "reader.skip()"
    }

    "keeps skipping unknown properties by default" >> {
      val src = build(classOf[models.TAll])
      src must contain("reader.skip()")
      src must not contain "Unknown property detected"
    }
  }

  "EXPLICIT object format policy" >> {
    "keeps only annotated properties of plain classes" >> {
      val shape = shapeOfChecked(classOf[models.TExplicitPlain])
      shape.fields.map(_.name) must_=== Seq("px")
      val src = build(classOf[models.TExplicitPlain])
      src must not contain "other"
    }

    "skips case classes with unannotated constructor parameters" >> {
      shapeOf(classOf[models.TExplicitBad]) must beNone
      stderrOf(shapeOf(classOf[models.TExplicitBad])) must contain("TExplicitBad")
      stderrOf(shapeOf(classOf[models.TExplicitBad])) must contain("EXPLICIT")
    }
  }

  "array format validation" >> {
    "skips duplicate indexes" >> {
      shapeOf(classOf[models.TArrayDupIndex]) must beNone
      stderrOf(shapeOf(classOf[models.TArrayDupIndex])) must contain("duplicate index")
    }

    "skips plain classes with multiple unindexed properties" >> {
      shapeOf(classOf[models.TArrayPlainNoIndex]) must beNone
      stderrOf(shapeOf(classOf[models.TArrayPlainNoIndex])) must contain("all properties must have index order defined")
    }

    "allows case classes without indexes (declaration order)" >> {
      val shape = shapeOfChecked(classOf[models.TArrayNoIndex])
      shape.fields.map(_.index) must_=== Seq(-1, -1)
    }

    "allows fully indexed plain classes" >> {
      shapeOfChecked(classOf[models.TArrayPlain]).fields.map(_.index).sorted must_=== Seq(0, 1)
    }
  }

  "array format code generation" >> {
    "emits positional reads and nameless writes" >> {
      val src = build(classOf[models.TArrayOnly])
      src must contain("""throw reader.newParseError("Expecting '[' for object start")""")
      src must contain("""throw reader.newParseError("Expecting ',' for other object elements")""")
      src must contain("""throw reader.newParseError("Expecting ']' for object end")""")
      // the writer has no property names — positions carry the meaning
      src must not contain "writeAscii"
      src must contain("new com.dslplatform.json.codegen.models.TArrayOnly(second, first)")
    }

    "wires delegates into array converters" >> {
      val src = build(classOf[models.TArrayDelegates])
      src must contain("delegateReader0: com.dslplatform.json.JsonReader.ReadObject[scala.collection.immutable.List[String]]")
      src must contain("Generics.makeParameterizedType(classOf[scala.collection.immutable.List[_]], classOf[String])")
    }

    "handles arrays without properties" >> {
      // an ARRAY-formatted class needs properties to be meaningful, but the emission must stay valid
      val shape = shapeOfChecked(classOf[models.TEmpty])
      val src = ScalaCodeGenerator.build(shape.copy(formats = Seq("ARRAY")), "_X_DslJsonConverter")
      src must contain("""throw reader.newParseError("Expecting ']' for object end")""")
      src must contain("new com.dslplatform.json.codegen.models.TEmpty()")
    }
  }

  "dual format code generation" >> {
    "registers a FormatDescription with the primary format first" >> {
      val src = build(classOf[models.TDualObjectFirst])
      // no imports at all — the library types are written out in full
      src must not contain "import "
      src must contain("new TObjectFormatConverter(json)")
      src must contain("new TArrayFormatConverter(json)")
      src must contain("""new com.dslplatform.json.runtime.FormatDescription(classOf[com.dslplatform.json.codegen.models.TDualObjectFirst], objectConverter, arrayConverter, true, "TDualObjectFirst", json)""")
      src must contain("json.registerReader(classOf[com.dslplatform.json.codegen.models.TDualObjectFirst], description)")
      src must contain("json.registerWriter(classOf[com.dslplatform.json.codegen.models.TDualObjectFirst], description)")
      // both parse strategies are present
      src must contain("class TObjectFormatConverter")
      src must contain("class TArrayFormatConverter")
      src must contain("""throw reader.newParseError("Expecting '{' for object start")""")
      src must contain("""throw reader.newParseError("Expecting '[' for object start")""")
    }

    "respects the declared format order" >> {
      val src = build(classOf[models.TDualArrayFirst])
      src must contain("arrayConverter, false, \"TDualArrayFirst\"")
    }

    "gates registration on delegate availability" >> {
      val shape = shapeOfChecked(classOf[models.TAll])
      val src = ScalaCodeGenerator.build(shape.copy(formats = Seq("OBJECT", "ARRAY")), "_X_DslJsonConverter")
      src must contain("if (delegateReader0 != null && delegateWriter0 != null &&")
      src must contain("new TObjectFormatConverter(json, delegateReader0, delegateReader1, delegateReader2, delegateWriter0, delegateWriter1, delegateWriter2)")
    }
  }

  "naming strategies" >> {
    "minifies names with the built-in MinifiedNaming" >> {
      val shape = ModelShape.applyNaming(shapeOfChecked(classOf[models.TMinified]), loader).getOrElse(sys.error("expected naming"))
      shape.fields.map(f => (f.name, f.jsonName)) must_=== Seq("number" -> "n", "name" -> "n0", "nickname" -> "n1")
    }

    "applies custom strategies" >> {
      val shape = ModelShape.applyNaming(shapeOfChecked(classOf[models.TStrategy]), loader).getOrElse(sys.error("expected naming"))
      shape.fields.map(f => (f.name, f.jsonName)) must_=== Seq("value" -> "value_x", "label" -> "label_x")
    }

    "keeps names when no strategy is set" >> {
      ModelShape.applyNaming(shapeOfChecked(classOf[models.TAll]), loader).map(_.fields) must beSome(shapeOfChecked(classOf[models.TAll]).fields)
    }

    "skips strategies that are not NamingStrategy implementations" >> {
      val err = stderrOf(ModelShape.applyNaming(shapeOfChecked(classOf[models.TBadStrategy]), loader))
      err must contain("does not implement")
      ModelShape.applyNaming(shapeOfChecked(classOf[models.TBadStrategy]), loader) must beNone
    }

    "skips unloadable strategies" >> {
      val shape = shapeOfChecked(classOf[models.TAll]).copy(namingStrategy = Some("com.dslplatform.json.codegen.models.MissingStrategy"))
      val err = stderrOf(ModelShape.applyNaming(shape, loader))
      err must contain("MissingStrategy")
      ModelShape.applyNaming(shape, loader) must beNone
    }

    "applies strategies on the keyed API" >> {
      val shape = ModelShape.applyNaming(shapeOfChecked(classOf[models.TKeyedNaming]), loader).getOrElse(sys.error("expected naming"))
      // the keyed strategy renames the implicit property and leaves the explicit one alone
      shape.fields.map(f => (f.name, f.jsonName)) must_=== Seq("value" -> "p_value", "label" -> "fixed")
    }

    "applies the build wide default when the class has no strategy" >> {
      val shape = ModelShape
        .applyNaming(shapeOfChecked(classOf[models.TAll]), loader, Some("com.dslplatform.json.codegen.models.PrefixNaming"))
        .getOrElse(sys.error("expected naming"))
      shape.fields.map(_.jsonName) must_=== Seq("p_i", "p_l", "p_d", "p_b", "p_s", "p_o", "p_oi", "p_n")
    }

    "prefers the class level strategy over the build wide default" >> {
      val shape = ModelShape
        .applyNaming(shapeOfChecked(classOf[models.TStrategy]), loader, Some("com.dslplatform.json.codegen.models.PrefixNaming"))
        .getOrElse(sys.error("expected naming"))
      shape.fields.map(f => (f.name, f.jsonName)) must_=== Seq("value" -> "value_x", "label" -> "label_x")
    }

    "keeps explicit names (aliases pass through MinifiedNaming unchanged)" >> {
      val shape = shapeOfChecked(classOf[models.TAttr]).copy(namingStrategy = Some("com.dslplatform.json.processor.MinifiedNaming"))
      val named = ModelShape.applyNaming(shape, loader).getOrElse(sys.error("expected naming"))
      named.fields.map(f => (f.name, f.jsonName)) must_=== Seq("a" -> "custom_name", "b" -> "b2")
    }
  }
}
