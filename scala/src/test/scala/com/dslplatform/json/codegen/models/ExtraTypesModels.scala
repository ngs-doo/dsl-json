package com.dslplatform.json.codegen.models

import com.dslplatform.json.{CompiledJson, JsonAttribute}

@CompiledJson
case class TExtraScalars(
  f: Float,
  s: Short,
  b: Byte
)

@CompiledJson
case class TExtraDecimal(
  @JsonAttribute(nullable = true) d: scala.BigDecimal,
  @JsonAttribute(nullable = true) bi: scala.BigInt,
  @JsonAttribute(nullable = true) u: java.util.UUID
)

@CompiledJson
case class TExtraArrays(
  @JsonAttribute(nullable = true) ai: Array[Int],
  @JsonAttribute(nullable = true) al: Array[Long],
  @JsonAttribute(nullable = true) ad: Array[Double],
  @JsonAttribute(nullable = true) af: Array[Float],
  @JsonAttribute(nullable = true) ash: Array[Short],
  @JsonAttribute(nullable = true) ab: Array[Byte],
  @JsonAttribute(nullable = true) abo: Array[Boolean],
  optArr: Option[Array[Int]],
  @JsonAttribute(nullable = true) lf: List[Float]
)

// String arrays resolve through the library's ArrayAnalyzer (registered by ConfigureScala)
@CompiledJson
case class TArrayString(
  xs: Array[String]
)

// char scalars have no converter — the generator must skip the class
@CompiledJson
case class TCharField(
  c: Char
)
