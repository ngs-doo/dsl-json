package com.dslplatform.json.codegen.models

import com.dslplatform.json.CompiledJson

// sealed-trait enums (the Scala enum pattern) — served by the runtime ScalaEnumAsTraitAnalyzer;
// the annotated variant proves mixin exclusion keeps codegen working for them
sealed trait TStatus

object TStatus {
  case object ACTIVE extends TStatus
  case object INACTIVE extends TStatus
}

@CompiledJson
sealed trait TNamedStatus

object TNamedStatus {
  case object OK extends TNamedStatus
  case object FAILED extends TNamedStatus
}

@CompiledJson
case class TEnumHolder(label: String, day: java.time.DayOfWeek, status: TStatus, named: TNamedStatus)
