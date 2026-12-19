package com.dslplatform.json.codegen.models

import com.dslplatform.json.{CompiledJson, JsonAttribute, JsonReader, JsonWriter, StringConverter}

/** Reverses strings on the wire — exercises @JsonAttribute(converter = ...). */
class ReversedString
object ReversedString {
  val JSON_READER: JsonReader.ReadObject[String] = new JsonReader.ReadObject[String] {
    def read(reader: JsonReader[_]): String = StringConverter.deserializeNullable(reader) match {
      case null => null
      case s => new StringBuilder(s).reverse.toString()
    }
  }
  val JSON_WRITER: JsonWriter.WriteObject[String] = new JsonWriter.WriteObject[String] {
    def write(writer: JsonWriter, value: String): Unit =
      if (value == null) writer.writeNull()
      else StringConverter.serializeNullable(new StringBuilder(value).reverse.toString(), writer)
  }
}

/** Transports byte arrays as UTF-8 strings — converter on a non-trivial reference type. */
class BytesConverter
object BytesConverter {
  val JSON_READER: JsonReader.ReadObject[Array[Byte]] = new JsonReader.ReadObject[Array[Byte]] {
    def read(reader: JsonReader[_]): Array[Byte] = {
      val s = StringConverter.deserializeNullable(reader)
      if (s == null) null else s.getBytes("UTF-8")
    }
  }
  val JSON_WRITER: JsonWriter.WriteObject[Array[Byte]] = new JsonWriter.WriteObject[Array[Byte]] {
    def write(writer: JsonWriter, value: Array[Byte]): Unit =
      if (value == null) writer.writeNull()
      else StringConverter.serializeNullable(new String(value, "UTF-8"), writer)
  }
}

/** Invalid converter — missing JSON_WRITER, so classes using it must be skipped by the generator. */
class NoWriteConverter
object NoWriteConverter {
  val JSON_READER: JsonReader.ReadObject[String] = new JsonReader.ReadObject[String] {
    def read(reader: JsonReader[_]): String = StringConverter.deserializeNullable(reader)
  }
}

@CompiledJson
case class TIgnored(
  @JsonAttribute(ignore = true) secret: String,
  visible: Int
)

@CompiledJson
case class TMandatory(
  @JsonAttribute(mandatory = true) a: Int,
  @JsonAttribute(mandatory = true) b: String
)

// one mandatory only, mixed with a normal property
@CompiledJson
case class TMandatorySingle(
  @JsonAttribute(mandatory = true) a: Int,
  @JsonAttribute(mandatory = true) b: String
)

// one inferred-mandatory property (no constructor default) next to a defaulted one —
// the single-property check must not gain aggregation branches
@CompiledJson
case class TInferredSingle(
  a: Int = 1,
  b: Int
)

@CompiledJson
case class TIndexed(
  @JsonAttribute(index = 2) c: String,
  d: Int,
  @JsonAttribute(index = 1) a: String,
  b: Long
)

@CompiledJson
case class TAlwaysAttr(
  @JsonAttribute(includeToMinimal = JsonAttribute.IncludePolicy.ALWAYS, nullable = true) always: String,
  @JsonAttribute(includeToMinimal = JsonAttribute.IncludePolicy.ALWAYS) alwaysZero: Int,
  @JsonAttribute(nullable = true) opt: String
)

// explicit mandatory forces writes; inferred (no-default) mandatory is read-only
@CompiledJson
case class TMandatoryWrite(
  @JsonAttribute(mandatory = true) req: Int,
  plain: Int
)

// nullable = true mandatory writes null; strict mandatory throws on null (under omit)
@CompiledJson
case class TMandatoryNullable(
  @JsonAttribute(mandatory = true, nullable = true) n: String
)

@CompiledJson
case class TMandatoryStrictNull(
  @JsonAttribute(mandatory = true) s: String
)

// explicit mandatory beats a ctor default: still an error when missing on read
@CompiledJson
case class TMandatoryWithDefault(
  @JsonAttribute(mandatory = true) x: Int = 5
)

