package com.dslplatform.json.example

import com.dslplatform.json.CompiledJson

@CompiledJson
case class Person(name: String, age: Int, tags: List[String] = Nil)
