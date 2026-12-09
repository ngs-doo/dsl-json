package com.example

import com.dslplatform.json.DslJson

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Verifies the generated converters are the ones in use at runtime: the reader and
 * writer must be the generated ones (naming-convention loading), and the model must
 * round-trip through them.
 */
object E2eMain {
  def main(args: Array[String]): Unit = {
    val json = new DslJson[Any](new DslJson.Settings[Any]().includeServiceLoader())
    val reader = json.tryFindReader(classOf[SampleModel])
    require(reader != null, "no reader registered for SampleModel")
    require(reader.getClass.getSimpleName == "SampleModelReader",
      s"expected the generated reader, got ${reader.getClass.getName}")
    val writer = json.tryFindWriter(classOf[SampleModel])
    require(writer != null && writer.getClass.getSimpleName == "SampleModelWriter",
      s"expected the generated writer, got ${if (writer == null) "null" else writer.getClass.getName}")

    val model = SampleModel(1, "e2e", List("a", "b"))
    val os = new ByteArrayOutputStream()
    json.serialize(model, os)
    val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
    require(js == """{"id":1,"name":"e2e","tags":["a","b"]}""", s"unexpected wire form: $js")
    val back = json.deserialize(classOf[SampleModel], os.toByteArray(), os.size())
    require(back == model, s"round-trip mismatch: $back")

    println("[e2e] OK — generated converters in use: " + reader.getClass.getName)
  }
}
