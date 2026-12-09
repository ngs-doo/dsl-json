package com.dslplatform.json

import org.specs2.mutable.Specification
import com.dslplatform.json.runtime.Settings

/**
 * Reflection null/missing semantics — strict on read, coercion gated on write:
 *  - read: an explicit JSON null for a bare (non-Option) field is a parse error; a missing
 *    property follows the declared constructor default or fails as mandatory. A bare field
 *    whose declared default is null reads missing -> null, but explicit null is still an error.
 *  - write: a null bare field serializes as the type default in always-write mode, but is
 *    omitted under omitNulls/omitDefaults (coercion is gated off so the encoder omits it).
 *  - Option is exempt (None is its null representation); nested types reject null.
 */
class RuntimeNullHandlingTest extends Specification {
  private lazy val dslJson = new DslJson[Any]()
  private lazy val omitNullsDsl = new DslJson[Any](Settings.withRuntime().includeServiceLoader().skipNullValues(true))
  private lazy val omitDefaultsDsl = new DslJson[Any](Settings.withRuntime().includeServiceLoader().skipDefaultValues(true))

  private def decode[T](cls: Class[T], js: String): T =
    dslJson.deserialize(cls, js.getBytes("UTF-8"), js.length)

  private def encode(obj: Any, dsl: DslJson[_] = dslJson): String = {
    val os = new java.io.ByteArrayOutputStream()
    dsl.serialize(obj, os)
    os.toString("UTF-8")
  }

  "BigDecimal" >> {
    "explicit null is a parse error" >> {
      decode(classOf[RcBigDecimal], """{"d":null}""") must throwA[ParsingException].like {
        case e => e.getMessage must contain("Null value found for non-null attribute: 'd'")
      }
    }
    "missing without a declared default stays mandatory" >> {
      decode(classOf[RcBigDecimal], "{}") must throwA[ParsingException].like {
        case e => e.getMessage must contain("Mandatory property (d) not found")
      }
    }
    "declared default wins for missing; explicit null is still an error" >> {
      decode(classOf[RcBigDecimalDefault], "{}").d must_=== BigDecimal(5)
      decode(classOf[RcBigDecimalDefault], """{"d":null}""") must throwA[ParsingException].like {
        case e => e.getMessage must contain("Null value found for non-null attribute: 'd'")
      }
    }
    "null serializes as 0 in always-write mode" >> {
      encode(new RcBigDecimal(null)) must_== """{"d":0}"""
    }
    "null is omitted under omitNulls and omitDefaults" >> {
      encode(new RcBigDecimal(null), omitNullsDsl) must_== "{}"
      encode(new RcBigDecimal(null), omitDefaultsDsl) must_== "{}"
    }
  }

  "a bare field whose declared default is null" >> {
    "missing reads to null (the declared default)" >> {
      decode(classOf[RcBigDecimalNullDefault], "{}").d must beNull
    }
    "explicit null is still an error (strict read does not special-case a null default)" >> {
      decode(classOf[RcBigDecimalNullDefault], """{"d":null}""") must throwA[ParsingException].like {
        case e => e.getMessage must contain("Null value found for non-null attribute: 'd'")
      }
    }
  }

  "List" >> {
    "explicit null is a parse error" >> {
      decode(classOf[RcList], """{"l":null}""") must throwA[ParsingException].like {
        case e => e.getMessage must contain("Null value found for non-null attribute: 'l'")
      }
    }
    "missing without a declared default stays mandatory" >> {
      decode(classOf[RcList], "{}") must throwA[ParsingException].like {
        case e => e.getMessage must contain("Mandatory property (l) not found")
      }
    }
    "values round-trip" >> {
      val l = List(1, 2)
      decode(classOf[RcList], """{"l":[1,2]}""").l must_=== l
    }
    "null serializes as empty in always-write; omitted under omitNulls" >> {
      encode(new RcList(null)) must_== """{"l":[]}"""
      encode(new RcList(null), omitNullsDsl) must_== "{}"
    }
  }

  "String" >> {
    "explicit null is a parse error" >> {
      decode(classOf[RcString], """{"s":null}""") must throwA[ParsingException].like {
        case e => e.getMessage must contain("Null value found for non-null attribute: 's'")
      }
    }
    "missing without a declared default stays mandatory" >> {
      decode(classOf[RcString], "{}") must throwA[ParsingException].like {
        case e => e.getMessage must contain("Mandatory property (s) not found")
      }
    }
    "null serializes as empty in always-write; omitted under omitNulls" >> {
      encode(new RcString(null)) must_== """{"s":""}"""
      encode(new RcString(null), omitNullsDsl) must_== "{}"
    }
    "a non-null field is still written under omitNulls" >> {
      encode(new RcString("x"), omitNullsDsl) must_== """{"s":"x"}"""
    }
  }

