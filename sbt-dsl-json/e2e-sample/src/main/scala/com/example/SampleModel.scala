package com.example

import com.dslplatform.json.CompiledJson

@CompiledJson
case class SampleModel(id: Int, name: String, tags: List[String])
