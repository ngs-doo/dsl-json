package com.dslplatform.json.codegen

import com.dslplatform.json.DslJson
import org.specs2.mutable.Specification

import scala.reflect.runtime.universe.runtimeMirror

/**
 * Unit-level coverage of the additional types added in phase 3: Float/Short/Byte
 * scalars, BigDecimal/BigInt, UUID and JVM arrays. End-to-end behavior is covered
 * by GeneratorE2ESpec.
 */
class GeneratorTypesSpec extends Specification {
  private val mirror = runtimeMirror(getClass.getClassLoader)
  private val loader = getClass.getClassLoader

  /** TypeSupport-style probe: a DslJson with the core converters and ConfigureScala loaded. */
  private val probe = new DslJson[Any](new DslJson.Settings[Any]().includeServiceLoader(loader))

  private def in(fullName: String): FieldKind = FieldKind.Inline(InlineTable.find(fullName).get)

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

  "type classification" >> {
    "classifies Float, Short and Byte" >> {
      val shape = shapeOfChecked(classOf[models.TExtraScalars])
      shape.fields.map(_.kind) must_=== Seq(in("scala.Float"), in("scala.Short"), in("scala.Byte"))
    }

    "classifies BigDecimal, BigInt and UUID" >> {
      val shape = shapeOfChecked(classOf[models.TExtraDecimal])
      shape.fields.map(_.kind) must_=== Seq(in("scala.math.BigDecimal"), in("scala.math.BigInt"), in("java.util.UUID"))
    }

    "classifies JVM arrays as ArrayOf delegates" >> {
      val shape = shapeOfChecked(classOf[models.TExtraArrays])
      shape.fields.map(_.kind) must_=== Seq(
        FieldKind.ArrayOf(in("scala.Int")),
        FieldKind.ArrayOf(in("scala.Long")),
        FieldKind.ArrayOf(in("scala.Double")),
        FieldKind.ArrayOf(in("scala.Float")),
        FieldKind.ArrayOf(in("scala.Short")),
        FieldKind.ArrayOf(in("scala.Byte")),
        FieldKind.ArrayOf(in("scala.Boolean")),
        FieldKind.Option(FieldKind.ArrayOf(in("scala.Int"))),
        FieldKind.Collection(in("scala.Float"), "scala.collection.immutable.List"))
    }

    "accepts String arrays — ConfigureScala registers the library's ArrayAnalyzer" >> {
      val shape = ModelShape.extract(mirror, classOf[models.TArrayString], Some(probe))
        .getOrElse(sys.error("expected a shape for TArrayString"))
      shape.fields.head.kind must_=== FieldKind.ArrayOf(in("java.lang.String"))
    }

    "omits char scalars from the generated converter" >> {
      val shape = shapeOf(classOf[models.TCharField]).getOrElse(sys.error("expected a shape"))
      shape.fields must beEmpty
      stderrOf(shapeOf(classOf[models.TCharField])) must contain("Char")
    }
  }

  "scalar type code generation" >> {
    "emits inline NumberConverter calls" >> {
      val src = build(classOf[models.TExtraScalars])
      src must contain("var f: Float = 0.0f")
      src must contain("var s: Short = 0")
      src must contain("var b: Byte = 0")
      src must contain("NumberConverter.deserializeFloat(reader)")
      src must contain("NumberConverter.deserializeShort(reader)")
      src must contain("NumberConverter.deserializeInt(reader).toByte")
      src must contain("NumberConverter.serialize(instance.f, writer)")
      src must contain("NumberConverter.SHORT_WRITER.write(writer, instance.s)")
      src must contain("NumberConverter.serialize(instance.b.toLong, writer)")
      src must contain("!omitDefaults || instance.f != 0.0f")
      src must contain("!omitDefaults || instance.s != 0")
      src must contain("!omitDefaults || instance.b != 0")
    }
  }

  "BigDecimal/BigInt/UUID code generation" >> {
    "emits null-guarded decimal reads and writes" >> {
      val src = build(classOf[models.TExtraDecimal])
      src must contain("var d: scala.BigDecimal = null")
      src must contain("var bi: scala.BigInt = null")
      src must contain("var u: java.util.UUID = null")
      src must contain("if (reader.wasNull()) null else scala.BigDecimal(com.dslplatform.json.NumberConverter.deserializeDecimal(reader))")
      src must contain("if (reader.wasNull()) null else scala.BigInt(com.dslplatform.json.NumberConverter.deserializeBigInteger(reader))")
      src must contain("if (instance.d == null) writer.writeNull() else com.dslplatform.json.NumberConverter.serializeNullable(instance.d.bigDecimal, writer)")
      src must contain("if (instance.bi == null) writer.writeNull() else com.dslplatform.json.NumberConverter.serialize(instance.bi.bigInteger, writer)")
    }

    "inlines UUID and resolves arrays as delegates (pass-through by default)" >> {
      val src = build(classOf[models.TExtraDecimal])
      // UUID is in the inline table — this class has no delegate lookups at all
      src must not contain "tryFindReader"
      src must contain("if (reader.wasNull()) null else com.dslplatform.json.UUIDConverter.deserialize(reader)")
      src must contain("com.dslplatform.json.UUIDConverter.WRITER.write(writer, instance.u)")
      val arr = build(classOf[models.TExtraArrays])
      arr must contain("delegateReader0: com.dslplatform.json.JsonReader.ReadObject[Array[Int]]")
      arr must contain("classOf[Array[Int]]")
      arr must contain("classOf[Array[Boolean]]")
      arr must contain("var ai: Array[Int] = null")
      arr must contain("var abo: Array[Boolean] = null")
      arr must contain("Generics.makeParameterizedType(classOf[Option[_]], classOf[Array[Int]])")
    }
  }

