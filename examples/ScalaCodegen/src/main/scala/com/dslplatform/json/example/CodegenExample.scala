package com.dslplatform.json.example

import com.dslplatform.json.DslJson

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.nio.charset.StandardCharsets

//run with: sbt dslJsonGenerate compile run
object CodegenExample extends App {
  implicit val dslJson: DslJson[Any] = new DslJson[Any]()

  val person = Person("username1", 55, List("scala", "codegen"))

  val os = new ByteArrayOutputStream()
  dslJson.encode(person, os)
  println(new String(os.toByteArray, StandardCharsets.UTF_8))

  val decoded = dslJson.decode[Person](new ByteArrayInputStream(os.toByteArray))
  println(decoded)
  require(decoded == person, s"round-trip mismatch: $decoded")
}
