package com.dslplatform.json.codegen.models


import com.dslplatform.json.{CompiledJson, JsonAttribute}

@CompiledJson
case class TInner(a: Int)

@CompiledJson
case class TAll(
  i: Int,
  l: Long,
  d: Double,
  b: Boolean,
  s: String,
  o: Option[String],
  oi: Option[Int],
  n: TInner
)

// Either is unsupported by both generator and runtime — used for field-omission/diagnostics tests
@CompiledJson
case class TUnsupported(x: Either[Int, String])

// a concrete class whose converter the generator cannot prove — pins the lazy runtime
// delegate generation for probe-unresolvable field types
class TUnknownTarget {
  var x: Int = 0
}

@CompiledJson
case class THolderUnknown(u: TUnknownTarget)

// factory parameter with neither a matching property nor a default — the emitted call
// cannot supply it, so the class must fall back to runtime reflection
@CompiledJson
case class TFactoryGap(a: String = "x")

object TFactoryGap {
  @com.fasterxml.jackson.annotation.JsonCreator
  def make(a: String = "x", cfg: TUnknownTarget): TFactoryGap = new TFactoryGap(a)
}

// an abstract (trait) field type has no converter at generation time — Java keeps it as a
// runtime-resolved delegate preserving the declared type instead of dropping the field
trait TAbstractValue

@CompiledJson
case class THoldsAbstract(v: TAbstractValue)

// a parameterized type with no registered converter keeps its full type in the delegate
@CompiledJson
case class THoldsEither(e: scala.Either[Int, String])

@CompiledJson
case class TColl(
  @JsonAttribute(nullable = true) l: List[String],
  @JsonAttribute(nullable = true) ln: List[TInner],
  @JsonAttribute(nullable = true) v: Vector[Int],
  @JsonAttribute(nullable = true) s: Set[String],
  @JsonAttribute(nullable = true) m: Map[String, Int],
  @JsonAttribute(nullable = true) ab: scala.collection.mutable.ArrayBuffer[String],
  @JsonAttribute(nullable = true) lo: List[Option[String]],
  @JsonAttribute(nullable = true) arr: Array[String]
)

// Existential type arguments classify as Object elements: the converter is generated
// and registered only when a List[Object] delegate resolves at runtime
// (Settings.withRuntime); under bare settings it stays gated
@CompiledJson
case class TWilder(
  @JsonAttribute(nullable = true) xs: List[_]
)

// List[Any] is indistinguishable from List[_] (same symbol) — same treatment
@CompiledJson
case class TWilderAny(
  @JsonAttribute(nullable = true) xs: List[Any]
)

// a bounded wildcard surfaces as its bound (List[Number]) — unsupported, so the
// whole model stays gated (unlike the Java processor's graceful error)
@CompiledJson
case class TWilderBounded(
  @JsonAttribute(nullable = true) xs: List[_ <: Number]
)

// existential arguments of Map and Array classify like the collection ones
@CompiledJson
case class TWilderOther(
  @JsonAttribute(nullable = true) m: Map[_, _],
  @JsonAttribute(nullable = true) arr: Array[_]
)

@CompiledJson
case class TAttr(
  @JsonAttribute(name = "custom_name") a: Int,
  @JsonAttribute(name = "b2", alternativeNames = Array("b_alt1", "b_alt2")) b: String
)

// n3307663 and n519524 collide under FNV-1a-32 (same hash value); the generator must emit
// a single case label for them with exact-name verification selecting the property
@CompiledJson
case class TCollideNames(n3307663: Int, n519524: String)

// fullMatch: the colliding n519524 stays unknown instead of binding here. Optional, so a
// skipped collision leaves the default in place
@CompiledJson
case class TFullMatchOff(@JsonAttribute(hashMatch = false) n3307663: Int = 7)

// control: without the option the hash alone decides — the colliding name binds to this
// the default (no fullMatch): the hash alone decides — the documented trade-off
@CompiledJson
case class TFullMatchOn(n3307663: Int = 7)

// exact match on a FAIL-on-unknown class: the colliding name is rejected, not skipped
@CompiledJson(onUnknown = CompiledJson.Behavior.FAIL)
case class TFullMatchOffFail(@JsonAttribute(hashMatch = false) n3307663: Int = 7)

@CompiledJson
class TPlain {
  var x: Int = 0
  var s: String = null
  var o: Option[Int] = None
}

// plain class with constructor parameters — val parameters are ctor-bound properties
// (read into the constructor, written through the getter); body vars stay setter-bound
@CompiledJson
class TPlainCtor(val n: Int, val s: String) {
  var x: Double = 0.0
}

// a bare ctor parameter (no getter) can never receive a value — the class is skipped
@CompiledJson
class TPlainBareCtor(n: Int) {
  var x: Int = 0
}