@CompiledJson
case class TConv(
  @JsonAttribute(converter = classOf[ReversedString], nullable = true) s: String,
  n: Int
)

@CompiledJson
case class TConvArray(
  @JsonAttribute(converter = classOf[BytesConverter]) bytes: Array[Byte]
)

// ignored property with a primitive type — still needs a constructor argument
@CompiledJson
case class TIgnoredPrimitive(
  @JsonAttribute(ignore = true) count: Int,
  @JsonAttribute(ignore = true) flag: Boolean,
  name: String
)

// nullable is intentionally ignored by the Scala generator (Option[X] is the Scala idiom)
@CompiledJson
case class TNullableIgnored(
  @JsonAttribute(nullable = false) s: String
)

// invalid converter usage — generator must skip the class, runtime reflection takes over
@CompiledJson
case class TBadConverter(
  @JsonAttribute(converter = classOf[NoWriteConverter]) x: String
)

// converter on a primitive — generator must skip the class
@CompiledJson
case class TConvPrimitive(
  @JsonAttribute(converter = classOf[ReversedString]) i: Int
)

// no properties at all
@CompiledJson
case class TEmpty()

// every property ignored — converter with an empty property set
@CompiledJson
case class TAllIgnored(
  @JsonAttribute(ignore = true) x: Int,
  @JsonAttribute(ignore = true) y: String
)

// duplicate JSON names (via explicit name) — generator must skip the class
@CompiledJson
case class TDuplicate(
  @JsonAttribute(name = "x") a: Int,
  @JsonAttribute(name = "x") b: Int
)

// plain class: annotations live on the backing fields
@CompiledJson
class TPlainAttr {
  @JsonAttribute(name = "px_json", mandatory = true) var px: Int = 0
  @JsonAttribute(ignore = true) var hidden: String = null
  @JsonAttribute(index = 1) var ordered: String = null
  var other: Long = 0L
}

// constructor defaults drive missing-property behavior: defaulted params deserialize
// to the declared default, params without one are inferred mandatory (missing → error)
@CompiledJson
case class TDefaults(
  bd: BigDecimal = BigDecimal(5),
  s: String = "hi",
  l: List[Int] = List(1, 2),
  req: Int
)

// the declared default wins over the nullable = false coercion init
@CompiledJson
case class TDefaultNullable(
  @JsonAttribute(nullable = false) d: BigDecimal = BigDecimal(7)
)

// inner class: the default getter reference must resolve through the binary name
object TInnerHolder {
  @CompiledJson
  case class TInnerDef(x: Int = 9, y: String = "iy")
}

// converter with JSON_DEFAULT — Java's ConverterInfo.defaultValue: the generated code
// uses "42" instead of the type default when the property is missing (var init),
// coerced (nullable = false) or default-written. The bare class carries the FQCN for
// classOf; the object holds the members (same pattern as ReversedString). Converters on
// primitives stay rejected (Java parity), so the default flows through a reference type.
class StringDefaultConv
object StringDefaultConv {
  val JSON_READER: JsonReader.ReadObject[String] = new JsonReader.ReadObject[String] {
    def read(reader: JsonReader[_]): String = StringConverter.deserializeNullable(reader)
  }
  val JSON_WRITER: JsonWriter.WriteObject[String] = new JsonWriter.WriteObject[String] {
    def write(writer: JsonWriter, value: String): Unit =
      if (value == null) writer.writeNull() else StringConverter.serialize(value, writer)
  }
  val JSON_DEFAULT: String = "42"
}

@CompiledJson
case class TConvDefault(
  @JsonAttribute(converter = classOf[StringDefaultConv]) n: String = null,
  other: String = ""
)

// the idiomatic Scala accessor form: `def jsonDefault` (a `val jsonDefault` compiles to
// the same accessor) — accepted alongside the Java names
class CamelDefaultConv
object CamelDefaultConv {
  val JSON_READER: JsonReader.ReadObject[String] = new JsonReader.ReadObject[String] {
    def read(reader: JsonReader[_]): String = StringConverter.deserializeNullable(reader)
  }
  val JSON_WRITER: JsonWriter.WriteObject[String] = new JsonWriter.WriteObject[String] {
    def write(writer: JsonWriter, value: String): Unit =
      if (value == null) writer.writeNull() else StringConverter.serialize(value, writer)
  }
  def jsonDefault: String = "7"
}

