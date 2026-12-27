package com.dslplatform.json.codegen

import com.dslplatform.json.{DslJson, JsonAttribute}
import com.dslplatform.json.processor.{AttributeInfo, MinifiedNaming, NamingStrategy, PropertyInfo}

import javax.lang.model.element.Name
import javax.lang.model.`type`.{TypeKind, TypeMirror}

import scala.reflect.runtime.{universe => ru}

/** Compile-time shape of a (case) class, extracted via scala-reflect. */
sealed trait FieldKind
object FieldKind {
  case class Inline(spec: InlineSpec) extends FieldKind
  case class Nested(scalaName: String, shape: CaseClassShape, args: Seq[FieldKind] = Nil) extends FieldKind
  /**
   * A back-reference into a shape being extracted. Resolving it during the converter's own
   * configure would hit the external-converter re-entrancy guard and come back null, so the
   * delegate resolves on first use instead.
   */
  case class LazyNested(scalaName: String, args: Seq[FieldKind] = Nil) extends FieldKind
  case class Option(inner: FieldKind) extends FieldKind
  case class Collection(element: FieldKind, fqName: String) extends FieldKind
  case class Map2(key: FieldKind, value: FieldKind) extends FieldKind
  case class ArrayOf(element: FieldKind) extends FieldKind
  /**
   * Property with a per-property converter (@JsonAttribute(converter = ...)). The converter
   * must expose JSON_READER/JSON_WRITER members; only reference types are supported —
   * converters on primitives are rejected.
   * `erased`: converter on a type-parameter-typed property — fixed at generation time but
   * serving the erased runtime value of any manifest; `declaredType` carries the
   * Any-substituted form and the write side casts back (the value type is not spellable
   * in emitted source).
   * `defaultValue`: the converter's JSON_DEFAULT (Java's ConverterInfo.defaultValue) as a
   * Scala literal — replaces the type default for missing/coerced/default-written properties.
   */
  case class Custom(converterFqcn: String, declaredType: String, erased: Boolean = false, defaultValue: scala.Option[String] = None, form: String = ConverterForms.Modern, binder: String = "") extends FieldKind
  /**
   * Open fallback: any other concrete type, resolved through the DslJson instance at
   * configure time (mirroring the Java processor — no type enumeration; new types work
   * once a converter is registered). Probe-validated during classification.
   *
   * `existential`: synthesized for `List[_]`/`Map[_, _]`/`Array[_]` elements — Object
   * because the written type is not stable (`List[_]` is not `List[Object]`), so the
   * write side casts. A bounded wildcard surfaces as its bound and stays unsupported.
   */
  case class Delegate(scalaType: String, existential: Boolean = false) extends FieldKind
  /**
   * Bare type parameter of the enclosing generic class — resolved from the lookup's
   * actual type arguments at converter construction (`actualTypes(index)`), widened to
   * `Any` in emitted vars/casts.
   */
  case class TypeParam(index: Int) extends FieldKind
  case class Unsupported(description: String, usageError: Boolean = false) extends FieldKind

  def containsTypeParam(kind: FieldKind): Boolean = kind match {
    case _: FieldKind.TypeParam => true
    case FieldKind.Option(inner) => containsTypeParam(inner)
    case FieldKind.Collection(el, _) => containsTypeParam(el)
    case FieldKind.Map2(k, v) => containsTypeParam(k) || containsTypeParam(v)
    case FieldKind.ArrayOf(el) => containsTypeParam(el)
    case FieldKind.Nested(_, _, args) => args.exists(containsTypeParam)
    case FieldKind.LazyNested(_, args) => args.exists(containsTypeParam)
    case _ => false
  }

  def containsExistential(kind: FieldKind): Boolean = kind match {
    case FieldKind.Delegate(_, true) => true
    case FieldKind.Option(inner) => containsExistential(inner)
    case FieldKind.Collection(el, _) => containsExistential(el)
    case FieldKind.Map2(k, v) => containsExistential(k) || containsExistential(v)
    case FieldKind.ArrayOf(el) => containsExistential(el)
    case FieldKind.Nested(_, _, args) => args.exists(containsExistential)
    case FieldKind.LazyNested(_, args) => args.exists(containsExistential)
    case _ => false
  }

  /**
   * The exact Any-substituted rendering of a kind — cast target for generic construction
   * arguments and the declared type of erased Custom properties.
   */
  def widen(kind: FieldKind): String = kind match {
    case FieldKind.TypeParam(_) => "Any"
    case FieldKind.Inline(s) => s.scalaType
    case n: FieldKind.Nested =>
      if (n.args.isEmpty) n.scalaName
      else s"${n.scalaName}[${n.args.map(widen).mkString(", ")}]"
    case l: FieldKind.LazyNested =>
      if (l.args.isEmpty) l.scalaName
      else s"${l.scalaName}[${l.args.map(widen).mkString(", ")}]"
    case o: FieldKind.Option => s"Option[${widen(o.inner)}]"
    case c: FieldKind.Collection => s"${c.fqName}[${widen(c.element)}]"
    case m: FieldKind.Map2 => s"scala.collection.immutable.Map[${widen(m.key)}, ${widen(m.value)}]"
    case a: FieldKind.ArrayOf => s"Array[${widen(a.element)}]"
    case d: FieldKind.Delegate => d.scalaType
    case cu: FieldKind.Custom => cu.declaredType
    case _ => sys.error(s"no Any-widened type name for $kind")
  }
}

/** One inline performance-table entry. `write` uses %s for the value expression. */
case class InlineSpec(
  scalaType: String,
  init: String,
  read: String,
  write: String,
  /** true: omitDefaults condition on `init`; false: null condition */
  primitive: Boolean,
  /** nullable = false coercion value (read side and var initialization) */
  nullDefault: Option[String] = None,
  /** expression writing the coercion default (write side) */
  defaultWrite: Option[String] = None,
  /** read wraps in `if (reader.wasNull()) <nullDefault|null> else …` */
  nullCoalesce: Boolean = false,
  /** write wraps in `if (v == null) writer.writeNull() else …` when not coercing */
  writeGuard: Boolean = false
)

/**
 * The inline performance table — the only place codegen pairs a type with the converter that
 * handles it; mirrors the Java processor's InlinedConverters (a performance shortcut, not a
 * support list — unlisted types fall through to Delegate and resolve through the DslJson
 * instance).
 */
private[codegen] object InlineTable {
  private val byName: Map[String, InlineSpec] = Map(
    "scala.Int" -> InlineSpec("Int", "0", "com.dslplatform.json.NumberConverter.deserializeInt(reader)", "com.dslplatform.json.NumberConverter.serialize(%s, writer)", primitive = true),
    "scala.Long" -> InlineSpec("Long", "0L", "com.dslplatform.json.NumberConverter.deserializeLong(reader)", "com.dslplatform.json.NumberConverter.serialize(%s, writer)", primitive = true),
    "scala.Double" -> InlineSpec("Double", "0.0", "com.dslplatform.json.NumberConverter.deserializeDouble(reader)", "com.dslplatform.json.NumberConverter.serialize(%s, writer)", primitive = true),
    "scala.Float" -> InlineSpec("Float", "0.0f", "com.dslplatform.json.NumberConverter.deserializeFloat(reader)", "com.dslplatform.json.NumberConverter.serialize(%s, writer)", primitive = true),
    "scala.Short" -> InlineSpec("Short", "0", "com.dslplatform.json.NumberConverter.deserializeShort(reader)", "com.dslplatform.json.NumberConverter.SHORT_WRITER.write(writer, %s)", primitive = true),
    "scala.Byte" -> InlineSpec("Byte", "0", "com.dslplatform.json.NumberConverter.deserializeInt(reader).toByte", "com.dslplatform.json.NumberConverter.serialize(%s.toLong, writer)", primitive = true),
    "scala.Boolean" -> InlineSpec("Boolean", "false", "com.dslplatform.json.BoolConverter.deserialize(reader)", "com.dslplatform.json.BoolConverter.serialize(%s, writer)", primitive = true),
    "java.lang.String" -> InlineSpec("String", "null", "com.dslplatform.json.StringConverter.deserializeNullable(reader)", "com.dslplatform.json.StringConverter.serializeNullable(%s, writer)", primitive = false, nullDefault = Some("\"\""), defaultWrite = Some("com.dslplatform.json.StringConverter.serialize(\"\", writer)")),
    "scala.math.BigDecimal" -> InlineSpec("scala.BigDecimal", "null", "scala.BigDecimal(com.dslplatform.json.NumberConverter.deserializeDecimal(reader))", "com.dslplatform.json.NumberConverter.serializeNullable(%s.bigDecimal, writer)", primitive = false, nullDefault = Some("com.dslplatform.json.BigDecimalZero"), defaultWrite = Some("com.dslplatform.json.NumberConverter.serialize(java.math.BigDecimal.ZERO, writer)"), nullCoalesce = true, writeGuard = true),
    "scala.math.BigInt" -> InlineSpec("scala.BigInt", "null", "scala.BigInt(com.dslplatform.json.NumberConverter.deserializeBigInteger(reader))", "com.dslplatform.json.NumberConverter.serialize(%s.bigInteger, writer)", primitive = false, nullDefault = Some("com.dslplatform.json.BigIntZero"), defaultWrite = Some("com.dslplatform.json.NumberConverter.serialize(java.math.BigInteger.ZERO, writer)"), nullCoalesce = true, writeGuard = true),
    "java.util.UUID" -> InlineSpec("java.util.UUID", "null", "com.dslplatform.json.UUIDConverter.deserialize(reader)", "com.dslplatform.json.UUIDConverter.WRITER.write(writer, %s)", primitive = false, nullDefault = Some("com.dslplatform.json.UUIDConverter.MIN_UUID"), defaultWrite = Some("com.dslplatform.json.UUIDConverter.WRITER.write(writer, com.dslplatform.json.UUIDConverter.MIN_UUID)"), nullCoalesce = true)
  )

  def find(fullName: String): Option[InlineSpec] = byName.get(fullName)
}

case class FieldShape(
  name: String,
  jsonName: String,
  altNames: Seq[String],
  kind: FieldKind,
  /** Must exist on read (missing → error); explicit, or inferred from a missing ctor default. Read-only — never forces a write. */
  mandatory: Boolean = false,
  /** Write-side: explicit `mandatory = true` forces always-emit past any omit policy; inferred mandatory is read-only. */
  explicitMandatory: Boolean = false,
  index: Int = -1,
  alwaysWrite: Boolean = false,
  /** Companion `apply$default$N` reference when the ctor parameter has a default; the reader seeds the var with it, so a missing property deserializes to that default. */
  defaultGetter: Option[String] = None,
  /**
   * Explicit @JsonAttribute(nullable): Some(true) passes null through; Some(false)
   * coerces to the type default (types with one only); None is strict — JSON null is a
   * parse error and a null value fails serialization.
   */
  nullable: Option[Boolean] = None,
  /** True when the JSON name came from an explicit @JsonAttribute(name = ...). */
  explicitName: Boolean = false,
  /** Rendered declared Scala type (used for converter properties and naming strategies). */
  declaredType: String = "",
  /**
   * Java's AttributeInfo.fullMatch (`@JsonAttribute(hashMatch = false)`): verify the wire name
   * after the hash, so a name that merely collides is unknown rather than bound here.
   */
  fullMatch: Boolean = false
)

/**
 * Hard failure for @CompiledJson classes whose required members are unreachable —
 * generation aborts (Java ERROR parity); unsupported shapes keep warn-and-skip.
 */
class CodegenErrorException(message: String) extends RuntimeException(message)

/**
 * Which external annotation families the generator reads — the Java processor's
 * `dsljson.jackson`/`dsljson.jsonb`, plus gson, which Java has no option for. A family off is
 * invisible: no wire names, ignores or creators, and a class annotated only with its creator is
 * not discovered.
 *
 * All default OFF to match the runtime, which reads no external annotations at all (its creator
 * discovery needs a `Settings.creatorMarker`). The Java processor is more permissive here.
 */
case class ScanOptions(jackson: Boolean = false, jsonb: Boolean = false, gson: Boolean = false)

object ScanOptions {
  /** Nothing scanned — the default, matching the runtime. */
  val None = ScanOptions()
  /** Every family scanned. */
  val All = ScanOptions(jackson = true, jsonb = true, gson = true)
}

/**
 * How types referenced by an annotated model are handled — Java's `dsljson.annotation`. A
 * referenced type with no annotation of its own is a converter candidate under IMPLICIT (Java's
 * default); the strict modes fail generation instead of covering it silently.
 */
sealed trait AnnotationUsage { def flag: String }

object AnnotationUsage {
  /** Generate converters for referenced, unannotated types — Java's default. */
  case object Implicit extends AnnotationUsage { val flag = "IMPLICIT" }
  /** Fail generation when a referenced type carries no annotation of its own. */
  case object Explicit extends AnnotationUsage { val flag = "EXPLICIT" }
  /**
   * Implicit, except a `java.*`/`scala.*` type the generator cannot serve fails instead of
   * warning — JDK and Scala-library types must bring their own converter.
   */
  case object NonJavaOrScala extends AnnotationUsage { val flag = "NON_JAVA_OR_SCALA" }
}

/**
 * A parameter of an @JsonCreator/@JsonbCreator companion factory method.
 * `hasDefault`: Scala synthesizes `<method>$default$<n>` getters on the companion for
 * defaulted parameters — the emitted call supplies named arguments for matched fields only,
 * so an unmatched parameter is only suppliable when it has a default.
 */