  "nullable = false coercion" >> {
    "keeps explicit values and strips them for types without defaults" >> {
      val shape = shapeOfChecked(classOf[models.TNullableCoercion])
      shape.fields.map(f => (f.name, f.nullable)) must_=== Seq(
        "s" -> Some(false), "d" -> Some(false), "bi" -> Some(false), "u" -> Some(false), "ai" -> Some(false), "n" -> None)
      val explicit = shapeOfChecked(classOf[models.TNullableExplicit])
      explicit.fields.map(_.nullable) must_=== Seq(Some(true))
    }

    "coerces collections like BigDecimal — empty defaults, no warning" >> {
      val shape = shapeOfChecked(classOf[models.TNullableNoDefault])
      shape.fields.map(f => (f.name, f.nullable)) must_=== Seq("xs" -> Some(false), "a" -> None)
      val err = stderrOf(shapeOf(classOf[models.TNullableNoDefault]))
      err must not contain "ignored"
      val src = ScalaCodeGenerator.build(shape, "_X_DslJsonConverter")
      src must contain("var xs: scala.collection.immutable.List[String] = Nil")
    }

    "strips nullable = false for types without a default — strict, no warning" >> {
      val shape = shapeOfChecked(classOf[models.TNullableNested])
      shape.fields.map(f => (f.name, f.nullable)) must_=== Seq("inner" -> None)
      val err = stderrOf(shapeOf(classOf[models.TNullableNested]))
      err must not contain "ignored"
    }

    "ignores nullable = false on primitives and Option (exempt)" >> {
      val shape = shapeOfChecked(classOf[models.TNullableExempt])
      shape.fields.map(f => (f.name, f.nullable)) must_=== Seq("i" -> None, "o" -> None)
      val err = stderrOf(shapeOf(classOf[models.TNullableExempt]))
      err must not contain "ignored"
    }

    "initializes coercing fields with the type defaults" >> {
      val src = build(classOf[models.TNullableCoercion])
      src must contain("var s: String = " + "\"\"")
      src must contain("var d: scala.BigDecimal = com.dslplatform.json.BigDecimalZero")
      src must contain("var bi: scala.BigInt = com.dslplatform.json.BigIntZero")
      src must contain("var u: java.util.UUID = com.dslplatform.json.UUIDConverter.MIN_UUID")
      src must contain("var ai: Array[Int] = Array.empty[Int]")
      // unset fields keep null initialization
      src must contain("var n: String = null")
    }

    "coerces JSON null to the defaults on read" >> {
      val src = build(classOf[models.TNullableCoercion])
      src must contain("if (reader.wasNull()) \"\" else com.dslplatform.json.StringConverter.deserializeNullable(reader)")
      src must contain("if (reader.wasNull()) com.dslplatform.json.BigDecimalZero else scala.BigDecimal(com.dslplatform.json.NumberConverter.deserializeDecimal(reader))")
      src must contain("if (reader.wasNull()) com.dslplatform.json.BigIntZero else scala.BigInt(com.dslplatform.json.NumberConverter.deserializeBigInteger(reader))")
      src must contain("if (reader.wasNull()) com.dslplatform.json.UUIDConverter.MIN_UUID else com.dslplatform.json.UUIDConverter.deserialize(reader)")
      src must contain("if (reader.wasNull()) Array.empty[Int] else delegateReader")
      // unset fields read through without coercion
      src must contain("n = com.dslplatform.json.StringConverter.deserializeNullable(reader)")
    }

    "coerces null values to the defaults on write" >> {
      val src = build(classOf[models.TNullableCoercion])
      src must contain("if (instance.s == null) com.dslplatform.json.StringConverter.serialize(\"\", writer) else com.dslplatform.json.StringConverter.serializeNullable(instance.s, writer)")
      src must contain("if (instance.d == null) com.dslplatform.json.NumberConverter.serialize(java.math.BigDecimal.ZERO, writer) else com.dslplatform.json.NumberConverter.serializeNullable(instance.d.bigDecimal, writer)")
      src must contain("if (instance.bi == null) com.dslplatform.json.NumberConverter.serialize(java.math.BigInteger.ZERO, writer) else com.dslplatform.json.NumberConverter.serialize(instance.bi.bigInteger, writer)")
      src must contain("if (instance.u == null) com.dslplatform.json.UUIDConverter.WRITER.write(writer, com.dslplatform.json.UUIDConverter.MIN_UUID) else com.dslplatform.json.UUIDConverter.WRITER.write(writer, instance.u)")
      src must contain("if (instance.ai == null) delegateWriter0.write(writer, Array.empty[Int]) else delegateWriter0.write(writer, instance.ai)")
      // unset fields write without coercion
      src must contain("StringConverter.serializeNullable(instance.n, writer)")
    }

    "coerces in array format too" >> {
      val shape = shapeOfChecked(classOf[models.TNullableCoercion])
      val src = ScalaCodeGenerator.build(shape.copy(formats = Seq("ARRAY")), "_X_DslJsonConverter")
      src must contain("if (instance.s == null) com.dslplatform.json.StringConverter.serialize(\"\", writer) else")
      src must contain("if (reader.wasNull()) \"\" else com.dslplatform.json.StringConverter.deserializeNullable(reader)")
    }
  }

