package com.dslplatform.json.codegen.models

import com.dslplatform.json.{CompiledJson, JsonAttribute}
import com.fasterxml.jackson.annotation.JacksonInject

/**
 * Diagnostics matrix — one model per warn-and-skip diagnostic message. Models that
 * FAIL generation (hard errors) must never live here: a failing @CompiledJson class
 * aborts the whole run by design — those are covered via in-process compilation in
 * GeneratorUnitSpec / GeneratorDiagnosticsSpec instead.
 */

// duplicate format in @CompiledJson(formats = ...)
@CompiledJson(formats = Array(CompiledJson.Format.ARRAY, CompiledJson.Format.ARRAY))
class TDuplicateFormat {
  var a: Int = 0
}

// @JacksonInject on a case-class ctor parameter — the converter cannot supply it
@CompiledJson
case class TInjectParam(@JacksonInject svc: String, a: Int = 0)

// @JacksonInject on a plain-class ctor parameter — same rejection. NOT annotated:
// with @CompiledJson the same shape is a hard error instead (severity split).
class TInjectPlain(@JacksonInject val svc: String)

// generic plain class with ctor params — the Any-instantiated path does not fit them
@CompiledJson
class TGenPlainCtor[T](val n: Int) {
  var x: Int = 0
}

// Array[T] on a generic plain class — setter assignment has no reflective-array path
@CompiledJson
class TGenPlainArr[T] {
  var arr: Array[T] = _
}

// FULL policy: includeToMinimal=ALWAYS on a property has no effect (informational)
@CompiledJson(objectFormatPolicy = CompiledJson.ObjectFormatPolicy.FULL)
case class TFullPolicy(@JsonAttribute(includeToMinimal = JsonAttribute.IncludePolicy.ALWAYS) a: Int = 0)

// class-level options that only apply to mixins are ignored — extraction continues
@CompiledJson(deserializeAs = classOf[TDeserTarget])
case class TDeserializeAsIgnored(a: Int = 0)

@CompiledJson
class TDeserTarget {
  var a: Int = 0
}

@CompiledJson(typeSignature = CompiledJson.TypeSignature.EXCLUDE)
case class TExcludeIgnored(a: Int = 0)

// unknown-type field (Either — unsupported by both generator and runtime): the default
// mode skips the class; --unknown=ALLOW generates without the field; --unknown=ERROR
// fails generation (GeneratorUnitSpec pins all three; GeneratorDiagnosticsSpec runs
// the ERROR path through Main)
@CompiledJson
case class TPartialUnknown(good: String = "g", bad: Either[Int, String] = Right("1"))
