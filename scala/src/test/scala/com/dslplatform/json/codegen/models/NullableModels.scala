package com.dslplatform.json.codegen.models

import com.dslplatform.json.{CompiledJson, JsonAttribute}

@CompiledJson
case class TNullableCoercion(
  @JsonAttribute(nullable = false) s: String,
  @JsonAttribute(nullable = false) d: scala.BigDecimal,
  @JsonAttribute(nullable = false) bi: scala.BigInt,
  @JsonAttribute(nullable = false) u: java.util.UUID,
  @JsonAttribute(nullable = false) ai: Array[Int],
  n: String
)

@CompiledJson
case class TNullableExplicit(
  @JsonAttribute(nullable = true) s: String
)

// collections coerce null to empty just like BigDecimal coerces to 0
@CompiledJson
case class TNullableNoDefault(
  @JsonAttribute(nullable = false) xs: List[String],
  a: Int
)

// unset fields are strict — a JSON null for a bare field is a parsing error,
// and a null field value fails serialization when it would reach the wire
@CompiledJson
case class TBareStrict(
  s: String,
  n: TInner,
  l: List[Int]
)

// nullable = false on a type without a default (nested class) — behaves as unset (strict)
@CompiledJson
case class TNullableNested(
  @JsonAttribute(nullable = false) inner: TInner
)

// nullable = false on primitives and Option — exempt (can't be null / null-exempt by design)
@CompiledJson
case class TNullableExempt(
  @JsonAttribute(nullable = false) i: Int,
  @JsonAttribute(nullable = false) o: Option[String]
)

// nullable = true on a generated nested class: its reader rejects JSON null, so the delegate
// call needs a guard
@CompiledJson
case class TNullableNestedRef(
  @JsonAttribute(nullable = true) inner: TInner = null
)