  "open delegate fallback" >> {
    "classifies unknown but registered types as Delegate" >> {
      val shape = ModelShape.extract(mirror, classOf[models.TDelegateType], Some(probe)).getOrElse(sys.error("expected a shape"))
      shape.fields.head.kind must_=== FieldKind.Delegate("java.time.LocalDate")
      val src = ScalaCodeGenerator.build(shape, "_X_DslJsonConverter")
      src must contain("""val delegateReader0: com.dslplatform.json.JsonReader.ReadObject[java.time.LocalDate] = json.tryFindReader(classOf[java.time.LocalDate])""")
      src must contain("var when: java.time.LocalDate = null")
    }

    "retains types without a registered converter via the probe as lazy delegates" >> {
      val shape = ModelShape.extract(mirror, classOf[models.TUnresolvable], Some(probe)).getOrElse(sys.error("expected a shape"))
      shape.fields.head.kind must_=== FieldKind.LazyNested("java.io.File")
      val err = stderrOf(ModelShape.extract(mirror, classOf[models.TUnresolvable], Some(probe)))
      err must contain("java.io.File")
      err must contain("no registered converter")
    }

    "skips probe validation when no probe is available" >> {
      val shape = ModelShape.extract(mirror, classOf[models.TUnresolvable]).getOrElse(sys.error("expected a shape"))
      shape.fields.head.kind must_=== FieldKind.Delegate("java.io.File")
    }
  }

  "strict null rejection for unset fields" >> {
    "emits read and write guards for reference fields" >> {
      val src = build(classOf[models.TBareStrict])
      src must contain("""if (reader.wasNull()) throw reader.newParseErrorWith("Null value found for non-null attribute", "s"); s = com.dslplatform.json.StringConverter.deserializeNullable(reader)""")
      src must contain("""if (instance.s == null) throw new com.dslplatform.json.ConfigurationException("Property 's' is not allowed to be null"); com.dslplatform.json.StringConverter.serializeNullable(instance.s, writer)""")
      // no imports at all — the library types are written out in full, so there is no import
      // list for -Ywarn-unused/-Xfatal-warnings to trip over; and no Boolean field here
      src must not contain "import "
      src must not contain "BoolConverter"
      src must not contain "NumberConverter"
      // nested class and collection fields guard the same way
      src must contain("""if (reader.wasNull()) throw reader.newParseErrorWith("Null value found for non-null attribute", "n"); n = delegateReader""")
      src must contain("""if (reader.wasNull()) throw reader.newParseErrorWith("Null value found for non-null attribute", "l"); l = delegateReader""")
    }

    "primitives get the read guard but no write guard" >> {
      val src = build(classOf[models.TExtraScalars])
      src must contain("""if (reader.wasNull()) throw reader.newParseErrorWith("Null value found for non-null attribute", "f"); f = com.dslplatform.json.NumberConverter.deserializeFloat(reader)""")
      src must not contain "ConfigurationException"
    }

    "nullable = true fields carry no guards" >> {
      val src = build(classOf[models.TNullableExplicit])
      src must not contain "newParseErrorWith"
      src must not contain "ConfigurationException"
    }
  }

  "Case objects" >> {
    val pkg = "com.dslplatform.json.codegen.models"

    "extract module shapes without fields" >> {
      val shape = shapeOfChecked(classOf[models.TCents.type])
      shape.isModule must beTrue
      shape.isCase must beTrue
      shape.fields must beEmpty
      shapeOfChecked(classOf[models.TToken.type]).isModule must beTrue
    }

    "emit the object reference in type and value positions" >> {
      val src = build(classOf[models.TCents.type])
      // type positions carry the singleton type — its runtime class is the module class
      src must contain(s"classOf[$pkg.TCents.type]")
      src must contain(s"extends com.dslplatform.json.JsonReader.ReadObject[$pkg.TCents.type]")
      src must contain(s"instance: $pkg.TCents.type")
      // construction is the object reference — `new` would break compilation and MODULE$ identity
      src must contain(s"    $pkg.TCents\n")
      src must not contain(s"new $pkg.TCents")
    }

    "reject ARRAY format" >> {
      val err = stderrOf(shapeOf(classOf[models.TTokenArr.type]))
      err must contain("case objects support the OBJECT format only")
      shapeOf(classOf[models.TTokenArr.type]) must beNone
    }
  }
}
