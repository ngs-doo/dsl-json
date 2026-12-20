package com.dslplatform.json.codegen.models

import com.dslplatform.json.{CompiledJson, JsonAttribute}
import com.dslplatform.json.processor.{AttributeInfo, NamingStrategy, PropertyInfo}

/** Custom naming strategy: appends a suffix to every property name. */
class SuffixNaming extends NamingStrategy {
  override def prepareNames(attributes: java.util.Map[String, AttributeInfo]): java.util.Map[String, String] = {
    val result = new java.util.LinkedHashMap[String, String]()
    val it = attributes.entrySet().iterator()
    while (it.hasNext) {
      val e = it.next()
      result.put(e.getKey, e.getKey + "_x")
    }
    result
  }
}

@CompiledJson(onUnknown = CompiledJson.Behavior.FAIL)
case class TUnknownFail(
  a: Int,
  b: String
)

@CompiledJson(objectFormatPolicy = CompiledJson.ObjectFormatPolicy.FULL)
case class TPolicyFull(
  i: Int,
  @JsonAttribute(nullable = true) s: String
)

@CompiledJson(objectFormatPolicy = CompiledJson.ObjectFormatPolicy.MINIMAL)
case class TPolicyMinimal(
  i: Int,
  s: String
)

@CompiledJson(objectFormatPolicy = CompiledJson.ObjectFormatPolicy.NON_NULL)
case class TPolicyNonNull(
  i: Int,
  s: String
)

// EXPLICIT includes only annotated properties — every constructor parameter must be annotated
@CompiledJson(objectFormatPolicy = CompiledJson.ObjectFormatPolicy.EXPLICIT)
case class TExplicitPolicy(
  @JsonAttribute a: Int,
  @JsonAttribute(name = "b_json") b: String
)

// unannotated constructor parameter under EXPLICIT — the generator must skip this class
@CompiledJson(objectFormatPolicy = CompiledJson.ObjectFormatPolicy.EXPLICIT)
case class TExplicitBad(
  @JsonAttribute a: Int,
  b: String
)

// EXPLICIT on a plain class simply drops unannotated properties
@CompiledJson(objectFormatPolicy = CompiledJson.ObjectFormatPolicy.EXPLICIT)
class TExplicitPlain {
  @JsonAttribute(name = "px_json") var px: Int = 0
  var other: String = null
}

@CompiledJson(formats = Array(CompiledJson.Format.ARRAY))
case class TArrayOnly(
  @JsonAttribute(index = 1) second: String,
  @JsonAttribute(index = 0) first: Int
)

// case classes may omit indexes (they fall back to declaration order after the indexed ones)
@CompiledJson(formats = Array(CompiledJson.Format.ARRAY))
case class TArrayNoIndex(
  a: Int,
  b: String
)

// duplicate indexes are invalid for array format — the generator must skip the class
@CompiledJson(formats = Array(CompiledJson.Format.ARRAY))
case class TArrayDupIndex(
  @JsonAttribute(index = 1) a: Int,
  @JsonAttribute(index = 1) b: String
)

// array format on a plain class requires every property to be indexed
@CompiledJson(formats = Array(CompiledJson.Format.ARRAY))
class TArrayPlainNoIndex {
  var a: Int = 0
  var b: String = null
}

@CompiledJson(formats = Array(CompiledJson.Format.ARRAY))
class TArrayPlain {
  @JsonAttribute(index = 1) var second: String = null
  @JsonAttribute(index = 0) var first: Int = 0
}

// delegates inside array values
@CompiledJson(formats = Array(CompiledJson.Format.ARRAY))
case class TArrayDelegates(
  @JsonAttribute(index = 0) items: List[String],
  @JsonAttribute(index = 1) opt: Option[Int]
)

// both formats — OBJECT first, so serialization uses the object format
@CompiledJson(formats = Array(CompiledJson.Format.OBJECT, CompiledJson.Format.ARRAY))
case class TDualObjectFirst(
  a: Int,
  b: String
)

// both formats — ARRAY first; writes the array only when the runtime allows array format
@CompiledJson(formats = Array(CompiledJson.Format.ARRAY, CompiledJson.Format.OBJECT))
case class TDualArrayFirst(
  a: Int,
  b: String
)

@CompiledJson(minified = true)
case class TMinified(
  number: Int,
  name: String,
  nickname: Option[String]
)

@CompiledJson(namingStrategy = classOf[SuffixNaming])
case class TStrategy(
  value: Int,
  label: String
)

/** Naming strategy on the keyed API: keys the result by the PropertyInfo instances given in. */
class PrefixNaming extends NamingStrategy {
  override def prepareNames(properties: java.util.List[PropertyInfo]): java.util.Map[PropertyInfo, String] = {
    val result = new java.util.LinkedHashMap[PropertyInfo, String]()
    val it = properties.iterator()
    while (it.hasNext) {
      val p = it.next()
      if (p.alias() == null) result.put(p, "p_" + p.id())
    }
    result
  }
}

@CompiledJson(namingStrategy = classOf[PrefixNaming])
case class TKeyedNaming(
  value: Int,
  @JsonAttribute(name = "fixed") label: String
)

// String does not implement NamingStrategy — the generator must skip the class
@CompiledJson(namingStrategy = classOf[String])
case class TBadStrategy(
  a: Int
)