@CompiledJson
case class TConvCamel(
  @JsonAttribute(converter = classOf[CamelDefaultConv]) v: String = null,
  other: String = ""
)

// type-level association: a standalone @JsonConverter for a non-struct type converts
// properties of that type automatically — it beats the default delegate/probe
// behaviour and loses to an explicit @JsonAttribute(converter = ...)

class JsonbTarget {
  var v: String = _
}

@com.dslplatform.json.JsonConverter(target = classOf[JsonbTarget])
class JsonbTargetConv

object JsonbTargetConv {
  val JSON_READER: JsonReader.ReadObject[JsonbTarget] = new JsonReader.ReadObject[JsonbTarget] {
    def read(reader: JsonReader[_]): JsonbTarget = {
      val t = new JsonbTarget
      t.v = StringConverter.deserializeNullable(reader)
      t
    }
  }
  val JSON_WRITER: JsonWriter.WriteObject[JsonbTarget] = new JsonWriter.WriteObject[JsonbTarget] {
    def write(writer: JsonWriter, value: JsonbTarget): Unit =
      if (value == null) writer.writeNull() else StringConverter.serialize(value.v, writer)
  }
}

@CompiledJson
case class TAssoc(
  @JsonAttribute(nullable = true) auto: JsonbTarget = null,
  @JsonAttribute(converter = classOf[ReversedString], nullable = true) explicit: String = null
)

// a converter target inside a wrapper: the wrapped field is read through a runtime delegate
// (OptionAnalyzer), so generation only emits the target's type lookup expression — the target
// itself must be resolvable at runtime (analyzer or a registered converter)
@CompiledJson
case class TAssocWrapped(
  wrapped: Option[JsonbTarget] = None
)

// the Java converter declaration forms: legacy read/write methods and getJSON_READER/
// getJSON_WRITER accessors (the converters are the Java classes in src/test/java) —
// the generator validates them and emits references through the declared members
@CompiledJson
case class TLegacyField(
  @JsonAttribute(converter = classOf[TLegacyConv], nullable = true) s: String = null
)

@CompiledJson
case class TGetterField(
  @JsonAttribute(converter = classOf[TGetterConv], nullable = true) s: String = null
)

/**
 * Instance-reuse binding fixture: a converter whose JSON_BINDER reuses the field
 * instance (constructing only when it is null — the BindObject contract Java relies
 * on in the generated bind path). The plain class below exercises the delegation:
 * the generated bind emits BindableConvHolder.JSON_BINDER.bind(reader, inst.target).
 */
class BindTarget {
  var v: String = _
}

class BindableConvHolder
object BindableConvHolder {
  val JSON_READER: JsonReader.ReadObject[BindTarget] = new JsonReader.ReadObject[BindTarget] {
    def read(reader: JsonReader[_]): BindTarget = {
      if (reader.wasNull()) null
      else {
        val t = new BindTarget
        t.v = StringConverter.deserializeNullable(reader)
        t
      }
    }
  }
  val JSON_WRITER: JsonWriter.WriteObject[BindTarget] = new JsonWriter.WriteObject[BindTarget] {
    def write(writer: JsonWriter, value: BindTarget): Unit =
      if (value == null) writer.writeNull()
      else StringConverter.serializeNullable(value.v, writer)
  }
  val JSON_BINDER: JsonReader.BindObject[BindTarget] = new JsonReader.BindObject[BindTarget] {
    def bind(reader: JsonReader[_], instance: BindTarget): BindTarget = {
      if (reader.wasNull()) return null
      val t = if (instance == null) new BindTarget else instance
      t.v = StringConverter.deserializeNullable(reader)
      t
    }
  }
}

@CompiledJson
class TPlainBind {
  @JsonAttribute(converter = classOf[BindableConvHolder], nullable = true) var target: BindTarget = _
  var note: String = _
}
