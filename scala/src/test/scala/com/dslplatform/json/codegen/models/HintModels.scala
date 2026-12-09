package com.dslplatform.json.codegen.models

import com.dslplatform.json.CompiledJson

// class-level discriminator: the writer always emits the hint first, the reader consumes it
@CompiledJson(discriminator = "type")
case class THinted(x: Int, s: String)

// name overrides the hint value
@CompiledJson(discriminator = "type", name = "custom")
case class THintedAlias(x: Int)

// a property shadowing the discriminator name excludes the hint
@CompiledJson(discriminator = "kind")
case class THintShadowed(kind: String, x: Int)

// under onUnknown = FAIL the hint is still consumed; wrong values are rejected
@CompiledJson(discriminator = "type", onUnknown = CompiledJson.Behavior.FAIL)
case class THintFail(x: Int)

// hint-only object for a class without properties
@CompiledJson(discriminator = "type")
case class THintEmpty()

// dual format: the hint belongs to the object form only
@CompiledJson(formats = Array(CompiledJson.Format.OBJECT, CompiledJson.Format.ARRAY), discriminator = "type")
case class THintDual(x: Int, y: Int)
