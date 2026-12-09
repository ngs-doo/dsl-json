package com.dslplatform.json

import java.io.ByteArrayOutputStream

import org.specs2.ScalaCheck
import org.specs2.mutable.Specification

class ScalaEnumTest extends Specification with ScalaCheck {

  private lazy val settings = runtime.Settings.basicSetup[Any]().`with`(new ConfigureScala)
  private lazy implicit val dslJson = new DslJson[Any](settings)
  // bare settings — only what the service-loaded ConfigureScala contributes
  private lazy val bareJson = new DslJson[Any](new DslJson.Settings[Any]().includeServiceLoader(getClass.getClassLoader))

  "encoding" >> {
    "example e1" >> {
      val os = new ByteArrayOutputStream()
      dslJson.encode(Seq[Status](Status.ACTIVE, Status.INACTIVE), os)
      os.toString("UTF-8") === "[\"ACTIVE\",\"INACTIVE\"]"
    }
    "example e2" >> {
      val os = new ByteArrayOutputStream()
      dslJson.encode(Seq(Status.ACTIVE, Status.INACTIVE), os)
      os.toString("UTF-8") === "[\"ACTIVE\",\"INACTIVE\"]"
    }
    "example e3" >> {
      val os = new ByteArrayOutputStream()
      dslJson.encode(Array(Status.ACTIVE, Status.INACTIVE), os)
      os.toString("UTF-8") === "[\"ACTIVE\",\"INACTIVE\"]"
    }
  }
  "decoding" >> {
    "example d1" >> {
      val input = "[\"ACTIVE\",\"INACTIVE\"]".getBytes("UTF-8")
      val res = dslJson.decode[Seq[Status]](input)
      res.toIndexedSeq === IndexedSeq(Status.ACTIVE, Status.INACTIVE)
    }
    "example d2" >> {
      val input = "[\"ACTIVE\",\"INACTIVE\"]".getBytes("UTF-8")
      val res = dslJson.decode[Array[Status]](input)
      res.toIndexedSeq === IndexedSeq(Status.ACTIVE, Status.INACTIVE)
    }
  }

  "java enums" >> {
    "are not resolved under bare settings — the Java baseline is opt-in" >> {
      bareJson.tryFindReader(classOf[java.time.DayOfWeek]) must beNull
    }
    "resolve by name once the baseline is composed (basicSetup includes EnumAnalyzer)" >> {
      val os = new ByteArrayOutputStream()
      dslJson.serialize(java.time.DayOfWeek.MONDAY, os)
      os.toString("UTF-8") === "\"MONDAY\""
      val bytes = "\"SUNDAY\"".getBytes("UTF-8")
      dslJson.deserialize(classOf[java.time.DayOfWeek], bytes, bytes.length) === java.time.DayOfWeek.SUNDAY
    }
    "reject unknown names like the Java runtime does" >> {
      val bytes = "\"NOPE\"".getBytes("UTF-8")
      dslJson.deserialize(classOf[java.time.DayOfWeek], bytes, bytes.length) must throwA[IllegalArgumentException]
    }
  }

  "sealed-trait enums" >> {
    "are part of the Scala config and resolve even under bare settings" >> {
      (bareJson.tryFindReader(classOf[Status]) != null) must beTrue
    }
  }
}

sealed trait Status

object Status {

  case object ACTIVE extends Status

  case object INACTIVE extends Status
}