case class FactoryParam(name: String, wireName: Option[String], hasDefault: Boolean = false)

/**
 * A @JsonCreator/@JsonbCreator companion method (Java's annotatedFactory parity) —
 * construction goes through it; parameters match properties by name or wire name.
 * `methodSym`: the companion method symbol — the attach site probe-verifies it is
 * callable from generated code before wiring the factory.
 */
case class FactoryCreator(methodName: String, params: Seq[FactoryParam], methodSym: ru.Symbol)

/**
 * Builder construction (Java's BuilderInfo parity): the companion factory method
 * (Case B) or None for Case A (annotated build method — emitted as `new builderFq()`,
 * which requires a no-arg builder constructor).
 */
case class BuilderCreator(factory: Option[String], build: String, builderFq: String)

/**
 * A discovered @JsonConverter class — the type-level association registry value:
 * FQCN, its JSON_DEFAULT and its member form (ConverterForms).
 */
case class ConverterRecord(fqcn: String, defaultValue: Option[String], form: String = ConverterForms.Modern, binder: String = "")

/**
 * Converter member forms (Java's Analysis declaration styles): Modern JSON_READER/
 * JSON_WRITER members, Getter accessors, or legacy read/write methods. The form decides
 * the emitted references; Unknown = no valid pair (validation rejects).
 */
object ConverterForms {
  val Modern = "modern"
  val Getter = "getter"
  val Legacy = "legacy"
  val Unknown = ""
  /** A binder member is declared but none is well-formed — validation rejects the converter. */
  val Invalid = "invalid"
}

case class CaseClassShape(
  binaryName: String,
  scalaName: String,
  packageName: String,
  fields: Seq[FieldShape],
  isCase: Boolean,
  ctorArgs: Seq[String] = Nil,
  formats: Seq[String] = Nil,
  objectFormatPolicy: String = "DEFAULT",
  onUnknown: String = "DEFAULT",
  namingStrategy: Option[String] = None,
  deserializeName: Option[String] = None,
  discriminator: Option[String] = None,
  /**
   * Generic type parameter names in declaration order — drives the ConverterFactory
   * emission: TypeParam-touched fields resolve from the lookup's actual arguments.
   */
  typeParameters: Seq[String] = Nil,
  /**
   * Case object (module class): the binary name ends with '$', the wire form is `{}`
   * (plus discriminator hint), construction uses the object reference (MODULE$ identity),
   * never `new`. Type positions use the singleton type (`models.TCents.type`), whose
   * runtime class is the module class the converter registers under.
   */
  isModule: Boolean = false,
  factory: Option[FactoryCreator] = None,
  creatorArgs: Seq[String] = Nil,
  builder: Option[BuilderCreator] = None
)

/**
 * An annotated abstract type wired through a generated MixinDescription (`$type` dispatch,
 * Java runtime classes reused unchanged). `deserializeAs` / `typeSignature = EXCLUDE`
 * switch it to write-only (MixinWriter); `discriminator` renames `$type`; `nameAliases`
 * toggles per-implementation aliases (off on duplicates).
 */
case class MixinShape(
  binaryName: String,
  implementations: Seq[CaseClassShape],
  deserializeAs: Option[String] = None,
  discriminator: Option[String] = None,
  typeSignature: Option[String] = None,
  nameAliases: Boolean = true)

case class MixinOptions(deserializeAs: Option[String], discriminator: Option[String], typeSignature: Option[String])

object ModelShape {

  /** scala.TupleN — positional (array-format) values, served by the runtime's ScalaTupleAnalyzer */
  private val TupleNamePrefix = "scala.Tuple"

  private val CollectionNames = Set(
    "scala.collection.immutable.List",
    "scala.collection.immutable.Vector",
    "scala.collection.immutable.Set",
    "scala.collection.Seq",
    "scala.collection.mutable.ArrayBuffer",
    "scala.collection.Iterator")

  private val PrimitiveNames = Set(
    "scala.Int", "scala.Long", "scala.Double", "scala.Float", "scala.Short",
    "scala.Byte", "scala.Boolean", "scala.Char", "scala.Unit")

  /**
   * Mixin candidates: annotated abstract types — no converter is emitted, implementations
   * are wired instead. Case classes, including value classes (which report isAbstract),
   * are excluded — they get normal converters.
   */
  def isMixin(mirror: ru.Mirror, cls: Class[_]): Boolean = {
    val sym = try mirror.classSymbol(cls).asClass catch { case _: Throwable => return false }
    val annotated = sym.annotations.exists(_.toString.startsWith("com.dslplatform.json.CompiledJson"))
    annotated && (cls.isInterface || java.lang.reflect.Modifier.isAbstract(cls.getModifiers))
  }

