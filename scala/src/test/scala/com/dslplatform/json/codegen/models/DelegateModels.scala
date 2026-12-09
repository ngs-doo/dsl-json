package com.dslplatform.json.codegen.models

import com.dslplatform.json.CompiledJson

// java.time.LocalDate is not in the inline table — resolved through the DslJson
// instance (the core registers JavaTimeConverter), so the open Delegate fallback covers it
@CompiledJson
case class TDelegateType(
  when: java.time.LocalDate
)

// no converter anywhere — the probe rejects the class at generation time
@CompiledJson
case class TUnresolvable(
  f: java.io.File
)
