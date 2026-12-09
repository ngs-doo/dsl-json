package com.dslplatform.json.codegen.models

import com.dslplatform.json.{CompiledJson, JsonAttribute}

/**
 * Generic case class models for the ConverterFactory codegen path. The plain generic
 * models are emitted as factory-based converters; TGenArr (ARRAY-only) and TGenDual
 * (dual format) exercise the array/dual factory paths, TGenImpl (generic mixin
 * participant) exercises the erased-value wiring; the TGenBad* models exercise
 * classification rejections.
 */

@CompiledJson
case class TGenBox[T](value: T)

@CompiledJson
case class TGenPage[T](items: List[T], size: Int = 1)

@CompiledJson
case class TGenPair[A, B](first: A, second: B, name: String)

@CompiledJson
case class TGenMixed[T](value: T, items: List[T], maybe: Option[T], mapping: Map[String, T])

@CompiledJson
case class TGenHolder[T](inner: TGenBox[T])

@CompiledJson
case class TGenWrapper(concrete: TGenBox[Int], other: TGenBox[String])

@CompiledJson
case class TGenDefault[T](@JsonAttribute(nullable = true) value: T = null.asInstanceOf[T], count: Int = 5)

@CompiledJson
case class TGenNonce[T](xs: List[T], nonce: String = java.util.UUID.randomUUID().toString)

@CompiledJson
case class TGenPhantom[T](x: Int, @JsonAttribute(ignore = true) hidden: T)

@CompiledJson
case class TGenConsumer(box: TGenBox[Int], page: TGenPage[String])

@CompiledJson
case class TGenNullable[T](@JsonAttribute(nullable = false) items: List[T], @JsonAttribute(nullable = true) value: T)

// generic plain class — setter-based emission behind the same factory converter
@CompiledJson
class TGenPlain[T] {
  var v: T = null.asInstanceOf[T]
  var n: Int = 0
  var items: List[T] = Nil
}

@CompiledJson
trait TGenMixin

@CompiledJson
case class TGenImpl[T](v: T) extends TGenMixin

@CompiledJson(formats = Array(CompiledJson.Format.ARRAY))
case class TGenArr[T](items: List[T])

// dual format: the factory serves a per-manifest FormatDescription dispatching on '{' / '['
@CompiledJson(formats = Array(CompiledJson.Format.OBJECT, CompiledJson.Format.ARRAY))
case class TGenDual[T](v: T, n: Int)

// array of a type parameter: per-manifest array delegate (Generics.makeArrayType)
@CompiledJson
case class TGenArray[T](arr: Array[T])

// converter on a type parameter: runtime-value semantics — the generation-time-fixed
// converter serves the erased value of any manifest; the write side casts back via __cast
@CompiledJson
case class TGenConv[T](@JsonAttribute(converter = classOf[ReversedString]) value: T)
