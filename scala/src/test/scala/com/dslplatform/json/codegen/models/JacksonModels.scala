package com.dslplatform.json.codegen.models

import com.dslplatform.json.{CompiledJson, JsonAttribute}
import com.fasterxml.jackson.annotation.{JsonIgnore, JsonProperty}

// Jackson annotations are recognized the way the Java annotation processor recognizes
// them: JsonProperty's value is the wire name, required marks the property mandatory and
// JsonIgnore drops it; @JsonAttribute wins per field (the precedence Java's findNameAlias
// applies)
@CompiledJson
case class TJackson(
  @JsonProperty("renamed") a: Int = 0,
  @JsonIgnore b: String = "",
  @JsonProperty(required = true) c: Int = 5,
  @JsonAttribute(name = "attr") @JsonProperty("jack") d: Int = 0
)

// on plain-class vars the annotations land on the backing field/getter — same recognition
@CompiledJson
class TJacksonPlain {
  @JsonIgnore var skip: String = _
  @JsonProperty("viaJackson") var keep: Int = 0
}

// Java processor's annotatedFactory parity: a @JsonCreator companion method —
// construction goes through the factory (the doubled value proves it ran)
@CompiledJson
case class TFactoryModel(
  @JsonProperty("a") a: Int = 0,
  @JsonProperty("bName") b: String = ""
)

object TFactoryModel {
  @com.fasterxml.jackson.annotation.JsonCreator
  def fromParts(a: Int = 0, @JsonProperty("bName") b: String = ""): TFactoryModel =
    new TFactoryModel(a * 2, b)
}

// creator-only class: no @CompiledJson — discovered through the companion's creator
// method (the Java processor processes creator-annotated classes), factory-constructed
class TCreatorOnlyModel(val v: String)

object TCreatorOnlyModel {
  @com.fasterxml.jackson.annotation.JsonCreator
  def create(v: String = ""): TCreatorOnlyModel = new TCreatorOnlyModel(v)
}
