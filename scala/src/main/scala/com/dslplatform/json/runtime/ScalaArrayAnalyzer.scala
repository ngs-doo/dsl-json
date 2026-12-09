package com.dslplatform.json
package runtime

import java.lang.reflect.{GenericArrayType, ParameterizedType, Type}

/** Strict reference-array support for the Scala configuration: a JSON null is a parse
 *  error — a bare non-Option type is never null, top level included. The library's
 *  ArrayAnalyzer keeps its lenient default for Java callers. Primitive arrays are
 *  declined here (the core NumberConverter path serves them). */
object ScalaArrayAnalyzer {
  val Reader: DslJson.ConverterFactory[JsonReader.ReadObject[_]] = (manifest: Type, dslJson: DslJson[_]) => {
    val component: Type = manifest match {
      case cl: Class[_] if cl.isArray => cl.getComponentType
      case gat: GenericArrayType => gat.getGenericComponentType
      case _ => null
    }
    val raw: Class[_] = component match {
      case c: Class[_] => c
      case pt: ParameterizedType => pt.getRawType.asInstanceOf[Class[_]]
      case _ => null
    }
    if (raw == null || raw.isPrimitive) null
    else
      Option(dslJson.tryFindReader(component)) match {
        case Some(elementReader) =>
          // an unresolvable element leaves the type gated (Array[Object] without
          // Settings.withRuntime), mirroring the library's analyzer; the empty instance
          // carries the real component type so decoded arrays are castable by callers
          val inner = new ArrayDecoder[AnyRef](
            java.lang.reflect.Array.newInstance(raw, 0).asInstanceOf[Array[AnyRef]],
            elementReader.asInstanceOf[JsonReader.ReadObject[AnyRef]])
          val decoder = new ScalaArrayDecoder(inner)
          dslJson.registerReader(manifest, decoder)
          decoder
        case None => null
      }
  }
}

/** The library decoder minus the lenient null: a JSON null is a parse error here,
 *  matching the Scala collection/map decoders and the bare-type contract. */
final class ScalaArrayDecoder(inner: JsonReader.ReadObject[Array[AnyRef]])
    extends JsonReader.ReadObject[Array[AnyRef]] {

  override def read(reader: JsonReader[_]): Array[AnyRef] = {
    if (reader.wasNull()) throw reader.newParseError("Expecting '[' for array start")
    inner.read(reader)
  }
}