  /**
   * Raw mixin-level @CompiledJson values (deserializeAs / discriminator / typeSignature);
   * unknown signatures drop with a warning. Callers resolve deserializeAs against the classes.
   */
  def mixinOptions(mirror: ru.Mirror, cls: Class[_]): MixinOptions = {
    val empty = MixinOptions(None, None, None)
    try {
      val sym = mirror.classSymbol(cls).asClass
      sym.annotations.find(_.toString.startsWith("com.dslplatform.json.CompiledJson")) match {
        case Some(a) =>
          val info = a.asInstanceOf[scala.reflect.internal.AnnotationInfos#AnnotationInfo]
          var opts = empty
          info.assocs.foreach { case (n, arg) =>
            n.toString match {
              case "deserializeAs" => opts = opts.copy(deserializeAs = constClassOf(arg).filter(_.nonEmpty))
              case "discriminator" => opts = opts.copy(discriminator = constOf(arg).filter(_.nonEmpty))
              case "typeSignature" =>
                constEnumName(arg).foreach { ts =>
                  if (!KnownSignatures.contains(ts)) warn(s"unknown typeSignature '$ts' on ${cls.getName}; using the default")
                  else opts = opts.copy(typeSignature = Some(ts))
                }
              case _ =>
            }
          }
          opts
        case None => empty
      }
    } catch { case _: Throwable => empty }
  }

  /**
   * Enum-pattern trait: sealed with module-only direct subclasses. The runtime
   * ScalaEnumAsTraitAnalyzer serves these with a plain "Name" wire — incompatible with
   * `$type` wiring, so they are excluded from mixins.
   */
  def isSealedTraitEnum(mirror: ru.Mirror, cls: Class[_]): Boolean = {
    try {
      val sym = mirror.classSymbol(cls).asClass
      if (!sym.isTrait || !sym.isSealed) return false
      val subs = sym.knownDirectSubclasses
      subs.nonEmpty && subs.forall(s => s.isStatic && s.isModuleClass && s.isPublic)
    } catch { case _: Throwable => false }
  }

  /** True when cls transitively extends/implements the mixin; classes are loaded uninitialized. */
  def implements(mixin: Class[_], cls: Class[_]): Boolean = {
    val seen = scala.collection.mutable.Set.empty[Class[_]]
    def walk(c: Class[_]): Boolean = {
      if (c == null || !seen.add(c)) false
      else c == mixin || c.getInterfaces.exists(walk) || walk(c.getSuperclass)
    }
    walk(cls)
  }

  private case class AttrOptions(
    name: Option[String],
    altNames: Seq[String],
    ignore: Boolean,
    mandatory: Boolean,
    nullable: Option[Boolean],
    index: Int,
    alwaysWrite: Boolean,
    converter: Option[String],
    fullMatch: Boolean = false)

  private val DefaultAttrOptions = AttrOptions(None, Nil, ignore = false, mandatory = false, nullable = None, index = -1, alwaysWrite = false, None)

  private case class ClassOptions(
    formats: Seq[String],
    objectFormatPolicy: String,
    onUnknown: String,
    namingStrategy: Option[String],
    deserializeAs: Option[String],
    typeSignature: Option[String],
    discriminator: Option[String],
    deserializeName: Option[String])

  private val DefaultClassOptions =
    ClassOptions(Nil, "DEFAULT", "DEFAULT", None, None, None, None, None)

  private val KnownFormats = Set("OBJECT", "ARRAY")
  private val KnownPolicies = Set("DEFAULT", "MINIMAL", "FULL", "NON_NULL", "EXPLICIT")
  private val KnownBehaviors = Set("DEFAULT", "FAIL", "IGNORE")
  private val KnownSignatures = Set("DEFAULT", "EXCLUDE")

  /**
   * Extracts a class shape. `probe` plays the Java processor's TypeSupport role: delegate
   * types are checked against a live DslJson. `mixins` = discovered annotated abstract
   * types (fields typed as one classify as delegates).
   *
   * `unknownMode` mirrors Java's UnknownTypes: WARNING (default; skip the class — runtime
   * reflection takes over), ALLOW (generate without the unknown fields) or ERROR (fail).
   * Java's WARNING generates a partial converter; the port keeps the runtime fallback.
   */
  def extract(mirror: ru.Mirror, cls: Class[_], probe: Option[DslJson[_]] = None, mixins: Set[Class[_]] = Set.empty, unknownMode: String = "WARNING", loader: ClassLoader = null, converterRegistry: Map[String, ConverterRecord] = Map.empty, scan: ScanOptions = ScanOptions.None, usage: AnnotationUsage = AnnotationUsage.Implicit): Option[CaseClassShape] = {
    val sym = try mirror.classSymbol(cls).asClass
    catch {
      case t: Throwable =>
        warn(s"converter for ${cls.getName} skipped: the class could not be reflected (${t}); runtime reflection will handle this class")
        return None
    }
    // an invalid @CompiledJson (unknown enum value) means the class is skipped with a warning
    val classOptions = sym.annotations.find(_.toString.startsWith("com.dslplatform.json.CompiledJson")) match {
      case Some(a) => readCompiledJson(a, cls.getName)
      case None => Some(DefaultClassOptions)
    }
    classOptions match {
      case Some(opts) =>
        if (opts.deserializeAs.isDefined)
          warn(s"deserializeAs on ${cls.getName} is ignored: only annotated abstract types (mixins) support it")
        if (opts.typeSignature.contains("EXCLUDE"))
          warn(s"typeSignature = EXCLUDE on ${cls.getName} has no effect: it only applies to mixins (interfaces and abstract classes)")
        if (isInnerClass(sym)) {
          warn(s"converter for ${cls.getName} skipped: nested inside a class or trait (an inner class) — generated code cannot reference inner classes by their dotted names; runtime reflection will handle this class")
          return None
        }
        // the class seeds the nested-extraction cycle guard — a self-referencing shape
        // skips with the usual warning instead of looping
        val base =
          if (isModuleClass(cls)) extractModule(cls.getName, opts)
          else if (sym.isCaseClass) extractCase(mirror, sym, cls.getName, opts, probe, mixins, unknownMode, loader, converterRegistry, Set(sym.fullName), scan, usage)
          else extractPlain(mirror, sym, cls, cls.getName, opts, probe, mixins, unknownMode, loader, converterRegistry, Set(sym.fullName), scan, usage)
        base.flatMap { s =>
          findFactory(mirror, cls, scan) match {
            case None => Some(s)
            case Some(fc) =>
              val modelPackage = if (cls.getName.contains('.')) cls.getName.substring(0, cls.getName.lastIndexOf('.')) else ""
              if (!isCallableFrom(fc.methodSym, modelPackage)) {
                // Java parity (Analysis: "Factory method ... is annotated with @JsonCreator,
                // but it's not accessible.") — same severity split as the creator ctor:
                // hard error for @CompiledJson classes, warn-and-skip otherwise. Emitting
                // the call regardless would not compile; ignoring the factory silently
                // would change the construction contract
                val msg = s"the @JsonCreator factory method '${fc.methodName}' is not accessible from generated code"
                if (sym.annotations.exists(_.toString.startsWith("com.dslplatform.json.CompiledJson")))
                  throw new CodegenErrorException(s"converter for ${cls.getName}: $msg")
                warn(s"converter for ${cls.getName} skipped: $msg; runtime reflection will handle this class")
                None
              } else {
                // the emitted call supplies one named argument per matched field — a factory
                // parameter with no matching property can only compile when it has a default;
                // without one the call would not typecheck, so the class falls back to the
                // runtime analyzer instead of emitting broken code
                val unsupplied = fc.params.filterNot { p =>
                  s.fields.exists(f => f.name == p.name || p.wireName.contains(f.jsonName)) || p.hasDefault
                }
                if (unsupplied.nonEmpty) {
                  warn(s"converter for ${cls.getName} skipped: factory parameter(s) ${unsupplied.map(_.name).mkString(", ")} have no matching property and no default; runtime reflection will handle this class")
                  None
                } else Some(s.copy(factory = Some(fc)))
              }
          }
        }
      case None => None
    }
  }

  private def readCompiledJson(a: Any, binaryName: String): Option[ClassOptions] = {
    try {
      val info = a.asInstanceOf[scala.reflect.internal.AnnotationInfos#AnnotationInfo]
      var formats: Seq[String] = Nil
      var policy: Option[String] = None
      var onUnknown: Option[String] = None
      var strategy: Option[String] = None
      var minified: Option[Boolean] = None
      var deserializeAs: Option[String] = None
      var typeSignature: Option[String] = None
      var discriminator: Option[String] = None
      var deserializeName: Option[String] = None
      info.assocs.foreach { case (n, arg) =>
        n.toString match {
          case "formats" => formats = argsOf(arg).flatMap(constEnumName)
          case "objectFormatPolicy" => policy = constEnumName(arg)
          case "onUnknown" => onUnknown = constEnumName(arg)
          case "namingStrategy" => strategy = constClassOf(arg)
          case "minified" => minified = constBool(arg)
          case "deserializeAs" => deserializeAs = constClassOf(arg).filter(_.nonEmpty)
          case "typeSignature" => typeSignature = constEnumName(arg)
          case "discriminator" => discriminator = constOf(arg).filter(_.nonEmpty)
          case "name" => deserializeName = constOf(arg).filter(_.nonEmpty)
          case _ =>
        }
      }
      val fmts = formats.distinct
      if (!fmts.forall(KnownFormats.contains)) {
        warn(s"converter for $binaryName skipped: unknown format in @CompiledJson(formats = ${formats.mkString(", ")})")
        return None
      }
      if (formats.length != fmts.length) {
        warn(s"converter for $binaryName skipped: duplicate format in @CompiledJson(formats = ${formats.mkString(", ")})")
        return None
      }
      val pol = policy.getOrElse("DEFAULT")
      if (!KnownPolicies.contains(pol)) {
        warn(s"converter for $binaryName skipped: unknown objectFormatPolicy '$pol'")
        return None
      }
      val unk = onUnknown.getOrElse("DEFAULT")
      if (!KnownBehaviors.contains(unk)) {
        warn(s"converter for $binaryName skipped: unknown onUnknown behavior '$unk'")
        return None
      }
      if (!typeSignature.forall(KnownSignatures.contains)) {
        warn(s"converter for $binaryName skipped: unknown typeSignature '${typeSignature.getOrElse("?")}'")
        return None
      }
      // the deprecated minified flag is shorthand for MinifiedNaming; an explicit strategy wins (Java parity)
      val effectiveStrategy = strategy.orElse(if (minified.getOrElse(false)) Some(classOf[MinifiedNaming].getName) else None)
      Some(ClassOptions(fmts, pol, unk, effectiveStrategy, deserializeAs, typeSignature, discriminator, deserializeName))
    } catch {
      case _: Throwable =>
        warn("@CompiledJson values could not be read (unexpected scala-reflect internals); using defaults")
        Some(DefaultClassOptions)
    }
  }

  /**
   * A module class: the binary name ends with '$' and the JVM class carries a static
   * MODULE$ field. Inner-class '$' names never end with '$', so this cannot misfire.
   */
  /**
   * Inner class: generated code cannot reference it by dotted name (`classOf[pkg.Outer.Inner]`
   * needs a projection and an outer instance); nesting inside an object is stable and
   * supported. Java-owned nested classes are skipped conservatively.
   */
  private def isInnerClass(sym: ru.Symbol): Boolean = {
    var owner = sym.owner
    var result = false
    while (!result && owner != null && owner != ru.NoSymbol && !owner.isPackageClass) {
      // a module's class symbol reports isModuleClass (module-ness lives on the term symbol); anything else that is a class makes the path unstable
      if (owner.isModuleClass) owner = owner.owner
      else result = owner.isClass
    }
    result
  }

  private def isModuleClass(cls: Class[_]): Boolean =
    cls.getName.endsWith("$") &&
      (try { cls.getField("MODULE$") != null } catch { case _: Throwable => false })

  /**
   * Case objects: `{}` wire form (plus discriminator hint), MODULE$ identity construction.
   * ARRAY is rejected — positional encoding of a singleton is meaningless; sealed-trait
   * enums belong to the runtime ScalaEnumAsTraitAnalyzer.
   */
  private def extractModule(binaryName: String, classOpts: ClassOptions): Option[CaseClassShape] = {
    if (classOpts.formats.contains("ARRAY")) {
      warn(s"converter for $binaryName skipped: case objects support the OBJECT format only (@CompiledJson formats includes ARRAY); runtime reflection will handle this class")
      return None
    }
    if (!validateClassOptions(binaryName, classOpts, Nil, isCase = true)) return None
    Some(shape(binaryName, Nil, isCase = true, ctorArgs = Nil, classOpts = classOpts, typeParameters = Nil, isModule = true))
  }

  private def extractCase(mirror: ru.Mirror, sym: ru.ClassSymbol, binaryName: String, classOpts: ClassOptions, probe: Option[DslJson[_]], mixins: Set[Class[_]], unknownMode: String, loader: ClassLoader, converterRegistry: Map[String, ConverterRecord], visiting: Set[String], scan: ScanOptions, usage: AnnotationUsage): Option[CaseClassShape] = {
    // nested-class references classify here too — an inner class must not become a shape
    if (isInnerClass(sym)) {
      warn(s"converter for $binaryName skipped: nested inside a class or trait (an inner class) — generated code cannot reference inner classes by their dotted names; runtime reflection will handle this class")
      return None
    }
    val params = try sym.primaryConstructor.asMethod.paramLists.headOption.getOrElse(Nil)
    catch {
      // a synthetic holder (e.g. a case object's forwarder class) has no reflectable signature — say so instead of skipping silently
      case t: Throwable =>
        warn(s"converter for $binaryName skipped: the primary constructor could not be reflected (${t}); runtime reflection will handle this class")
        return None
    }

    // type parameters of the extracted class — referring field types classify as TypeParam,
    // resolved from the lookup's actual arguments at construction
    val typeParamNames = try sym.typeParams.map(_.name.decodedName.toString).toList
    catch { case _: Throwable => Nil }
    val typeParamIndex = typeParamNames.zipWithIndex.toMap

    val modelPackage = if (binaryName.contains('.')) binaryName.substring(0, binaryName.lastIndexOf('.')) else ""
    // a ctor parameter's accessor decides writer-side access: `private val` parameters have
    // class-private accessors the emitted code cannot read back
    def accessorCallable(p: ru.Symbol): Boolean = {
      val accessor = sym.info.member(ru.TermName(p.name.decodedName.toString))
      accessor == ru.NoSymbol || accessor.isPublic || accessor.isProtected || isCallableFrom(accessor, modelPackage)
    }

    // `apply$default$N` getters, keyed by param symbol so lookups are by identity, not position.
    val defaultGetters: Map[ru.Symbol, Option[String]] =
      try {
        val comp = sym.companion
        if (comp == ru.NoSymbol) params.map(_ -> None).toMap
        else params.zipWithIndex.map { case (p, i) =>
          // Concatenated: 2.13 rejects interpolating a literal '$' in a nested position.
          val n = "apply$default$" + (i + 1)
          val msym = comp.typeSignature.member(ru.TermName(n))
          p -> (if (msym != ru.NoSymbol) Some(binaryName.replace('$', '.') + "." + n) else None)
        }.toMap
      } catch { case _: Throwable => params.map(_ -> None).toMap }

    val seen = scala.collection.mutable.LinkedHashSet[String]()
    val fields = scala.collection.mutable.ArrayBuffer.empty[FieldShape]
    val ctorArgs = scala.collection.mutable.ArrayBuffer.empty[String]
    var ignored = 0
    var failed = false
    params.foreach { p =>
      val name = p.name.decodedName.toString
      val annotated = p.annotations.exists(_.toString.startsWith("com.dslplatform.json.JsonAttribute"))
      val opts = propertyOptions(p.annotations, scan)
      if (scan.jackson && p.annotations.exists(_.toString.startsWith("com.fasterxml.jackson.annotation.JacksonInject"))) {
        warn(s"converter for $binaryName skipped: constructor parameter '$name' is @JacksonInject-injected — the converter cannot supply it; runtime reflection will handle this class")
        failed = true
      } else if (!accessorCallable(p)) {
        // Java's parity for non-accessible fields: warn and leave them out of the wire
        // contract — the ctor arg still needs a value, so the reader passes the default
        warn(s"converter for $binaryName: constructor parameter '$name' has a non-accessible accessor — the property is ignored in the generated converter")
        ignored += 1
        ctorArgs += ctorDefault(p.typeSignature)
      } else if (opts.ignore) {
        ignored += 1
        ctorArgs += ctorDefault(p.typeSignature)
      } else {
        if (classOpts.objectFormatPolicy == "EXPLICIT" && !annotated) {
          warn(s"converter for $binaryName skipped: constructor parameter '$name' has no @JsonAttribute but the EXPLICIT object format policy only includes annotated properties; runtime reflection will handle this class")
          failed = true
        }
        val jsonName = opts.name.getOrElse(name)
        if (!seen.add(jsonName)) {
          warn(s"converter for $binaryName skipped: duplicate JSON property name '$jsonName'")
          failed = true
        }
        val baseKind = classifyScala(mirror, p.typeSignature, name, probe, mixins, typeParamIndex, sym, converterRegistry, visiting, scan, usage, unknownMode)
        val kind = opts.converter match {
          case Some(fqcn) =>
            if (FieldKind.containsTypeParam(baseKind)) {
              // runtime-value semantics: the converter serves the erased value of any
              // manifest — declaredType widens to the Any-substituted form, the write side casts back
              FieldKind.Custom(fqcn, FieldKind.widen(baseKind), erased = true, form = converterForm(fqcn, loader), binder = converterBinderForm(fqcn, loader))
            } else classifyCustom(p.typeSignature, fqcn, loader)
          case None => baseKind
        }
        kind match {
          case u: FieldKind.Unsupported if u.usageError =>
            // invalid explicit usage — omitting an explicitly annotated field would silently
            // drop it, so WARNING keeps the class on the runtime-reflection fallback
            if (unknownMode == "ERROR")
              throw new CodegenErrorException(s"converter for $binaryName: field '$name: ${u.description}' is not supported by the converter generator (unknown-types=ERROR)")
            else if (unknownMode == "ALLOW") {
              ignored += 1
              ctorArgs += ctorDefault(p.typeSignature)
            } else {
              warn(s"converter for $binaryName skipped: field '$name: ${u.description}' is not supported by the converter generator; runtime reflection will handle this class")
              failed = true
            }
          case u: FieldKind.Unsupported =>
            if (unknownMode == "ERROR")
              throw new CodegenErrorException(s"converter for $binaryName: field '$name: ${u.description}' is not supported by the converter generator (unknown-types=ERROR)")
            else {
              // Java generates under WARNING/ALLOW; this field shape cannot be rendered as a
              // delegate, so it is omitted and the ctor arg gets its default — the class
              // itself still converts
              if (unknownMode == "WARNING")
                warn(s"converter for $binaryName: field '$name: ${u.description}' is not supported by the converter generator — the field is omitted from the generated converter")
              ignored += 1
              ctorArgs += ctorDefault(p.typeSignature)
            }
          case ok =>
            fields += FieldShape(
              name = name,
              jsonName = jsonName,
              altNames = opts.altNames,
              kind = ok,
              // A missing ctor default makes the property mandatory on read (parity with runtime).
              mandatory = opts.mandatory || defaultGetters.get(p).flatten.isEmpty,
              explicitMandatory = opts.mandatory,
              index = opts.index,
              alwaysWrite = opts.alwaysWrite,
              nullable = resolveNullable(opts.nullable, ok),
              defaultGetter = defaultGetters.get(p).flatten,
              explicitName = opts.name.isDefined,
              declaredType = renderType(p.typeSignature),
              fullMatch = opts.fullMatch)
            ctorArgs += name
        }
      }
    }
    if (failed || fields.length != params.length - ignored) return None
    if (!validateClassOptions(binaryName, classOpts, fields.toList, isCase = true)) return None
    Some(shape(binaryName, fields.toList, isCase = true, ctorArgs = ctorArgs.toList, classOpts = classOpts, typeParameters = typeParamNames))
  }

  /**
   * Plain (non-case) classes: public no-arg construction and complete getter/setter pairs
   * (mirroring what the runtime ScalaClassAnalyzer accepts); anything unsupported falls the
   * whole class back to runtime. Generic plain classes follow the case-class path.
   */
  private def extractPlain(mirror: ru.Mirror, sym: ru.ClassSymbol, cls: Class[_], binaryName: String, classOpts: ClassOptions, probe: Option[DslJson[_]], mixins: Set[Class[_]], unknownMode: String, loader: ClassLoader, converterRegistry: Map[String, ConverterRecord], visiting: Set[String], scan: ScanOptions, usage: AnnotationUsage): Option[CaseClassShape] = {
    // same type-parameter capture as the case-class path
    val typeParamNames = try sym.typeParams.map(_.name.decodedName.toString).toList
    catch { case _: Throwable => Nil }
    val typeParamIndex = typeParamNames.zipWithIndex.toMap
    val ctorMethod = try sym.primaryConstructor.asMethod
    catch {
      case t: Throwable =>
        warn(s"converter for $binaryName skipped: the primary constructor could not be reflected (${t}); runtime reflection will handle this class")
        return None
    }
    // selectedConstructor parity: an @JsonCreator/@JsonbCreator constructor is the
    // construction path (parameters match properties BY NAME — wire names don't affect
    // matching). Computed before builder detection: Java's usesBuilder() consults it.
    val creatorMethod = try {
      sym.info.member(ru.termNames.CONSTRUCTOR).alternatives.map(_.asMethod).find { m =>
        m != ctorMethod && m.annotations.exists { a =>
          val s = a.toString
          (scan.jackson && s.startsWith("com.fasterxml.jackson.annotation.JsonCreator")) ||
            (scan.jsonb && s.startsWith("javax.json.bind.annotation.JsonbCreator"))
        }
      }
    } catch { case _: Throwable => None }
    val factoryCreator = findFactory(mirror, cls, scan)
    // Builder pattern (Java's BuilderInfo parity) — but Java's usesBuilder() rule: the
    // builder is used ONLY when no creator exists; an incidental builder() companion
    // method (revenj aggregates) must not hijack a class whose @JsonCreator is the real
    // JSON contract. In builder mode the ctor accessibility/bare-param/injected checks
    // below don't apply.
    val builderInfo =
      if (creatorMethod.isDefined || factoryCreator.isDefined) None
      else detectBuilder(sym, typeParamNames, scan)
    val withBuilder = builderInfo.isDefined
    // construction goes through the creator (or the builder) — the primary-ctor rules below don't apply
    val primaryCtorRelevant = !withBuilder && creatorMethod.isEmpty && factoryCreator.isEmpty
    val ctorParamSyms = ctorMethod.paramLists.flatten
    val ctorParamNames = ctorParamSyms.map(_.name.decodedName.toString)
    // generated code lives in the model's package: a member is callable when public, or
    // when its qualified-private qualifier is an ancestor package (private[pkg] —
    // probe-verified). @CompiledJson classes turn unreachable required members into hard
    // errors (Java ERROR parity); creator-discovered classes keep warn-and-skip.
    val modelPackage = if (binaryName.contains('.')) binaryName.substring(0, binaryName.lastIndexOf('.')) else ""
    val annotated = sym.annotations.exists(_.toString.startsWith("com.dslplatform.json.CompiledJson"))
    def accessible(d: ru.Symbol): Boolean = isCallableFrom(d, modelPackage)
    def reject(msg: String): Unit = {
      if (annotated) throw new CodegenErrorException(s"converter for $binaryName: $msg")
      warn(s"converter for $binaryName skipped: $msg; runtime reflection will handle this class")
    }
    if (primaryCtorRelevant && !accessible(ctorMethod)) {
      reject("the primary constructor is not accessible from generated code")
      return None
    }
    // the creator ctor is what generated code calls — a bare private one cannot be
    // referenced from emitted code (reflective construction is not implemented yet);
    // same severity split as other unreachable members: hard error for @CompiledJson
    // classes (Java's "Constructor ... is annotated with @JsonCreator, but it's not
    // accessible."), warn-and-skip otherwise
    if (creatorMethod.exists(cm => !accessible(cm))) {
      reject("the @JsonCreator constructor is not accessible from generated code")
      return None
    }
    // generic plain classes are factory-based with an Any-instantiated construction path —
    // ctor args do not fit that flow, they stay rejected
    if (ctorParamNames.nonEmpty && typeParamNames.nonEmpty) {
      warn(s"converter for $binaryName skipped: generic plain class with constructor parameters is not supported by the converter generator; runtime reflection will handle this class")
      return None
    }
    val objectMethods = Set("getClass", "hashCode", "toString", "equals", "notify", "notifyAll", "wait", "clone", "finalize", "<init>", "asInstanceOf", "isInstanceOf")
    val objectSym = try mirror.classSymbol(classOf[Object]) catch { case _: Throwable => null }
    def usable(d: ru.Symbol): Boolean =
      d.isMethod && accessible(d) && !d.isSynthetic &&
        !objectMethods.contains(d.name.decodedName.toString) &&
        (objectSym == null || d.owner != objectSym)
    // the members merge scrambles declaration order — own decls first (source order drives
    // array positions and write order, like Java's LinkedHashMap), then inherited
    val members = try {
      val all = sym.info.members.toList
      val own = sym.info.decls.toSet
      sym.info.decls.toList ++ all.filterNot(own.contains)
    } catch {
      case t: Throwable =>
        warn(s"converter for $binaryName skipped: the class members could not be reflected (${t}); runtime reflection will handle this class")
        return None
    }
    val methods = members.filter(usable).map(_.asMethod)
    // dedupe by name keeping first occurrence — Map.values from groupBy has no defined order
    val getters = {
      val seen = scala.collection.mutable.LinkedHashSet[String]()
      methods.filter(_.paramLists.flatten.isEmpty)
        .filter(m => seen.add(m.name.decodedName.toString)).toList
    }
    // ignore-annotated getters are not JSON properties — filtered before the structural
    // checks (pairing, builder completeness) can reject on them; the annotations live on
    // trait members (revenj internals). Ctor-parameter annotations are not consulted here:
    // an ignored val param still needs its ctor argument.
    val jsonGetters = getters.filterNot(g => propertyOptions(g.annotations, scan).ignore)
    // val/var ctor parameters are ctor-bound properties (getter, no setter — the value
    // arrives at construction); a bare parameter (no getter) can never receive one
    val isCtorBound = (g: ru.MethodSymbol) => ctorParamNames.contains(g.name.decodedName.toString)
    val bareCtorParams = ctorParamNames.filterNot(n => getters.exists(_.name.decodedName.toString == n))
    if (primaryCtorRelevant && bareCtorParams.nonEmpty) {
      warn(s"converter for $binaryName skipped: plain class constructor parameter(s) ${bareCtorParams.mkString(", ")} are not properties (no public getter) and cannot be populated from JSON; runtime reflection will handle this class")
      return None
    }
    val injectedCtorParams = if (scan.jackson) ctorParamSyms.filter(p => p.annotations.exists(_.toString.startsWith("com.fasterxml.jackson.annotation.JacksonInject"))) else Nil
    if (primaryCtorRelevant && injectedCtorParams.nonEmpty) {
      warn(s"converter for $binaryName skipped: constructor parameter(s) ${injectedCtorParams.map(_.name.decodedName.toString).mkString(", ")} are @JacksonInject-injected — the converter cannot supply them; runtime reflection will handle this class")
      return None
    }
    val ctorBound = if (withBuilder) Nil else getters.filter(isCtorBound)
    val setterGetters = if (withBuilder) Nil else jsonGetters.filterNot(isCtorBound)
    val pairs = setterGetters.flatMap { g =>
      val setName = g.name.decodedName.toString + "_="
      methods.find(d => d.name.decodedName.toString == setName && d.paramLists.flatten.length == 1).map(s => (g, s))
    }
    val pairless = setterGetters.filterNot(g => pairs.exists(_._1 == g))
    if (!withBuilder && (pairless.nonEmpty || (ctorBound.isEmpty && pairs.isEmpty))) {
      // name the members that exist but are unreachable — an annotated class turns that
      // into a hard error; anything else keeps the warn-and-fall-back treatment
      val allMethods = members.filter(m => m.isMethod && !m.isSynthetic && !objectMethods.contains(m.name.decodedName.toString)).map(_.asMethod)
      val blocked = pairless.flatMap { g =>
        val setName = g.name.decodedName.toString + "_="
        allMethods.find(d => d.name.decodedName.toString == setName && d.paramLists.flatten.length == 1)
          .filterNot(accessible)
          .map(_ => s"property '${g.name.decodedName.toString}' has an inaccessible setter")
      }
      val msg =
        if (blocked.nonEmpty) s"${blocked.mkString(", ")} — generated code cannot access them"
        else "no complete set of public getter/setter properties"
      reject(msg)
      return None
    }
    // completeness checked above; getter order is source declaration order — drives array positions and writes
    val props =
      if (!withBuilder) getters
      else {
        // builder model: a property is a getter with a fluent builder method (one parameter,
        // returning the builder type — Java's exactness rule); setters play no part
        val builderSym = builderInfo.get._3
        val builderMembers = builderSym.info.members.toList
        val matched = jsonGetters.flatMap { g =>
          val gname = g.name.decodedName.toString
          val sameName = builderMembers.collect { case m if m.isMethod && !m.isSynthetic => m.asMethod }
            .filter(m => m.name.decodedName.toString == gname && m.paramLists.flatten.length == 1)
          sameName.find(m => m.returnType.typeSymbol == builderSym) match {
            case Some(_) => Some(g)
            case None =>
              if (sameName.nonEmpty)
                warn(s"Skipping over method '$gname' because its return type is not the expected builder type")
              None
          }
        }
        val missing = jsonGetters.map(_.name.decodedName.toString).diff(matched.map(_.name.decodedName.toString))
        if (missing.nonEmpty) {
          reject(s"property(ies) ${missing.mkString(", ")} have no fluent builder method (one parameter, returning the builder type)")
          return None
        }
        matched
      }
    // @JsonAttribute on a plain var lands on the backing field, not the getter; backing-field
    // symbols of public vars are not flagged public (names may carry a trailing space)
    val fieldSyms = members.filter(m => !m.isMethod).groupBy(_.name.decodedName.toString.trim)
    // val/var parameter annotations land on the PARAMETER symbol, not the getter or backing field (probe-verified)
    val ctorParamAnns = ctorParamSyms.map(p => p.name.decodedName.toString.trim -> p.annotations).toMap
    val fields = scala.collection.mutable.ArrayBuffer.empty[FieldShape]
    val seen = scala.collection.mutable.LinkedHashSet[String]()
    var ignored = 0
    var failed = false
    props.foreach { g =>
      val name = g.name.decodedName.toString
      val anns = g.annotations ++ fieldSyms.getOrElse(name.trim, Nil).flatMap(_.annotations) ++
        ctorParamAnns.getOrElse(name.trim, Nil)
      val opts = propertyOptions(anns, scan)
      val annotated = anns.exists(_.toString.startsWith("com.dslplatform.json.JsonAttribute"))
      // under the EXPLICIT policy only annotated properties are part of the converter
      if (opts.ignore || (classOpts.objectFormatPolicy == "EXPLICIT" && !annotated)) ignored += 1
      else {
        val jsonName = opts.name.getOrElse(name)
        if (!seen.add(jsonName)) {
          warn(s"converter for $binaryName skipped: duplicate JSON property name '$jsonName'")
          failed = true
        }
        val kind = opts.converter match {
          case Some(fqcn) => classifyCustom(g.typeSignature.resultType, fqcn, loader)
          case None => classifyScala(mirror, g.typeSignature.resultType, name, probe, mixins, typeParamIndex, sym, converterRegistry, visiting, scan, usage, unknownMode)
        }
        kind match {
          case u: FieldKind.Unsupported if u.usageError =>
            // invalid explicit usage — WARNING keeps the class on the runtime-reflection
            // fallback instead of silently dropping an explicitly annotated property
            if (unknownMode == "ERROR" && !isCtorBound(g))
              throw new CodegenErrorException(s"converter for $binaryName: property '$name: ${u.description}' is not supported by the converter generator (unknown-types=ERROR)")
            else if (unknownMode == "ALLOW" && !isCtorBound(g))
              ignored += 1
            else {
              warn(s"converter for $binaryName skipped: property '$name: ${u.description}' is not supported by the converter generator; runtime reflection will handle this class")
              failed = true
            }
          case u: FieldKind.Unsupported =>
            if (unknownMode == "ERROR" && !isCtorBound(g))
              throw new CodegenErrorException(s"converter for $binaryName: property '$name: ${u.description}' is not supported by the converter generator (unknown-types=ERROR)")
            else if (!isCtorBound(g)) {
              // Java generates under WARNING/ALLOW; a ctor-bound property cannot be omitted
              // (the constructor needs the arg), so those still skip the class below
              if (unknownMode == "WARNING")
                warn(s"converter for $binaryName: property '$name: ${u.description}' is not supported by the converter generator — the property is omitted from the generated converter")
              ignored += 1
            } else {
              warn(s"converter for $binaryName skipped: property '$name: ${u.description}' is not supported by the converter generator; runtime reflection will handle this class")
              failed = true
            }
          case ok
              if typeParamNames.nonEmpty && ok.isInstanceOf[FieldKind.ArrayOf] && FieldKind.containsTypeParam(ok) =>
            // case classes have a reflective-construction path for Array[T] fields;
            // plain-class setter assignment does not (primitive arrays fail the cast)
            warn(s"converter for $binaryName skipped: property '$name: array of a type parameter' is not supported by generic plain classes; runtime reflection will handle this class")
            failed = true
          case ok =>
            fields += FieldShape(
              name = name,
              jsonName = jsonName,
              altNames = opts.altNames,
              kind = ok,
              // ctor-bound properties are mandatory: the construction cannot proceed without them
              mandatory = opts.mandatory || (isCtorBound(g) && !withBuilder),
              explicitMandatory = opts.mandatory,
              index = opts.index,
              alwaysWrite = opts.alwaysWrite,
              nullable = resolveNullable(opts.nullable, ok),
              explicitName = opts.name.isDefined,
              declaredType = renderType(g.typeSignature.resultType),
              fullMatch = opts.fullMatch)
        }
      }
    }
    if (failed || fields.length != props.length - ignored) return None
    if (!validateClassOptions(binaryName, classOpts, fields.toList, isCase = false)) return None
    // creatorArgs: the creator ctor parameters matched to properties BY NAME — an
    // unmatched parameter is a hard error for annotated classes, warn-and-skip otherwise
    val creatorArgs = creatorMethod match {
      case None => Nil
      case Some(cm) =>
        val names = cm.paramLists.flatten.map(_.name.decodedName.toString.trim)
        val unmatched = names.filterNot(n => fields.exists(_.name == n))
        if (unmatched.nonEmpty) {
          reject(s"creator constructor parameter(s) ${unmatched.mkString(", ")} have no matching property")
          return None
        }
        names
    }
    Some(shape(binaryName, fields.toList, isCase = false, ctorArgs = if (withBuilder) Nil else ctorParamNames, classOpts = classOpts, typeParameters = typeParamNames)
      .copy(creatorArgs = creatorArgs, builder = builderInfo.map { case (f, b, bsym) => BuilderCreator(f, b, bsym.fullName.toString.replace('$', '.')) }))
  }

  /**
   * Reads @JsonAttribute values through the annotation trees' literal `const` accessors —
   * the runtime universe hands out internal AnnotationInfo objects that do not implement
   * the annotation interface. Only explicitly set members are present; defaults come from
   * DefaultAttrOptions.
   */
  /**
   * Property options: @JsonAttribute values (which win per field — Java's findNameAlias
   * order) merged with the Jackson/JSON-B/gson annotations the Java processor recognizes
   * (value() = wire name, index(), required(); ignores drop the property). Non-null
   * markers stay unrecognized — Java gates those behind dsljson.nullable. `scan` decides which
   * external families are read at all.
   */
  private def propertyOptions(anns: Seq[Any], scan: ScanOptions = ScanOptions.None): AttrOptions = {
    val base = anns.find(_.toString.startsWith("com.dslplatform.json.JsonAttribute"))
      .flatMap(readJsonAttribute).getOrElse(DefaultAttrOptions)
    val external = readExternalPropertyOptions(anns, scan)
    if (external == DefaultAttrOptions) base
    else base.copy(
      name = base.name.orElse(external.name),
      index = if (base.index != -1) base.index else external.index,
      mandatory = base.mandatory || external.mandatory,
      ignore = base.ignore || external.ignore)
  }

  private def readExternalPropertyOptions(anns: Seq[Any], scan: ScanOptions = ScanOptions.None): AttrOptions = {
    var name: Option[String] = None
    var index = -1
    var mandatory = false
    var ignore = false
    anns.foreach { a =>
      val s = a.toString
      val kind =
        if ((scan.jackson && s.startsWith("com.fasterxml.jackson.annotation.JsonIgnore")) ||
          (scan.jsonb && s.startsWith("javax.json.bind.annotation.JsonbTransient"))) "ignore"
        else if (scan.jackson && s.startsWith("com.fasterxml.jackson.annotation.JsonProperty")) "jackson"
        else if ((scan.gson && s.startsWith("com.google.gson.annotations.SerializedName")) ||
          (scan.jsonb && s.startsWith("javax.json.bind.annotation.JsonbProperty"))) "alias"
        else ""
      if (kind.nonEmpty) {
        try {
          if (kind == "ignore") ignore = true
          else {
            val info = a.asInstanceOf[scala.reflect.internal.AnnotationInfos#AnnotationInfo]
            info.assocs.foreach { case (n, arg) =>
              val member = n.toString
              if (member == "value") { if (name.isEmpty) name = constOf(arg).filter(_.nonEmpty) }
              else if (kind == "jackson" && member == "index") {
                val i = constInt(arg).getOrElse(-1)
                if (i != -1) index = i
              } else if (kind == "jackson" && member == "required" && constBool(arg).contains(true)) mandatory = true
            }
          }
        } catch { case _: Throwable => }
      }
    }
    AttrOptions(name, Nil, ignore, mandatory, None, index, alwaysWrite = false, None)
  }

  /**
   * Java's annotatedFactory parity: a @JsonCreator/@JsonbCreator companion method. Generic
   * classes keep their constructor path — their construction is manifest-dependent.
   * `scan` gates the two creator families (Java's dsljson.jackson / dsljson.jsonb); off by
   * default, like every external family.
   */
  /**
   * A member is callable from generated code (which lives in the model's package) when it is
   * public, or its qualified-private qualifier is an ancestor package (private[pkg] —
   * probe-verified).
   */
  private def isCallableFrom(d: ru.Symbol, modelPackage: String): Boolean =
    d.isPublic || {
      val pw = d.privateWithin
      pw != null && pw != ru.NoSymbol && pw.isPackageClass && modelPackage.nonEmpty && {
        val pkg = pw.fullName.toString
        modelPackage == pkg || modelPackage.startsWith(pkg + ".")
      }
    }

  private[codegen] def findFactory(mirror: ru.Mirror, cls: Class[_], scan: ScanOptions = ScanOptions.None): Option[FactoryCreator] = {
    val found: Option[ru.MethodSymbol] =
      try {
        val sym = mirror.classSymbol(cls).asClass
        if (sym.typeParams.nonEmpty) None
        else {
          val comp = sym.companion
          if (comp == null || comp == ru.NoSymbol || !comp.isModule) None
          else
            comp.info.members.toList.find { m =>
              m.isMethod && m.annotations.exists { a =>
                val s = a.toString
                (scan.jackson && s.startsWith("com.fasterxml.jackson.annotation.JsonCreator")) ||
                  (scan.jsonb && s.startsWith("javax.json.bind.annotation.JsonbCreator"))
              }
            }.map(_.asMethod)
        }
      } catch { case _: Throwable => None }
    found match {
      case None => None
      case Some(m) =>
        val mname = m.name.decodedName.toString
        val params = m.paramLists.flatten.zipWithIndex.map { case (p, i) =>
          // the synthesized `<method>$default$<n>` getter decides whether an unmatched
          // parameter is still suppliable when the emitted named-argument call is built
          val hasDefault =
            try m.owner.typeSignature.member(ru.TermName(mname + "$default$" + (i + 1))) != ru.NoSymbol
            catch { case _: Throwable => false }
          FactoryParam(p.name.decodedName.toString, propertyOptions(p.annotations, scan).name, hasDefault)
        }
        Some(FactoryCreator(mname, params, m))
    }
  }

  /**
   * Java's findBuilder parity: Case B (companion factory method + build method) or
   * Case A (an annotated build method, no factory). Generic classes stay out —
   * construction is manifest-dependent.
   */
  private def detectBuilder(sym: ru.ClassSymbol, typeParamNames: List[String], scan: ScanOptions = ScanOptions.None): Option[(Option[String], String, ru.ClassSymbol)] = {
    if (typeParamNames.nonEmpty) return None
    try {
      val comp = sym.companion
      if (comp == null || comp == ru.NoSymbol || !comp.isModule) None
      else {
        val compName = comp.name.decodedName.toString
        def buildOf(builderSym: ru.ClassSymbol): Option[ru.MethodSymbol] =
          builderSym.info.members.collect { case m if m.isMethod && !m.isSynthetic => m.asMethod }
            .find(m => m.paramLists.flatten.isEmpty && m.returnType.typeSymbol == sym)
        // Case B (Java's structural findBuilder): a no-arg companion method returning a
        // companion-nested class + a no-arg build method on it
        val factoryM = comp.info.members.collect { case m if m.isMethod => m.asMethod }.find { m =>
          m.paramLists.flatten.isEmpty && m.returnType.typeSymbol.isClass &&
            m.returnType.typeSymbol.owner.isModuleClass &&
            m.returnType.typeSymbol.owner.name.decodedName.toString == compName
        }
        factoryM match {
          case Some(fm) =>
            val builderSym = fm.returnType.typeSymbol.asClass
            buildOf(builderSym).map(bm => (Some(fm.name.decodedName.toString), bm.name.decodedName.toString, builderSym))
          case None =>
            // Case A (Java's processAnnotation): an annotated build method inside a
            // companion-nested builder class — no factory required. The emitted
            // `new Builder()` needs a no-arg builder ctor; the method must be public,
            // zero-arg and return the model.
            def isCreatorAnn(s: String): Boolean =
              (scan.jackson && s.startsWith("com.fasterxml.jackson.annotation.JsonCreator")) ||
                (scan.jsonb && s.startsWith("javax.json.bind.annotation.JsonbCreator")) ||
                s.startsWith("com.dslplatform.json.CompiledJson")
            comp.info.members.collect { case t if t.isClass => t.asClass }
              .flatMap { bc =>
                val noArgCtor = try bc.primaryConstructor.asMethod.paramLists.flatten.isEmpty
                catch { case _: Throwable => false }
                if (!noArgCtor) None
                else
                  bc.info.members.collect { case m if m.isMethod && !m.isSynthetic && m.isPublic => m.asMethod }
                    .find { m =>
                      m.paramLists.flatten.isEmpty && m.returnType.typeSymbol == sym &&
                        m.annotations.exists(a => isCreatorAnn(a.toString))
                    }
                    .map(bm => (None: Option[String], bm.name.decodedName.toString, bc))
              }
              .headOption
        }
      }
    } catch { case _: Throwable => None }
  }

  private def readJsonAttribute(a: Any): Option[AttrOptions] = {
    try {
      val info = a.asInstanceOf[scala.reflect.internal.AnnotationInfos#AnnotationInfo]
      var opts = DefaultAttrOptions
      info.assocs.foreach { case (n, arg) =>
        n.toString match {
          case "name" => opts = opts.copy(name = constOf(arg).filter(_.nonEmpty))
          case "alternativeNames" => opts = opts.copy(altNames = argsOf(arg).flatMap(constOf))
          case "ignore" => opts = opts.copy(ignore = constBool(arg).getOrElse(false))
          case "mandatory" => opts = opts.copy(mandatory = constBool(arg).getOrElse(false))
          case "nullable" => opts = opts.copy(nullable = constBool(arg))
          case "index" => opts = opts.copy(index = constInt(arg).getOrElse(-1))
          case "includeToMinimal" => opts = opts.copy(alwaysWrite = constEnumName(arg).contains("ALWAYS"))
          case "converter" => opts = opts.copy(converter = constClassOf(arg).filter(_.nonEmpty))
          case "hashMatch" => opts = opts.copy(fullMatch = isFullMatch(arg))
          case _ =>
        }
      }
      Some(opts)
    } catch {
      case _: Throwable =>
        warn("@JsonAttribute values could not be read (unexpected scala-reflect internals); using property names as-is")
        None
    }
  }

  private def constOf(arg: Any): Option[String] =
    try {
      val constant = arg.getClass.getMethod("const").invoke(arg)
      Option(constant.getClass.getMethod("value").invoke(constant)).flatMap(v => Option(String.valueOf(v)))
    } catch { case _: Throwable => None }

  /**
   * Java's Analysis.isFullMatch: `@JsonAttribute(hashMatch = …)` negated. Dispatch always matches
   * on the name hash — the member is named after the optimisation it turns off — so this is the
   * extra exact-name check.
   */
  private def isFullMatch(member: Any): Boolean = constBool(member).contains(false)

  private def constBool(arg: Any): Option[Boolean] =
    try {
      val constant = arg.getClass.getMethod("const").invoke(arg)
      constant.getClass.getMethod("value").invoke(constant) match {
        case b: java.lang.Boolean => Some(b.booleanValue())
        case _ => None
      }
    } catch { case _: Throwable => None }

  private def constInt(arg: Any): Option[Int] =
    try {
      val constant = arg.getClass.getMethod("const").invoke(arg)
      constant.getClass.getMethod("value").invoke(constant) match {
        case i: java.lang.Integer => Some(i.intValue())
        case _ => None
      }
    } catch { case _: Throwable => None }

  private def constClassOf(arg: Any): Option[String] =
    try {
      val constant = arg.getClass.getMethod("const").invoke(arg)
      try Some(constant.getClass.getMethod("stringValue").invoke(constant).asInstanceOf[String])
      catch {
        case _: Throwable =>
          Option(constant.getClass.getMethod("value").invoke(constant)).map(String.valueOf)
      }
    } catch { case _: Throwable => None }

  private def constEnumName(arg: Any): Option[String] =
    try {
      val constant = arg.getClass.getMethod("const").invoke(arg)
      try {
        val sym = constant.getClass.getMethod("symbolValue").invoke(constant)
        val name = sym.getClass.getMethod("name").invoke(sym)
        val decoded = name.getClass.getMethod("decodedName").invoke(name)
        Some(String.valueOf(decoded)).filter(_ != "null")
      } catch {
        case _: Throwable =>
          // scalac renders java enum constants as "Java enum <NAME>" in stringValue
          try {
            val s = constant.getClass.getMethod("stringValue").invoke(constant).asInstanceOf[String]
            Some(s.stripPrefix("Java enum "))
          } catch { case _: Throwable => None }
      }
    } catch { case _: Throwable => None }

  private def argsOf(arg: Any): Seq[Any] =
    try arg.getClass.getMethod("args").invoke(arg).asInstanceOf[Array[Any]].toSeq
    catch { case _: Throwable => Nil }

  private def warn(msg: String): Unit = Console.err.println(s"[dsl-json] WARNING: $msg")

  private val ShortTypeNames = Map(
    "scala.Int" -> "Int", "scala.Long" -> "Long", "scala.Double" -> "Double",
    "scala.Float" -> "Float", "scala.Short" -> "Short", "scala.Byte" -> "Byte",
    "scala.Boolean" -> "Boolean", "scala.Char" -> "Char", "scala.Unit" -> "Unit")

  /** Renders a Scala type as source code usable in a var declaration. */
  private def renderType(t: ru.Type): String = {
    val sym = t.typeSymbol
    if (sym.fullName == "scala.Array")
      t.typeArgs.headOption.map(e => s"Array[${renderType(e)}]").getOrElse("Array")
    else if (t.typeArgs.isEmpty) ShortTypeNames.getOrElse(sym.fullName, sym.fullName)
    else s"${sym.fullName}[${t.typeArgs.map(renderType).mkString(", ")}]"
  }

  /** Default value expression for ignored constructor parameters (they must still be passed to the constructor). */
  private def ctorDefault(t: ru.Type): String =
    try t.typeSymbol.fullName match {
      case "scala.Int" => "0"
      case "scala.Long" => "0L"
      case "scala.Double" => "0.0"
      case "scala.Float" => "0.0f"
      case "scala.Short" => "0.toShort"
      case "scala.Byte" => "0.toByte"
      case "scala.Char" => "'\\u0000'"
      case "scala.Boolean" => "false"
      case "scala.Unit" => "()"
      case _ => "null"
    } catch { case _: Throwable => "null" }

  private def classifyCustom(t: ru.Type, converterFqcn: String, loader: ClassLoader): FieldKind = {
    val rendered = renderType(t)
    if (PrimitiveNames.contains(t.typeSymbol.fullName))
      FieldKind.Unsupported(s"converter on primitive type $rendered", usageError = true)
    else FieldKind.Custom(converterFqcn, rendered, defaultValue = converterDefault(converterFqcn, loader), form = converterForm(converterFqcn, loader), binder = converterBinderForm(converterFqcn, loader))
  }

  /**
   * The converter's JSON_DEFAULT (Java's ConverterInfo.defaultValue) — a static constant
   * field or accessor (Java names or camelCase forms; def/val both compile to accessors),
   * rendered as a Scala literal; null when absent or not constant.
   */
  private def converterDefault(fqcn: String, loader: ClassLoader): Option[String] = {
    if (loader == null) return None
    def load(name: String): Class[_] = try Class.forName(name, false, loader) catch { case _: Throwable => null }
    def fromField(c: Class[_]): Option[String] =
      try {
        val f = c.getField("JSON_DEFAULT")
        val mod = f.getModifiers
        if (java.lang.reflect.Modifier.isStatic(mod) && java.lang.reflect.Modifier.isFinal(mod)) renderScalaConstant(f.get(null)) else None
      } catch { case _: Throwable => None }
    def fromMethod(c: Class[_], instance: Any): Option[String] = {
      def probe(name: String): Option[String] =
        try {
          val m = c.getMethod(name)
          if (m.getParameterCount == 0 && (java.lang.reflect.Modifier.isStatic(m.getModifiers) || instance != null))
            renderScalaConstant(if (instance != null) m.invoke(instance) else m.invoke(null))
          else None
        } catch { case _: Throwable => None }
      // Java names plus the accessor forms — `def`/`val jsonDefault` both compile to a
      // jsonDefault() accessor (+ forwarder)
      Seq("JSON_DEFAULT", "getJSON_DEFAULT", "jsonDefault", "getJsonDefault")
        .foldLeft(Option.empty[String])((acc, n) => acc.orElse(probe(n)))
    }
    val cls = load(fqcn)
    if (cls != null) {
      val byField = fromField(cls)
      val byMethod = fromMethod(cls, null)
      if (byField.isDefined || byMethod.isDefined) byField.orElse(byMethod)
      else {
        val mod = load(fqcn + "$")
        if (mod != null) {
          val moduleInstance = try mod.getField("MODULE$").get(null) catch { case _: Throwable => null }
          if (moduleInstance != null) fromMethod(mod, moduleInstance) else fromMethod(mod, null)
        } else None
      }
    } else {
      val mod = load(fqcn + "$")
      if (mod == null) None
      else {
        val moduleInstance = try mod.getField("MODULE$").get(null) catch { case _: Throwable => null }
        if (moduleInstance != null) fromMethod(mod, moduleInstance) else fromMethod(mod, null)
      }
    }
  }

  private def renderScalaConstant(v: Any): Option[String] = v match {
    case i: Int => Some(i.toString)
    case l: Long => Some(s"${l}L")
    case b: Boolean => Some(b.toString)
    case s: String => Some("\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
    case d: Double => Some(s"${d}d")
    case f: Float => Some(s"${f}f")
    case other =>
      warn(s"converter JSON_DEFAULT of type ${if (other == null) "null" else other.getClass.getName} is not a supported constant literal; the default is not applied")
      None
  }

  /**
   * Resolves explicit @JsonAttribute(nullable): false coerces to the type default, so it
   * is kept only for types that have one (String, BigDecimal/BigInt, UUID, arrays);
   * primitives can't be null and Option is null-exempt — dropped for both. Types without
   * a default drop it with a warning (null passes through as if unannotated).
   */
  private def resolveNullable(nullable: Option[Boolean], kind: FieldKind): Option[Boolean] =
    if (!nullable.contains(false)) nullable
    else kind match {
      case FieldKind.Inline(s) if s.nullDefault.isDefined => Some(false)
      case FieldKind.Inline(_) => None // primitives cannot be null — exempt
      case _: FieldKind.ArrayOf | _: FieldKind.Collection => Some(false) // empty defaults
      // a type-parameter-widened Map has no natural coercion default — dropped like types without defaults
      case m: FieldKind.Map2 if FieldKind.containsTypeParam(m) => None
      case _: FieldKind.Map2 => Some(false)
      case _: FieldKind.Option => None // Option is null-exempt by design
      // Nested/Custom/Delegate have no default to coerce to — unset (strict); the
      // converter's JSON_DEFAULT is the type's global default, not null handling
      case _ => None
    }

  /**
   * Java-parity validations: array format needs distinct indices; setter-based classes
   * with multiple properties need every property indexed. Invalid classes fall back to runtime.
   */
  private def validateClassOptions(binaryName: String, classOpts: ClassOptions, fields: Seq[FieldShape], isCase: Boolean): Boolean = {
    if (classOpts.formats.contains("ARRAY")) {
      val indices = fields.filter(_.index != -1).map(_.index)
      if (indices.distinct.length != indices.length) {
        warn(s"converter for $binaryName skipped: duplicate index in @JsonAttribute — index values must be distinct to be used in array format; runtime reflection will handle this class")
        return false
      }
      if (!isCase && fields.length > 1 && fields.exists(_.index == -1)) {
        val missing = fields.filter(_.index == -1).map(_.name).mkString(", ")
        warn(s"converter for $binaryName skipped: when array format is used on a class with multiple properties all properties must have index order defined (missing: $missing); runtime reflection will handle this class")
        return false
      }
    }
    if (classOpts.objectFormatPolicy == "FULL") {
      fields.filter(_.alwaysWrite).foreach { f =>
        warn(s"object format of $binaryName is FULL, so all properties are always included in the output — includeToMinimal=ALWAYS on '${f.name}' has no effect")
      }
    }
    true
  }

  /**
   * Applies the naming strategy (instantiated through the generator classloader) by
   * rewriting property JSON names. The strategy is resolved per class: the class level
   * `namingStrategy` wins, otherwise `defaultNaming` (the generator `--naming=` option,
   * sbt `dslJsonNaming`). Failures skip the class and fall back to runtime reflection.
   *
   * The supported contract is the keyed one — `List[PropertyInfo]` in, a map keyed by those
   * same instances out, so a returned name always belongs to an unambiguous property.
   * A strategy which only implements the deprecated id-keyed overload is bridged onto it.
   */
  def applyNaming(
    shape: CaseClassShape,
    loader: ClassLoader,
    defaultNaming: Option[String] = None): Option[CaseClassShape] = {
    val configured = shape.namingStrategy.orElse(defaultNaming)
    if (configured.isEmpty) return Some(shape)
    val fqcn = configured.get
    val strategy =
      try {
        val cls = Class.forName(fqcn, false, loader)
        cls.getDeclaredConstructor().newInstance() match {
          case ns: NamingStrategy => ns
          case _ =>
            warn(s"naming strategy $fqcn does not implement ${classOf[NamingStrategy].getName}; runtime reflection will handle the annotated class")
            return None
        }
      } catch {
        case e: Throwable =>
          warn(s"unable to create an instance of NamingStrategy $fqcn (${e.getMessage}); runtime reflection will handle the annotated class")
          return None
      }
    val properties = new java.util.ArrayList[PropertyInfo](shape.fields.size)
    shape.fields.foreach(f => properties.add(propertyInfo(f, shape.binaryName)))
    val names =
      try strategy.prepareNames(properties)
      catch {
        case e: Throwable =>
          warn(s"naming strategy $fqcn failed (${e.getMessage}); runtime reflection will handle the annotated class")
          return None
      }
    val renamed =
      if (names != null) {
        import scala.collection.JavaConverters._
        val byId = names.asScala.map { case (p, n) => (p.id(), n) }.toMap
        shape.fields.map { f =>
          byId.get(propertyId(f)) match {
            case Some(mapped) => f.copy(jsonName = mapped)
            case None => f
          }
        }
      } else applyLegacyNaming(shape, strategy)
    Some(shape.copy(fields = renamed))
  }

  /**
   * Bridges a strategy which only implements the deprecated id-keyed overload. The framework
   * hands it processor `AttributeInfo` instances, which do not exist at generation time, so
   * they are fabricated through proxies; new strategies should use the keyed API instead.
   */
  private def applyLegacyNaming(shape: CaseClassShape, strategy: NamingStrategy): Seq[FieldShape] = {
    val attrs = new java.util.LinkedHashMap[String, AttributeInfo]()
    shape.fields.foreach(f => attrs.put(propertyId(f), attributeInfo(f)))
    val names =
      try strategy.prepareNames(attrs)
      catch {
        case e: Throwable =>
          warn(s"naming strategy failed (${e.getMessage}); runtime reflection will handle the annotated class")
          return shape.fields
      }
    if (names == null) return shape.fields
    shape.fields.map { f =>
      val mapped = names.get(propertyId(f))
      if (mapped != null) f.copy(jsonName = mapped) else f
    }
  }

  /** Framework-only property view handed to a naming strategy. */
  private def propertyInfo(f: FieldShape, ownerName: String): PropertyInfo = {
    import scala.collection.JavaConverters._
    new PropertyInfo(
      ownerName,
      propertyId(f),
      f.name,
      if (f.explicitName) f.jsonName else null,
      f.altNames.toList.asJava,
      f.index,
      f.mandatory,
      if (f.declaredType.nonEmpty) f.declaredType else f.name)
  }

  /** Java AttributeInfo id: the explicit alias when present, otherwise the property name. */
  private def propertyId(f: FieldShape): String =
    if (f.explicitName) f.jsonName else f.name

  /**
   * Builds the AttributeInfo view for naming strategies. javax compiler API elements are
   * unavailable at generation time and AttributeInfo's constructor derives a read-property
   * description from the accessor — a dynamic proxy answers the few methods actually
   * invoked; strategies should rely on id/name/alias/index/mandatory.
   */
  private def attributeInfo(f: FieldShape): AttributeInfo =
    new AttributeInfo(
      f.name,
      proxyElement(f.name), null, null, null,
      proxyType(if (f.declaredType.nonEmpty) f.declaredType else f.name),
      false, false, false,
      null,
      true,
      f.mandatory,
      f.index,
      if (f.explicitName) f.jsonName else null,
      true,
      null,
      if (f.alwaysWrite) JsonAttribute.IncludePolicy.ALWAYS else JsonAttribute.IncludePolicy.NON_DEFAULT,
      null,
      false,
      new java.util.LinkedHashSet[TypeMirror](),
      if (f.declaredType.nonEmpty) f.declaredType else f.name,
      new java.util.HashMap[String, java.lang.Integer](),
      new java.util.HashMap[String, TypeMirror](),
      false)

  private def proxyElement(name: String): javax.lang.model.element.ExecutableElement = {
    val handler = new java.lang.reflect.InvocationHandler {
      override def invoke(proxy: AnyRef, method: java.lang.reflect.Method, args: Array[AnyRef]): AnyRef =
        method.getName match {
          case "getSimpleName" => new StringName(name)
          case "toString" => name
          case "hashCode" => Integer.valueOf(System.identityHashCode(proxy))
          case "equals" => java.lang.Boolean.valueOf(proxy eq args(0))
          case _ => null
        }
    }
    java.lang.reflect.Proxy
      .newProxyInstance(classOf[NamingStrategy].getClassLoader, Array(classOf[javax.lang.model.element.ExecutableElement]), handler)
      .asInstanceOf[javax.lang.model.element.ExecutableElement]
  }

  /** AttributeInfo's constructor inspects the property type, so a proxy answers getKind/toString. */
  private def proxyType(declaredType: String): TypeMirror = {
    val handler = new java.lang.reflect.InvocationHandler {
      override def invoke(proxy: AnyRef, method: java.lang.reflect.Method, args: Array[AnyRef]): AnyRef =
        method.getName match {
          case "getKind" => TypeKind.DECLARED
          case "toString" => declaredType
          case "hashCode" => Integer.valueOf(System.identityHashCode(proxy))
          case "equals" => java.lang.Boolean.valueOf(proxy eq args(0))
          case _ => null
        }
    }
    java.lang.reflect.Proxy
      .newProxyInstance(classOf[NamingStrategy].getClassLoader, Array(classOf[TypeMirror]), handler)
      .asInstanceOf[TypeMirror]
  }

  /** javax.lang.model.element.Name is a CharSequence interface — getSimpleName must return one. */
  private class StringName(s: String) extends Name {
    def length(): Int = s.length()
    def charAt(index: Int): Char = s.charAt(index)
    def subSequence(start: Int, end: Int): CharSequence = s.substring(start, end)
    override def contentEquals(x: CharSequence): Boolean = s.contentEquals(x)
    override def toString: String = s
  }

  /**
   * Every converter referenced by the shape must load and expose JSON_READER/JSON_WRITER
   * members (static fields or Scala-object forwarders); invalid converters fall the whole
   * class back to runtime reflection.
   */
  def checkConverters(shape: CaseClassShape, loader: ClassLoader): Boolean = {
    shape.fields.flatMap {
      case FieldShape(_, _, _, FieldKind.Custom(fqcn, _, _, _, _, _), _, _, _, _, _, _, _, _, _) => Some(fqcn)
      case _ => None
    }.distinct.forall(fqcn => validateConverter(fqcn, loader))
  }

  /**
   * The type-level @JsonConverter association registry: each discovered converter class
   * contributes its target() — members validated like the explicit path (invalid →
   * unregistered), JSON_DEFAULT through the same lookup. Scala-reflect sees CLASS
   * retention exactly like @CompiledJson.
   */
  def buildConverterRegistry(mirror: ru.Mirror, classes: Seq[Class[_]], loader: ClassLoader): Map[String, ConverterRecord] = {
    val reg = scala.collection.mutable.LinkedHashMap.empty[String, ConverterRecord]
    classes.foreach { cls =>
      try {
        val sym = mirror.classSymbol(cls).asClass
        sym.annotations.find(_.toString.startsWith("com.dslplatform.json.JsonConverter")).foreach { a =>
          val info = a.asInstanceOf[scala.reflect.internal.AnnotationInfos#AnnotationInfo]
          val target = info.assocs.collectFirst { case (n, arg) if n.toString == "target" => constClassOf(arg) }.flatten
          target.foreach { t =>
            val fqcn = cls.getName
            if (validateConverter(fqcn, loader)) {
              val key = t.replace('/', '.').replace('$', '.')
              if (reg.contains(key)) warn(s"duplicate @JsonConverter for $t — keeping the first; runtime reflection will handle the rest")
              else reg(key) = ConverterRecord(fqcn, converterDefault(fqcn, loader), converterForm(fqcn, loader), converterBinderForm(fqcn, loader))
            }
          }
        }
      } catch { case _: Throwable => }
    }
    reg.toMap
  }

  /**
   * The converter's member form for emitted references — the detection validateConverter
   * applies, exposed for the Custom construction sites. Unknown when no valid pair is
   * found or the class cannot load (validation then rejects it).
   */
  def converterForm(fqcn: String, loader: ClassLoader): String = {
    // no loader (nested-shape extraction): nothing can be probed — the standard modern form applies
    if (loader == null) return ConverterForms.Modern
    def load(name: String): Class[_] =
      try Class.forName(name, false, loader)
      catch { case _: Throwable => null }
    val cls = load(fqcn)
    val mod = load(fqcn + "$")
    // Java converters keep static fields on the class itself; Scala objects keep accessor
    // methods on the module class plus static forwarders on the class
    val holders: Seq[(Class[_], Boolean)] =
      Seq(cls, mod).flatMap(c => Option(c)).map(c => (c, c eq mod))
    holders.map { case (c, allowInstance) => formOf(c, allowInstance) }.find(_ != ConverterForms.Unknown).getOrElse(ConverterForms.Unknown)
  }

  /**
   * The declared member form: Modern (JSON_READER/JSON_WRITER static field or method),
   * Getter (getJSON_* accessors) or Legacy (read/write — Java's legacyDeclaration). A
   * declared binder doesn't affect the form; its well-formedness is validated separately.
   */
  private def formOf(cls: Class[_], allowInstance: Boolean): String = {
    def memberOk(name: String, expected: String): Boolean = {
      def fieldOk =
        try {
          val f = cls.getField(name)
          java.lang.reflect.Modifier.isStatic(f.getModifiers) && f.getType.getName.contains(expected)
        } catch { case _: Throwable => false }
      def methodOk(n: String) =
        try {
          val m = cls.getMethod(n)
          m.getParameterCount == 0 &&
            (java.lang.reflect.Modifier.isStatic(m.getModifiers) || allowInstance) &&
            m.getReturnType.getName.contains(expected)
        } catch { case _: Throwable => false }
      fieldOk || methodOk(name)
    }
    def legacyMethod(name: String, pred: java.lang.reflect.Method => Boolean): Boolean =
      try cls.getMethods.exists(m => m.getName == name && pred(m))
      catch { case _: Throwable => false }
    def staticOrInstance(m: java.lang.reflect.Method): Boolean =
      java.lang.reflect.Modifier.isStatic(m.getModifiers) || allowInstance
    def isReaderParam(m: java.lang.reflect.Method): Boolean =
      m.getParameterCount > 0 && m.getParameterTypes()(0).getName.startsWith("com.dslplatform.json.JsonReader")
    def isWriterParam(m: java.lang.reflect.Method): Boolean =
      m.getParameterCount > 0 && m.getParameterTypes()(0).getName.startsWith("com.dslplatform.json.JsonWriter")

    val modernReader = memberOk("JSON_READER", "ReadObject")
    val modernWriter = memberOk("JSON_WRITER", "WriteObject")
    if (modernReader && modernWriter) ConverterForms.Modern
    else if (memberOk("getJSON_READER", "ReadObject") && memberOk("getJSON_WRITER", "WriteObject")) ConverterForms.Getter
    else if (
      legacyMethod("read", m => staticOrInstance(m) && isReaderParam(m) && m.getReturnType != java.lang.Void.TYPE) &&
        legacyMethod("write", m => staticOrInstance(m) && m.getParameterCount == 2 && isWriterParam(m) && m.getReturnType == java.lang.Void.TYPE)
    ) ConverterForms.Legacy
    else ConverterForms.Unknown
  }

  /**
   * A converter can back generated code when it has a complete reader/writer pair in one
   * Java declaration form and — when declared — a well-formed JSON_BINDER/bind member.
   * Invalid converters fall the class back to runtime reflection.
   */
  private def validateConverter(fqcn: String, loader: ClassLoader): Boolean = {
    def memberOk(cls: Class[_], name: String, expected: String, allowInstance: Boolean): Boolean = {
      def fieldOk =
        try {
          val f = cls.getField(name)
          java.lang.reflect.Modifier.isStatic(f.getModifiers) && f.getType.getName.contains(expected)
        } catch { case _: Throwable => false }
      def methodOk =
        try {
          val m = cls.getMethod(name)
          m.getParameterCount == 0 &&
            (java.lang.reflect.Modifier.isStatic(m.getModifiers) || allowInstance) &&
            m.getReturnType.getName.contains(expected)
        } catch { case _: Throwable => false }
      fieldOk || methodOk
    }

    def load(name: String): Class[_] =
      try Class.forName(name, false, loader)
      catch { case _: Throwable => null }

    val cls = load(fqcn)
    val mod = load(fqcn + "$")
    if (cls == null && mod == null) {
      warn(s"converter $fqcn was not found on the generator classpath; runtime reflection will handle the annotated class")
      return false
    }
    if (converterForm(fqcn, loader) != ConverterForms.Unknown) {
      if (converterBinderForm(fqcn, loader) != ConverterForms.Invalid) true
      else {
        warn(s"converter $fqcn has an invalid JSON_BINDER/bind member; runtime reflection will handle the annotated class")
        false
      }
    } else {
      val holder = if (cls != null) cls else mod
      val allowInstance = cls == null
      if (!memberOk(holder, "JSON_READER", "ReadObject", allowInstance))
        warn(s"converter $fqcn is missing the JSON_READER (JsonReader.ReadObject) member; runtime reflection will handle the annotated class")
      else if (!memberOk(holder, "JSON_WRITER", "WriteObject", allowInstance))
        warn(s"converter $fqcn is missing the JSON_WRITER (JsonWriter.WriteObject) member; runtime reflection will handle the annotated class")
      else
        warn(s"converter $fqcn has invalid JSON_READER/JSON_WRITER members; runtime reflection will handle the annotated class")
      false
    }
  }

  /**
   * The binder member form for the emitted bind path (Modern JSON_BINDER / Getter
   * getJSON_BINDER / Legacy bind method); "" = none declared (the bind path stays on the
   * read expression), Invalid = declared but malformed (validation rejects). The bind
   * delegates with the current field value — the converter owns null handling.
   */
  def converterBinderForm(fqcn: String, loader: ClassLoader): String = {
    if (loader == null) return ""
    def load(name: String): Class[_] =
      try Class.forName(name, false, loader)
      catch { case _: Throwable => null }
    binderScan(load(fqcn), load(fqcn + "$"))
  }

  /** The binder scan behind converterBinderForm and validateConverter. */
  private def binderScan(cls: Class[_], mod: Class[_]): String = {
    val holders: Seq[(Class[_], Boolean)] =
      Seq(cls, mod).flatMap(c => Option(c)).map(c => (c, c eq mod))

    def fieldForm(c: Class[_]): Option[String] =
      try {
        val f = c.getField("JSON_BINDER")
        if (java.lang.reflect.Modifier.isStatic(f.getModifiers) && f.getType.getName.contains("BindObject"))
          Some(ConverterForms.Modern) else None
      } catch { case _: Throwable => None }

    def accessorForm(c: Class[_], allowInstance: Boolean, name: String, form: String): Option[String] =
      try {
        val m = c.getMethod(name)
        if (m.getParameterCount == 0 &&
          (java.lang.reflect.Modifier.isStatic(m.getModifiers) || allowInstance) &&
          m.getReturnType.getName.contains("BindObject")) Some(form) else None
      } catch { case _: Throwable => None }

    def legacyBindForm(c: Class[_], allowInstance: Boolean): Option[String] =
      try {
        if (c.getMethods.exists { m =>
          m.getName == "bind" && m.getParameterCount == 2 &&
            m.getParameterTypes()(0).getName.startsWith("com.dslplatform.json.JsonReader") &&
            m.getReturnType != java.lang.Void.TYPE &&
            (java.lang.reflect.Modifier.isStatic(m.getModifiers) || allowInstance)
        }) Some(ConverterForms.Legacy) else None
      } catch { case _: Throwable => None }

    def validOf(c: Class[_], ai: Boolean): Option[String] =
      fieldForm(c)
        .orElse(accessorForm(c, ai, "JSON_BINDER", ConverterForms.Modern))
        .orElse(accessorForm(c, ai, "getJSON_BINDER", ConverterForms.Getter))
        .orElse(legacyBindForm(c, ai))

    def declaredOf(c: Class[_], ai: Boolean): Boolean = {
      def fieldDeclared = try { c.getField("JSON_BINDER"); true } catch { case _: Throwable => false }
      def methodDeclared(name: String, arity: Int) =
        try c.getMethods.exists { m =>
          m.getName == name && m.getParameterCount == arity &&
            (java.lang.reflect.Modifier.isStatic(m.getModifiers) || ai)
        } catch { case _: Throwable => false }
      fieldDeclared || methodDeclared("JSON_BINDER", 0) || methodDeclared("getJSON_BINDER", 0) || methodDeclared("bind", 2)
    }

    // declared anywhere but well-formed nowhere → invalid
    if (!holders.exists { case (c, ai) => declaredOf(c, ai) }) ""
    else holders.flatMap { case (c, ai) => validOf(c, ai) }.headOption.getOrElse(ConverterForms.Invalid)
  }

  private def shape(
    binaryName: String,
    fields: Seq[FieldShape],
    isCase: Boolean,
    ctorArgs: Seq[String],
    classOpts: ClassOptions,
    typeParameters: Seq[String],
    isModule: Boolean = false): CaseClassShape = {
    // a discriminator shadowed by a property name is excluded in favor of that property
    val disc = classOpts.discriminator.filter { d =>
      val shadowed = fields.exists(f => f.jsonName == d || f.altNames.contains(d))
      if (shadowed) warn(s"discriminator '$d' on $binaryName is excluded in favor of the property with the same name")
      !shadowed
    }
    // Java rejects a quote/backslash-bearing $type alias: the runtime writes it raw
    // (FormatDescription.quotedTypeName), so the emitted JSON would not be valid
    val dsn = classOpts.deserializeName.filter { n =>
      val valid = !n.contains('"') && !n.contains('\\')
      if (!valid) warn(s"invalid deserialization name '$n' on $binaryName (contains quotes or escape chars); ignoring the name alias — the binary name is used for $$type dispatch")
      valid
    }
    CaseClassShape(
      binaryName = binaryName,
      scalaName = scalaName(binaryName),
      packageName = packageName(binaryName),
      fields = fields,
      isCase = isCase,
      ctorArgs = ctorArgs,
      formats = classOpts.formats,
      objectFormatPolicy = classOpts.objectFormatPolicy,
      onUnknown = classOpts.onUnknown,
      namingStrategy = classOpts.namingStrategy,
      deserializeName = dsn,
      discriminator = disc,
      typeParameters = typeParameters,
      isModule = isModule)
  }

  private def scalaName(binaryName: String): String =
    binaryName.substring(binaryName.lastIndexOf('.') + 1).replace('$', '.')

  private def packageName(binaryName: String): String = {
    val i = binaryName.lastIndexOf('.')
    if (i == -1) "" else binaryName.substring(0, i)
  }

  private def referenceName(binaryName: String): String = {
    val pkg = packageName(binaryName)
    val simple = scalaName(binaryName)
    if (pkg.isEmpty) simple else s"$pkg.$simple"
  }

  /**
   * Existential type arguments (`List[_]`, `Map[_, _]`, `Array[_]`) surface with the
   * scala.Any symbol and no runtime class — indistinguishable from an explicit `Any`
   * argument (same treatment, probe-verified). A bounded wildcard surfaces as its bound.
   */
  private def isExistentialArg(t: ru.Type): Boolean = t.typeSymbol.fullName == "scala.Any"

  /** A type argument that is the enclosing class's own type parameter — not renderable in a static lookup. */
  private def isOwnTypeParam(t: ru.Type, typeParams: Map[String, Int], classSym: ru.Symbol): Boolean = {
    val s = t.typeSymbol
    s.isType && !s.isClass && typeParams.contains(s.name.decodedName.toString) && s.owner == classSym
  }

  private def classifyScala(mirror: ru.Mirror, t: ru.Type, fieldName: String, probe: Option[DslJson[_]], mixins: Set[Class[_]], typeParams: Map[String, Int], classSym: ru.Symbol, converterRegistry: Map[String, ConverterRecord], visiting: Set[String], scan: ScanOptions, usage: AnnotationUsage, unknownMode: String): FieldKind = {
    val sym = t.typeSymbol
    sym.fullName match {
      case "scala.Array" =>
        t.typeArgs.headOption match {
          case Some(e) if isExistentialArg(e) =>
            // Array[_]: Object element delegate, gated at runtime like a type-parameter array
            FieldKind.ArrayOf(FieldKind.Delegate("java.lang.Object", existential = true))
          case Some(e) =>
            classifyScala(mirror, e, fieldName, probe, mixins, typeParams, classSym, converterRegistry, visiting, scan, usage, unknownMode) match {
              case u: FieldKind.Unsupported => u
              case ok =>
                // a type-parameter element can't be probed statically — the array delegate
                // resolves per manifest at construction and gates like any other delegate
                if (!FieldKind.containsTypeParam(ok) && !probeResolvable(probe, mirror, t))
                  FieldKind.Unsupported(s"array type ${t.toString} has no registered converter")
                else FieldKind.ArrayOf(ok)
            }
          case None => FieldKind.Unsupported("Array[_]")
        }
      case "scala.Option" =>
        t.typeArgs.headOption match {
          case Some(inner) => classifyScala(mirror, inner, fieldName, probe, mixins, typeParams, classSym, converterRegistry, visiting, scan, usage, unknownMode) match {
            case u: FieldKind.Unsupported => u
            case ok => FieldKind.Option(ok)
          }
          case None => FieldKind.Unsupported("Option[_]")
        }
      case name if CollectionNames.contains(name) =>
        t.typeArgs.headOption match {
          case Some(inner) if isExistentialArg(inner) =>
            // List[_]: Object element delegate — resolves through the runtime element
            // analyzers when in the chain, gated otherwise
            FieldKind.Collection(FieldKind.Delegate("java.lang.Object", existential = true), name)
          case Some(inner) => classifyScala(mirror, inner, fieldName, probe, mixins, typeParams, classSym, converterRegistry, visiting, scan, usage, unknownMode) match {
            case u: FieldKind.Unsupported => u
            case ok => FieldKind.Collection(ok, name)
          }
          case None => FieldKind.Unsupported(s"$name[_]")
        }
      case "scala.collection.immutable.Map" if t.typeArgs.lengthCompare(2) == 0 =>
        def argKind(a: ru.Type): FieldKind =
          if (isExistentialArg(a)) FieldKind.Delegate("java.lang.Object", existential = true)
          else classifyScala(mirror, a, fieldName, probe, mixins, typeParams, classSym, converterRegistry, visiting, scan, usage, unknownMode)
        (argKind(t.typeArgs.head), argKind(t.typeArgs(1))) match {
          case (ku: FieldKind.Unsupported, _) => ku
          case (_, vu: FieldKind.Unsupported) => vu
          case (ku, vu) => FieldKind.Map2(ku, vu)
        }
      case "scala.collection.immutable.Map" => FieldKind.Unsupported("Map[_,_]")
      case _ =>
        // a type parameter of the extracted class — resolved from the lookup's actual
        // arguments at construction; owner-checked so a same-named parameter of another
        // class cannot match
        if (sym.isType && !sym.isClass && typeParams.contains(sym.name.decodedName.toString) && sym.owner == classSym)
          FieldKind.TypeParam(typeParams(sym.name.decodedName.toString))
        else if (sym.isClass && sym.asClass.isCaseClass) {
          val nestedSym = sym.asClass
          if (usage == AnnotationUsage.Explicit && !isAnnotatedModel(nestedSym, scan))
            throw new CodegenErrorException(
              s"Annotation usage is EXPLICIT, but '${nestedSym.fullName}' is used implicitly through the '$fieldName' property of ${classSym.fullName} — " +
                "annotate it with @CompiledJson, ignore the property (@JsonAttribute(ignore = true)) or register a converter for it")
          // a back-reference into the shape being extracted: extracting it recursively is what
          // overflowed the stack on aggregates, so it becomes a lazy delegate (Java's
          // Context.useLazyResolution)
          if (visiting.contains(nestedSym.fullName)) {
            val cycleArgs = t.typeArgs.map(arg => classifyScala(mirror, arg, fieldName, probe, mixins, typeParams, classSym, converterRegistry, visiting, scan, usage, unknownMode))
            if (cycleArgs.exists(_.isInstanceOf[FieldKind.Unsupported]))
              FieldKind.Unsupported(s"type argument of ${sym.fullName} is not supported by the converter generator")
            else if (nestedSym.typeParams.isEmpty && cycleArgs.nonEmpty)
              FieldKind.Unsupported(s"recursive ${sym.fullName} is not generic but was referenced with type arguments")
            else FieldKind.LazyNested(referenceName(nestedSym.fullName.toString), cycleArgs)
          } else {
            // nested shapes only serve as delegate references, but honor their own @CompiledJson options
            val nestedOptions = nestedSym.annotations.find(_.toString.startsWith("com.dslplatform.json.CompiledJson")) match {
              case Some(a) => readCompiledJson(a, nestedSym.fullName)
              case None => Some(DefaultClassOptions)
            }
            // type arguments classify in the same context — they may reference the
            // enclosing class's type parameters
            val classifiedArgs = t.typeArgs.map(arg => classifyScala(mirror, arg, fieldName, probe, mixins, typeParams, classSym, converterRegistry, visiting, scan, usage, unknownMode))
            // the runtime's tuple analyzer serves an existential element through an Object
            // delegate — classify it that way (like List[_]) instead of failing the class
            val argKinds =
              if (nestedSym.fullName.toString.startsWith(TupleNamePrefix) && t.typeArgs.exists(isExistentialArg))
                classifiedArgs.zip(t.typeArgs).map {
                  // an existential element classifies as anything (Object delegate, lazy
                  // delegate, …) — the tuple element is resolved through the runtime's
                  // Object converter either way, so map it unconditionally
                  case (_, a) if isExistentialArg(a) => FieldKind.Delegate("java.lang.Object", existential = true)
                  case (k, _) => k
                }
              else classifiedArgs
            // nested shapes extract without the loader — converter defaults do not apply inside them
            nestedOptions.flatMap(extractCase(mirror, nestedSym, nestedSym.fullName, _, probe, mixins, "WARNING", null, converterRegistry, visiting + nestedSym.fullName, scan, usage)) match {
              case Some(s) =>
                if (argKinds.isEmpty) FieldKind.Nested(referenceName(s.binaryName), s)
                else if (argKinds.exists(_.isInstanceOf[FieldKind.Unsupported]))
                  FieldKind.Unsupported(s"type argument of ${sym.fullName} is not supported by the converter generator")
                else if (nestedSym.typeParams.isEmpty)
                  FieldKind.Unsupported(s"nested ${sym.fullName} is not generic but was referenced with type arguments")
                else FieldKind.Nested(referenceName(s.binaryName), s, argKinds)
              case None => FieldKind.Unsupported(s"nested ${sym.fullName} is not an extractable case class")
            }
          }
        } else InlineTable.find(sym.fullName) match {
          case Some(spec) => FieldKind.Inline(spec)
          case None
              if converterRegistry.contains(sym.fullName.toString) ||
                converterRegistry.contains(sym.fullName.toString.replace('$', '.')) =>
            // a type-level @JsonConverter association beats the delegate/probe fallback;
            // an explicit @JsonAttribute(converter) is handled earlier and wins;
            // @CompiledJson structs match before this branch
            val rec = converterRegistry
              .get(sym.fullName.toString)
              .orElse(converterRegistry.get(sym.fullName.toString.replace('$', '.')))
              .get
            FieldKind.Custom(rec.fqcn, renderType(t), defaultValue = rec.defaultValue, form = rec.form, binder = rec.binder)
          case None =>
            // discovered mixins resolve as delegates — their wiring is generated in this
            // same run, so the probe can't validate them. Java enums are recognized
            // natively (EnumAnalyzer is the opt-in Java baseline's, not the probe's);
            // sealed-trait enums resolve through the runtime analyzer (probe-validated);
            // other unrenderable types stay with runtime reflection
            val rc = try mirror.runtimeClass(t) catch { case _: Throwable => null }
            // the probe cannot resolve a class whose converter is still being generated, so a
            // back-reference is recognised structurally here too — lazily, like the case-class one
            if (visiting.contains(sym.fullName)) FieldKind.LazyNested(referenceName(sym.fullName.toString))
            else if (rc != null && mixins.contains(rc)) FieldKind.Delegate(renderType(t))
            else if (rc != null && rc.isEnum) FieldKind.Delegate(renderType(t))
            else if (rc != null && isSealedTraitEnum(mirror, rc) && probeResolvable(probe, mirror, t)) FieldKind.Delegate(renderType(t))
            else if (PrimitiveNames.contains(sym.fullName)) FieldKind.Unsupported(t.toString)
            else if (sym.isAbstract)
              // Java keeps abstract-typed fields (traits, polymorphic bases) as
              // runtime-resolved delegates — the type is preserved verbatim in the emitted
              // code and a converter registered for it resolves at runtime; dropping the
              // field would lose it from the wire contract
              if (unknownMode == "ERROR" || t.typeArgs.exists(a => isOwnTypeParam(a, typeParams, classSym)))
                // the emitted classOf expression cannot carry the class's own type parameter
                FieldKind.Unsupported(t.toString)
              else {
                if (unknownMode == "WARNING")
                  warn(s"converter for ${classSym.fullName}: field '$fieldName: type ${t}' is abstract — generated as a runtime-resolved delegate")
                FieldKind.LazyNested(renderType(t))
              }
            else if (!probeResolvable(probe, mirror, t))
              if (usage == AnnotationUsage.NonJavaOrScala && isLibraryType(sym))
                throw new CodegenErrorException(
                  s"Annotation usage is NON_JAVA_OR_SCALA, but '${t.toString}' (property '$fieldName' of ${classSym.fullName}) has no registered converter — " +
                    "JDK and Scala-library types must bring their own")
              else if (unknownMode == "ERROR")
                FieldKind.Unsupported(s"type ${t.toString} has no registered converter")
              else if (t.typeArgs.exists(a => isOwnTypeParam(a, typeParams, classSym)))
                // the emitted classOf expression cannot carry the class's own type parameter
                FieldKind.Unsupported(s"type ${t.toString} has no registered converter")
              else {
                // Java keeps the field and emits a runtime lookup — a converter may still be
                // registered after generation; lazy so a missing one fails on first use of the
                // field, not on construction. The declared type is preserved verbatim in the
                // lookup (type arguments erase for the classOf, as in Java's delegate)
                if (unknownMode == "WARNING")
                  warn(s"converter for ${classSym.fullName}: field '$fieldName: type ${t}' has no registered converter — generated as a runtime-resolved delegate")
                FieldKind.LazyNested(renderType(t))
              }
            else FieldKind.Delegate(renderType(t))
        }
    }
  }

  /**
   * Shapes reachable as nested delegates, through containers too — the IMPLICIT candidates.
   * Roots included; the caller drops the ones it emits anyway.
   */
  def referencedShapes(shapes: Seq[CaseClassShape]): Seq[CaseClassShape] = {
    val found = scala.collection.mutable.LinkedHashMap.empty[String, CaseClassShape]
    val seen = scala.collection.mutable.Set.empty[String]
    def walkKind(kind: FieldKind): Unit = kind match {
      case FieldKind.Nested(_, s, args) => add(s); args.foreach(walkKind)
      case FieldKind.Option(inner) => walkKind(inner)
      case FieldKind.Collection(el, _) => walkKind(el)
      case FieldKind.Map2(k, v) => walkKind(k); walkKind(v)
      case FieldKind.ArrayOf(el) => walkKind(el)
      case _ =>
    }
    def add(s: CaseClassShape): Unit =
      if (seen.add(s.binaryName)) {
        found(s.binaryName) = s
        s.fields.foreach(f => walkKind(f.kind))
      }
    shapes.foreach(add)
    found.values.toSeq
  }

  private def isAnnotatedModel(sym: ru.Symbol, scan: ScanOptions): Boolean = {
    val anns = try sym.annotations.map(_.toString).toSeq catch { case _: Throwable => Seq.empty[String] }
    anns.exists(a => a.startsWith("com.dslplatform.json.CompiledJson")) ||
      (scan.jackson && anns.exists(_.startsWith("com.fasterxml.jackson.annotation.JsonCreator"))) ||
      (scan.jsonb && anns.exists(_.startsWith("javax.json.bind.annotation.JsonbCreator")))
  }

  private def isLibraryType(sym: ru.Symbol): Boolean = {
    val name = sym.fullName.toString
    name.startsWith("java.") || name.startsWith("scala.")
  }

  /**
   * TypeSupport-style probe: delegate/array types must resolve against a properly
   * configured DslJson. With no probe (unit tests) validation is skipped.
   */
  private def probeResolvable(probe: Option[DslJson[_]], mirror: ru.Mirror, t: ru.Type): Boolean = {
    if (probe.isEmpty) return true
    val p = probe.get
    try {
      // tryFind actually resolves the converter — canSerialize only claims the type is
      // potentially supported (e.g. true for String[], which no converter handles)
      val cls = mirror.runtimeClass(t)
      p.tryFindReader(cls) != null && p.tryFindWriter(cls) != null
    } catch { case _: Throwable => false }
  }
}