  "BigInt, UUID and Map" >> {
    "explicit null is a parse error" >> {
      decode(classOf[RcBigInt], """{"b":null}""") must throwA[ParsingException].like {
        case e => e.getMessage must contain("Null value found for non-null attribute: 'b'")
      }
      decode(classOf[RcUuid], """{"u":null}""") must throwA[ParsingException]
      decode(classOf[RcMap], """{"m":null}""") must throwA[ParsingException]
    }
    "missing without a declared default stays mandatory" >> {
      decode(classOf[RcBigInt], "{}") must throwA[ParsingException].like {
        case e => e.getMessage must contain("Mandatory property (b) not found")
      }
    }
    "serialize nulls as defaults in always-write; omitted under omitNulls" >> {
      encode(new RcBigInt(null)) must_== """{"b":0}"""
      encode(new RcUuid(null)) must_== """{"u":"00000000-0000-0000-0000-000000000000"}"""
      encode(new RcMap(null)) must_== """{"m":{}}"""
      encode(new RcBigInt(null), omitNullsDsl) must_== "{}"
    }
  }

  "strictness preserved where there is no other rule" >> {
    "nested classes reject null" >> {
      decode(classOf[RcNested], """{"inner":null}""") must throwA[ParsingException].like {
        case e => e.getMessage must contain("Null value found for non-null attribute: 'inner'")
      }
    }
    "Int without a declared default stays mandatory" >> {
      decode(classOf[RcInt], "{}") must throwA[ParsingException].like {
        case e => e.getMessage must contain("Mandatory property (i) not found")
      }
    }
    "Option is exempt — null becomes None" >> {
      decode(classOf[RcOption], """{"o":null}""").o must beNone
      encode(new RcOption(None)) must_== """{"o":null}"""
    }
  }

  "plain classes" >> {
    "explicit null is a parse error" >> {
      decode(classOf[PlainNull], """{"d":null,"l":null}""") must throwA[ParsingException].like {
        case e => e.getMessage must contain("Null value found for non-null attribute: 'd'")
      }
    }
    "missing leaves fields as constructed (plain classes have no mandatory rule)" >> {
      val p = decode(classOf[PlainNull], "{}")
      p.d must beNull
      p.l must beNull
    }
    "null serializes as the default in always-write; omitted under omitNulls" >> {
      val js = encode(new PlainNull)
      js must contain("\"d\":0")
      js must contain("\"l\":[]")
      encode(new PlainNull, omitNullsDsl) must_== "{}"
    }
  }

  "other collection types" >> {
    "explicit null is a parse error" >> {
      decode(classOf[RcSet], """{"s":null}""") must throwA[ParsingException]
      decode(classOf[RcVector], """{"v":null}""") must throwA[ParsingException]
      decode(classOf[RcSeq], """{"q":null}""") must throwA[ParsingException]
      decode(classOf[RcBuf], """{"b":null}""") must throwA[ParsingException]
      decode(classOf[RcMutMap], """{"m":null}""") must throwA[ParsingException]
    }
    "missing without a declared default stays mandatory" >> {
      decode(classOf[RcSet], "{}") must throwA[ParsingException].like {
        case e => e.getMessage must contain("Mandatory property (s) not found")
      }
    }
    "null serializes as empty in always-write; omitted under omitNulls" >> {
      encode(new RcSet(null)) must_== """{"s":[]}"""
      encode(new RcVector(null)) must_== """{"v":[]}"""
      encode(new RcSeq(null)) must_== """{"q":[]}"""
      encode(new RcBuf(null)) must_== """{"b":[]}"""
      encode(new RcMutMap(null)) must_== """{"m":{}}"""
      encode(new RcSet(null), omitNullsDsl) must_== "{}"
    }
  }

  // private-ctor case classes fall through to the companion apply factory path
  // (analyzeClassWithFactory), which must follow the same rules
  "factory-registered classes follow the same rules" >> {
    "explicit null is a parse error" >> {
      decode(classOf[RcFactoryFallback], """{"d":null}""") must throwA[ParsingException].like {
        case e => e.getMessage must contain("Null value found for non-null attribute: 'd'")
      }
    }
    "missing without a declared default stays mandatory" >> {
      decode(classOf[RcFactoryFallback], "{}") must throwA[ParsingException].like {
        case e => e.getMessage must contain("Mandatory property (d) not found")
      }
    }
  }
}

case class RcBigDecimal(d: BigDecimal)
case class RcBigDecimalDefault(d: BigDecimal = BigDecimal(5))
case class RcBigDecimalNullDefault(d: BigDecimal = null)
case class RcList(l: List[Int])
case class RcString(s: String)
case class RcBigInt(b: BigInt)
case class RcUuid(u: java.util.UUID)
case class RcMap(m: Map[String, Int])
case class RcNested(inner: RcInner)
case class RcInner(a: Int)
case class RcInt(i: Int)
case class RcOption(o: Option[List[Int]])
case class RcSet(s: Set[Int])
case class RcVector(v: Vector[Int])
case class RcSeq(q: Seq[Int])
case class RcBuf(b: scala.collection.mutable.ArrayBuffer[Int])
case class RcMutMap(m: scala.collection.mutable.Map[String, Int])
case class RcFactoryFallback private (d: BigDecimal)

class PlainNull {
  var d: BigDecimal = _
  var l: List[Int] = _
}