// plain class with a reachable package-private setter: private[models] — generated code
// is emitted in the model's package and Scala allows private[pkg] access from the
// package and its subpackages, so the member is callable and the property extracted
@CompiledJson
class TReachablePrivate {
  private var _r: String = _
  def r: String = _r
  private[models] def r_=(x: String): Unit = { _r = x }
}

// private setter on a NON-annotated class: unreachable from generated code —
// warn-and-skip (a @CompiledJson class with the same shape fails generation outright;
// the error path is tested via in-process compilation in GeneratorUnitSpec so the
// failing model never lands in the shared test classes)
class TBlockedSetterUnannotated {
  private var _v: String = _
  def v: String = _v
  private def v_=(x: String): Unit = { _v = x }
}

// plain class with a @JsonCreator auxiliary constructor (selectedConstructor parity):
// construction goes through the creator — the doubled value proves it ran — and the
// creator's parameters match properties BY NAME
@CompiledJson
class TCtorCreator {
  var a: Int = 0
  var b: String = ""
  @com.fasterxml.jackson.annotation.JsonCreator
  def this(a: Int, b: String) {
    this()
    this.a = a * 2
    this.b = b
  }
}

// wire name on a ctor-bound val parameter — such annotations land on the PARAMETER
// symbol, which extractPlain includes for ctor-bound properties
@CompiledJson
class TCtorWireName(@com.fasterxml.jackson.annotation.JsonProperty("x") val y: Int)

// a case class with @JsonCreator on its constructor needs no special path — the primary
// constructor is already the construction path and the wire name comes from the parameter
// annotation (works out of the box with @CompiledJson)
@CompiledJson
case class TCjcCtor @com.fasterxml.jackson.annotation.JsonCreator() (@com.fasterxml.jackson.annotation.JsonProperty("renamed") a: Int = 0)

// recursive shapes: a back-reference is a lazy delegate, never a nested extraction — that
// recursion overflowed the stack on revenj aggregates
@CompiledJson
case class TRecursiveNode(value: Int = 0, next: Option[TRecursiveNode] = None)

@CompiledJson
case class TMutualA(b: Option[TMutualB] = None)

@CompiledJson
case class TMutualB(a: Option[TMutualA] = None)

// generic recursion: the lazy delegate resolves per manifest through actualTypes
@CompiledJson
case class TRecursiveGen[T](value: Option[T] = None, next: Option[TRecursiveGen[T]] = None)

// recursion alongside an ordinary delegate: the reader takes json (it resolves the lazy one)
// AND the configure-time delegates — both argument lists have to line up
@CompiledJson
case class TRecursiveWithDelegate(
  amount: Option[BigDecimal] = None,
  children: Seq[TRecursiveWithDelegate] = Nil
)

// recursion with both formats: the FormatConverter classes carry the lazy delegates too
@CompiledJson(formats = Array(CompiledJson.Format.OBJECT, CompiledJson.Format.ARRAY))
case class TRecursiveDual(
  @JsonAttribute(index = 0) value: Int = 0,
  @JsonAttribute(index = 1) next: Option[TRecursiveDual] = None)

// a property whose name is a Scala keyword — revenj maps `type` and the model source
// declares it backticked; the generated code must escape the identifier everywhere
// (locals, assignments, member selections, named arguments) — the Instafin compile
// found exactly this on AccountInfo/ProductSearchResultVM/SearchResultVM
@CompiledJson
case class TKeywordField(`type`: String = "", value: Int = 0)

// recursion through a plain class: the probe cannot resolve a class still being generated, so
// the cycle is recognised structurally here too
@CompiledJson
class TPlainRecursive {
  var v: Int = 0
  // nullable: a linked list's tail is null, and a bare field would fail the write
  @JsonAttribute(nullable = true) var next: TPlainRecursive = _
}

// referenced but unannotated: emitted under AnnotationUsage.Implicit, served by the runtime
// analyzers otherwise — its shape is extracted either way, for delegate typing
case class TReferencedPlain(a: Int)

case class TReferencedList(items: List[TReferencedPlain])

@CompiledJson
case class TRefHolder(r: TReferencedPlain, list: List[TReferencedPlain])

// Iterator[T] — revenj's Streaming<T>: the runtime decodes elements on demand (IteratorDecoder)
// and the generator delegates to it like any other collection
@CompiledJson
case class TIteratorField(
  items: Iterator[Int] = Nil.iterator,
  names: Option[Iterator[String]] = None
)

// scala.TupleN is a case class, so a tuple field is a nested delegate resolving to the runtime's
// ScalaTupleAnalyzer — ARRAY wire format, byte-identical to runtime analysis
@CompiledJson
case class TTupleField(
  p: (Int, String),
  t3: (Int, String, Boolean),
  nested: (Option[Int], List[String]),
  opt: Option[(Int, String)]
)

// an existential tuple element: gated on an Object converter, as List[_] is
@CompiledJson
case class TTupleAny(p: (Any, Int))
