package com.dslplatform.json.codegen.models

import com.dslplatform.json.CompiledJson

// Builder pattern (Java's BuilderInfo parity): construction goes through the companion
// factory, fluent property methods and build() — the doubling in x() proves the builder
// ran. The model's ctor is private: codegen must not need it.
@CompiledJson
class TScalaBuilder private (val x: Int, val s: String)

object TScalaBuilder {
  class Builder {
    private var _x: Int = 0
    private var _s: String = _
    def x(v: Int): Builder = { _x = v * 2; this }
    def s(v: String): Builder = { _s = v; this }
    def build(): TScalaBuilder = new TScalaBuilder(_x, _s)
  }
  def builder(): Builder = new Builder
}

// builder property without a fluent builder method — warn-and-skip (an annotated class
// with the same shape is a hard error; see GeneratorDiagnosticsSpec's in-process models)
class TBuilderMissingMethod {
  var a: Int = 0
  var b: Int = 0
}

object TBuilderMissingMethod {
  class Builder {
    private var _a: Int = 0
    def a(v: Int): Builder = { _a = v; this }
    def build(): TBuilderMissingMethod = new TBuilderMissingMethod
  }
  def builder(): Builder = new Builder
}

// fluent method with the wrong return type — Java's "Skipping over method" warning,
// then the property is missing → warn-and-skip
class TBuilderWrongReturn {
  var a: Int = 0
}

object TBuilderWrongReturn {
  class Builder {
    def a(v: Int): String = v.toString
    def build(): TBuilderWrongReturn = new TBuilderWrongReturn
  }
  def builder(): Builder = new Builder
}

// builder model with an ignore-annotated internal getter — the revenj aggregate pattern:
// trait-internal pseudo-properties (deepCopy, getDependencies, …) marked @JsonIgnore
// (or @JsonAttribute(ignore = true)) are not JSON properties and must not require a
// fluent builder method; unannotated getters still reject (TBuilderMissingMethod)
@CompiledJson
class TBuilderIgnored {
  var a: Int = 0

  @com.fasterxml.jackson.annotation.JsonIgnore
  def internalState: String = "x"
}

object TBuilderIgnored {
  class Builder {
    private var _a: Int = 0
    def a(v: Int): Builder = { _a = v; this }
    def build(): TBuilderIgnored = new TBuilderIgnored
  }
  def builder(): Builder = new Builder
}

// creator precedence (Java's StructInfo.usesBuilder: "builder can be invalid, so
// execute it only when other methods are not available") — an explicit @JsonCreator
// IS the JSON contract; the incidental builder() companion method must not hijack
// the class. The primary ctor is private and bare-param-carrying — irrelevant here
// because construction goes through the creator ctor.
@CompiledJson
class TBuilderCreatorCtor private (val a: Int) {
  var b: String = _

  @com.fasterxml.jackson.annotation.JsonCreator
  private[models] def this(a: Int, b: String) = this(a)
}

object TBuilderCreatorCtor {
  def builder(): Builder = new Builder
  class Builder {
    private var _a: Int = 0
    def a(v: Int): Builder = { _a = v; this }
    def build(): TBuilderCreatorCtor = new TBuilderCreatorCtor(_a)
  }
}

// the creator ctor is what generated code calls — a bare private one cannot be
// referenced from emitted code: warn-and-skip (NOT annotated here — with
// @CompiledJson the same shape is a hard error instead)
class TCreatorPrivateCtor(val a: Int) {
  var s: String = _

  @com.fasterxml.jackson.annotation.JsonCreator
  private def this(a: Int, s: String) = this(a)
}

// Case A builder discovery (Java's processAnnotation): the build method carries the
// annotation itself — no factory method exists, so the emitted construction is
// `new Builder()` (hence the no-arg builder ctor). build() must round the property
// through, or the round-trip loses it
@CompiledJson
class TBuilderAnnotatedBuild private (val x: Int) {
  var s: String = _
}

object TBuilderAnnotatedBuild {
  class Builder {
    private var _x: Int = 0
    private var _s: String = _
    def x(v: Int): Builder = { _x = v; this }
    def s(v: String): Builder = { _s = v; this }
    @com.fasterxml.jackson.annotation.JsonCreator
    def build(): TBuilderAnnotatedBuild = { val m = new TBuilderAnnotatedBuild(_x); m.s = _s; m }
  }
}
