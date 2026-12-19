package com.dslplatform.json.codegen.models

import com.dslplatform.json.{CompiledJson, JsonAttribute}

// mixin wiring: annotated trait + implementations; consumers hold the abstract type
@CompiledJson
trait TShape

@CompiledJson
case class TCircle(radius: Int) extends TShape

@CompiledJson
case class TColor(r: Int, g: Int, b: Int)

// participant with a nested-class delegate — its mixin factory resolves delegates too
@CompiledJson
case class TPoint(color: TColor, x: Int) extends TShape

// dual-format participant exercises both factories in the wiring
@CompiledJson(formats = Array(CompiledJson.Format.OBJECT, CompiledJson.Format.ARRAY))
case class TRect(w: Int, h: Int) extends TShape

@CompiledJson
case class TDrawing(name: String, shape: TShape)

// nested participants: nesting inside an object has a stable path reference — wired
@CompiledJson
trait TNestedMixin

object TNestedHolder {
  @CompiledJson
  case class TObjNested(a: Int) extends TNestedMixin
}

// an inner class (nested inside a class) cannot be referenced by generated code —
// skipped with a warning, the trait wires the object-nested participant only
class TClassHolder {
  @CompiledJson
  case class TClassInner(x: Int) extends TNestedMixin
}

// abstract hierarchy: implementations match transitively (TDog joins both wirings)
@CompiledJson
abstract class TAnimal(val name: String) extends TShape

@CompiledJson
case class TDog(override val name: String, bark: Int) extends TAnimal(name)

@CompiledJson
case class TZoo(animal: TAnimal)

// control: unannotated trait gets no wiring; its annotated subtype keeps a plain converter
trait TLooseTrait

@CompiledJson
case class TLooseImpl(x: Int) extends TLooseTrait

// deserializeAs: write-only mixin wiring — no $type on either side, the trait reads as the target
@CompiledJson(deserializeAs = classOf[TAliasDefault])
trait TAlias

@CompiledJson
case class TAliasDefault(y: Int) extends TAlias

@CompiledJson
case class TAliasCustom(y: Int) extends TAlias

@CompiledJson
case class THolder(name: String, i: TAlias)

// discriminator + name aliases: custom $type property name and per-implementation values
@CompiledJson(discriminator = "kind")
trait TKind

@CompiledJson(name = "circle")
case class TKindCircle(radius: Int) extends TKind

@CompiledJson(name = "rect")
case class TKindRect(w: Int, h: Int) extends TKind

@CompiledJson
case class TKindHolder(name: String, k: TKind)

// typeSignature = EXCLUDE: write-only mixin — serializes without $type, never deserializes
@CompiledJson(typeSignature = CompiledJson.TypeSignature.EXCLUDE)
trait TOut

@CompiledJson
case class TOutImpl(x: Int) extends TOut

@CompiledJson
case class TOutHolder(label: String, item: TOut)

// case object participants: singletons — MODULE$ identity; the wire form is {} plus the $type entry
@CompiledJson
trait TCoin

@CompiledJson
case object TCents extends TCoin

@CompiledJson(name = "penny")
case object TPenny extends TCoin

@CompiledJson
case class TPurse(label: String, coin: TCoin)

// a standalone case object (no mixin): direct round-trip through its own converter
@CompiledJson
case object TToken

// ARRAY format on a case object is rejected (OBJECT only)
@CompiledJson(formats = Array(CompiledJson.Format.ARRAY))
case object TTokenArr

// special characters in property names, escaped into the literal and into the JSON output
@CompiledJson
case class TSpecialNames(
  @JsonAttribute(name = "q\"uote") q: Int = 0,
  @JsonAttribute(name = "back\\slash", alternativeNames = Array("alt\"na\"me")) alt: String = ""
)
