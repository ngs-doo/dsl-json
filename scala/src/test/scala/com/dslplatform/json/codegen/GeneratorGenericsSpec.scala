package com.dslplatform.json.codegen

import org.specs2.mutable.Specification

import scala.reflect.runtime.universe.runtimeMirror

/**
 * Unit coverage for generic case-class codegen: type-parameter capture, classification of
 * TypeParam-touched fields (bare, containers, nested references), the classification
 * rejections, and the emitted ConverterFactory shape — the same text-assertion style the
 * other generator specs use.
 */
class GeneratorGenericsSpec extends Specification {
  private val mirror = runtimeMirror(getClass.getClassLoader)

  private def shapeOf(cls: Class[_]) = ModelShape.extract(mirror, cls)

  private def shapeOfChecked(cls: Class[_]) =
    shapeOf(cls).getOrElse(sys.error(s"expected a shape for ${cls.getName}"))

  private def build(cls: Class[_]): String =
    ScalaCodeGenerator.build(shapeOfChecked(cls), "_X_DslJsonConverter")

  private def stderrOf(block: => Any): String = {
    val buf = new java.io.ByteArrayOutputStream
    Console.withErr(new java.io.PrintStream(buf)) { block }
    new String(buf.toByteArray, "UTF-8")
  }

  private def in(fullName: String): FieldKind = FieldKind.Inline(InlineTable.find(fullName).get)

  private val pkg = "com.dslplatform.json.codegen.models"

  "generic shapes" >> {
    "capture type parameters in declaration order" >> {
      shapeOfChecked(classOf[models.TGenBox[_]]).typeParameters must_=== Seq("T")
      shapeOfChecked(classOf[models.TGenPair[_, _]]).typeParameters must_=== Seq("A", "B")
      // non-generic classes keep an empty list
      shapeOfChecked(classOf[models.TGenWrapper]).typeParameters must beEmpty
      shapeOfChecked(classOf[models.TAll]).typeParameters must beEmpty
    }

    "classify bare type parameters as TypeParam" >> {
      shapeOfChecked(classOf[models.TGenBox[_]]).fields.head.kind must_=== FieldKind.TypeParam(0)
      val pair = shapeOfChecked(classOf[models.TGenPair[_, _]])
      pair.fields.find(_.name == "first").get.kind must_=== FieldKind.TypeParam(0)
      pair.fields.find(_.name == "second").get.kind must_=== FieldKind.TypeParam(1)
      pair.fields.find(_.name == "name").get.kind must_=== in("java.lang.String")
    }

    "classify containers and options of type parameters" >> {
      val page = shapeOfChecked(classOf[models.TGenPage[_]])
      page.fields.find(_.name == "items").get.kind must_===
        FieldKind.Collection(FieldKind.TypeParam(0), "scala.collection.immutable.List")
      val mixed = shapeOfChecked(classOf[models.TGenMixed[_]])
      mixed.fields.find(_.name == "maybe").get.kind must_=== FieldKind.Option(FieldKind.TypeParam(0))
      mixed.fields.find(_.name == "mapping").get.kind must_===
        FieldKind.Map2(in("java.lang.String"), FieldKind.TypeParam(0))
      val nullable = shapeOfChecked(classOf[models.TGenNullable[_]])
      nullable.fields.find(_.name == "items").get.kind must_===
        FieldKind.Collection(FieldKind.TypeParam(0), "scala.collection.immutable.List")
    }

    "classify nested generic references with their type arguments" >> {
      shapeOfChecked(classOf[models.TGenHolder[_]]).fields.head.kind match {
        case FieldKind.Nested(name, _, args) =>
          name must_=== s"$pkg.TGenBox"
          args must_=== Seq(FieldKind.TypeParam(0))
        case other => sys.error(s"expected Nested, got $other")
      }
      shapeOfChecked(classOf[models.TGenWrapper]).fields.head.kind match {
        case FieldKind.Nested(_, _, args) => args must_=== Seq(in("scala.Int"))
        case other => sys.error(s"expected Nested, got $other")
      }
      // the consumer class itself stays non-generic
      shapeOfChecked(classOf[models.TGenConsumer]).typeParameters must beEmpty
    }

    "ignore type parameters on ignored properties" >> {
      // the phantom's ignored T parameter still counts as a class type parameter, and the
      // ctor default for an ignored parameter renders as null
      val phantom = shapeOfChecked(classOf[models.TGenPhantom[_]])
      phantom.typeParameters must_=== Seq("T")
      phantom.fields.map(_.name) must_=== Seq("x")
      phantom.ctorArgs must_=== Seq("x", "null")
    }

    "accepts arrays of type parameters" >> {
      val shape = shapeOfChecked(classOf[models.TGenArray[_]])
      shape.fields.head.kind must_=== FieldKind.ArrayOf(FieldKind.TypeParam(0))
      val src = build(classOf[models.TGenArray[_]])
      // the array delegate resolves per manifest through the runtime array factory —
      // ArrayAnalyzer consumes both the Class and GenericArrayType manifest forms
      src must contain("json.tryFindReader(com.dslplatform.json.runtime.Generics.makeArrayType(actualTypes(0)))")
      // existential rendering: Array[Any] would erase to Object[] and a primitive array
      // element (int[]) fails that checkcast, Array[_] erases to Object
      src must contain("ReadObject[Array[_]]")
      // primitive elements construct reflectively through the erased constructor
      src must contain("private val __primArr: Boolean")
      src must contain("getDeclaredConstructors.find(_.getParameterCount == 1)")
      src must contain(s"new $pkg.TGenArray[Any](arr.asInstanceOf[Array[Any]])")
      src must contain("__arrCtor.newInstance(arr.asInstanceOf[AnyRef])")
    }

    "accepts converters on type parameter properties" >> {
      val shape = shapeOfChecked(classOf[models.TGenConv[_]])
      shape.fields.head.kind must_=== FieldKind.Custom(pkg + ".ReversedString", "Any", erased = true)
      val src = build(classOf[models.TGenConv[_]])
      // read side: the converter's reader result flows into the widened var cast-free
      src must contain(s"${pkg}.ReversedString.JSON_READER.read(reader)")
      // write side: the cast target is inferred from the write parameter via the helper
      src must contain("private def __cast[B](v: Any): B = v.asInstanceOf[B]")
      src must contain(s"${pkg}.ReversedString.JSON_WRITER.write(writer, __cast(instance.value))")
      // typed construction — the widened var conforms to the Any instantiation, no cast
      src must contain(s"new $pkg.TGenConv[Any](value)")
    }

    "accepts generic plain classes" >> {
      val shape = shapeOfChecked(classOf[models.TGenPlain[_]])
      shape.typeParameters must_=== Seq("T")
      shape.isCase must beFalse
      shape.fields.find(_.name == "v").get.kind must_=== FieldKind.TypeParam(0)
      shape.fields.find(_.name == "items").get.kind must_===
        FieldKind.Collection(FieldKind.TypeParam(0), "scala.collection.immutable.List")
    }
  }

  "generic emission" >> {
    "emits a ConverterFactory registered for both directions" >> {
      val src = build(classOf[models.TGenBox[_]])
      src must contain("val factory = new ConverterFactory")
      src must contain("json.registerReaderFactory(factory.asInstanceOf[com.dslplatform.json.DslJson.ConverterFactory[com.dslplatform.json.JsonReader.ReadObject[_]]])")
      src must contain("json.registerWriterFactory(factory.asInstanceOf[com.dslplatform.json.DslJson.ConverterFactory[com.dslplatform.json.JsonWriter.WriteObject[_]]])")
      src must contain("extends com.dslplatform.json.DslJson.ConverterFactory[java.lang.Object]")
      // no direct registrations — the factory serves both directions per manifest
      src must not contain("json.registerReader(")
      src must not contain("json.registerWriter(")
    }

    "matches parameterized and raw manifests with existential class tokens" >> {
      val src = build(classOf[models.TGenBox[_]])
      src must contain("case pt: java.lang.reflect.ParameterizedType =>")
      src must contain(s"if (pt.getRawType == classOf[$pkg.TGenBox[_]])")
      src must contain(s"if (manifest == classOf[$pkg.TGenBox[_]])")
      src must contain("Array[java.lang.reflect.Type](classOf[Object])")
      src must contain("json.tryFindReader(classOf[Object]) != null && json.tryFindWriter(classOf[Object]) != null")
      // unresolved delegates fail construction, and the factory turns that into null
      src must contain("catch { case _: com.dslplatform.json.ConfigurationException => null }")
    }

    "fills one Object argument per type parameter on the raw path" >> {
      build(classOf[models.TGenPair[_, _]]) must contain(
        "Array[java.lang.reflect.Type](classOf[Object], classOf[Object])")
    }

    "types the converter existentially and resolves bare-T delegates from actualTypes" >> {
      val src = build(classOf[models.TGenBox[_]])
      src must contain(s"extends com.dslplatform.json.runtime.FormatConverter[$pkg.TGenBox[_]]")
      src must contain("private val delegateReader0: com.dslplatform.json.JsonReader.ReadObject[Any] = ")
      src must contain("json.tryFindReader(actualTypes(0))")
      src must contain("var value: Any = null")
      src must contain(s"new $pkg.TGenBox[Any](value)")
    }

    "renders widened vars and Any-substituted construction casts" >> {
      val src = build(classOf[models.TGenMixed[_]])
      src must contain("var value: Any = null")
      src must contain("var items: scala.collection.immutable.List[_] = null")
      src must contain("var maybe: Option[_] = None")
      src must contain("var mapping: scala.collection.immutable.Map[String, _] = null")
      src must contain("makeParameterizedType(classOf[scala.collection.immutable.List[_]], actualTypes(0))")
      src must contain("makeParameterizedType(classOf[scala.collection.immutable.Map[_,_]], classOf[String], actualTypes(0))")
      src must contain("items.asInstanceOf[scala.collection.immutable.List[Any]]")
      src must contain("maybe.asInstanceOf[Option[Any]]")
      src must contain("mapping.asInstanceOf[scala.collection.immutable.Map[String, Any]]")
      // bare Any vars need no cast at the call
      src must contain(s"new $pkg.TGenMixed[Any](value, items.asInstanceOf[scala.collection.immutable.List[Any]], maybe.asInstanceOf[Option[Any]], mapping.asInstanceOf[scala.collection.immutable.Map[String, Any]])")
    }

    "resolves ctor defaults once and invokes the forwarder per parse" >> {
      val src = build(classOf[models.TGenPage[_]])
      src must contain(
        s"""private val __def_size: () => Any = { val m = classOf[$pkg.TGenPage[_]].getMethod("apply$$default$$2"); () => m.invoke(null) }""")
      src must contain("var size: Int = __def_size().asInstanceOf[Int]")
      // the lookup is never chained straight into invoke — the value must not be frozen
      src must not contain("""getMethod("apply$default$2").invoke(null)""")
      val defSrc = build(classOf[models.TGenDefault[_]])
      defSrc must contain(
        s"""private val __def_value: () => Any = { val m = classOf[$pkg.TGenDefault[_]].getMethod("apply$$default$$1"); () => m.invoke(null) }""")
      defSrc must contain("var value: Any = __def_value().asInstanceOf[Any]")
      defSrc must contain(s"""private val __def_count: () => Any = { val m = classOf[$pkg.TGenDefault[_]].getMethod("apply$$default$$2"); () => m.invoke(null) }""")
      defSrc must contain("var count: Int = __def_count().asInstanceOf[Int]")
    }

    "emits generic plain classes with Any instantiation and casted setter assignments" >> {
      val src = build(classOf[models.TGenPlain[_]])
      src must contain(s"val inst = new $pkg.TGenPlain[Any]()")
      src must contain(s"extends com.dslplatform.json.runtime.FormatConverter[$pkg.TGenPlain[_]]")
      // bare type param: the delegate reads as Any — no cast
      src must contain("inst.v = delegateReader0.read(reader)")
      // container of T: the existential read is cast to the Any-substituted setter type
      src must contain("inst.items = delegateReader1.read(reader).asInstanceOf[scala.collection.immutable.List[Any]]")
    }

    "instantiates with explicit Any type arguments" >> {
      build(classOf[models.TGenPair[_, _]]) must contain(
        s"new $pkg.TGenPair[Any, Any](first, second, name)")
      build(classOf[models.TGenPhantom[_]]) must contain(
        s"new $pkg.TGenPhantom[Any](x, null)")
    }

    "resolves nested TypeParam delegates through the participant factory" >> {
      val src = build(classOf[models.TGenHolder[_]])
      src must contain(s"makeParameterizedType(classOf[$pkg.TGenBox[_]], actualTypes(0))")
      src must contain(s"private val delegateReader0: com.dslplatform.json.JsonReader.ReadObject[$pkg.TGenBox[_]] = ")
      src must contain(s"var inner: $pkg.TGenBox[_] = null")
      src must contain(s"inner.asInstanceOf[$pkg.TGenBox[Any]]")
    }

    "keeps concrete-argument nested generics on the plain delegate path" >> {
      val src = build(classOf[models.TGenWrapper])
      src must contain(s"makeParameterizedType(classOf[$pkg.TGenBox[_]], classOf[Int])")
      src must contain(s"var concrete: $pkg.TGenBox[Int] = null")
      src must contain(s"new $pkg.TGenWrapper(concrete, other)")
      src must not contain("actualTypes")
      // the consumer is a plain class — direct registration, no factory
      src must contain(s"json.registerReader(classOf[$pkg.TGenWrapper], new TGenWrapperReader(")
    }

    "serves ARRAY-only generics with the array converter directly" >> {
      val src = build(classOf[models.TGenArr[_]])
      src must contain(s"private class TArrayFormatConverter(json: com.dslplatform.json.DslJson[_], actualTypes: Array[java.lang.reflect.Type]) extends com.dslplatform.json.runtime.FormatConverter[$pkg.TGenArr[_]]")
      src must contain("new TArrayFormatConverter(json, actualTypes)")
      // no dispatch — the array converter serves the lookup as-is (no FormatDescription,
      // mirroring the non-generic ARRAY path)
      src must not contain("FormatDescription")
      // per-manifest delegate resolution is shared with the object converter
      src must contain("private val delegateReader0: com.dslplatform.json.JsonReader.ReadObject[")
      src must contain("json.tryFindReader(com.dslplatform.json.runtime.Generics.makeParameterizedType(classOf[scala.collection.immutable.List[_]], actualTypes(0)))")
    }

    "serves dual generics with a per-manifest FormatDescription" >> {
      val src = build(classOf[models.TGenDual[_]])
      // no parameterized delegate in this shape, so Generics is not imported
      // no imports at all — the library types are written out in full
      src must not contain "import "
      src must not contain "Generics"
      src must contain(s"private class TArrayFormatConverter(json: com.dslplatform.json.DslJson[_], actualTypes: Array[java.lang.reflect.Type]) extends com.dslplatform.json.runtime.FormatConverter[$pkg.TGenDual[_]]")
      src must contain("""new com.dslplatform.json.runtime.FormatDescription(manifest, new TObjectFormatConverter(json, actualTypes), new TArrayFormatConverter(json, actualTypes), true, "TGenDual", json)""")
      // the positional body stays name-free; writes go to the primary format
      src must contain("Expecting ',' for other object elements")
    }

    "emits erased-value mixin factories for generic participants" >> {
      val src = ScalaCodeGenerator.build(shapeOfChecked(classOf[models.TGenImpl[_]]), "_X_DslJsonConverter", mixinParticipant = true)
      // the wiring factory builds the converter with Object-filled actual types — the
      // raw-path semantics of a raw-class lookup, gated on an Object converter
      src must contain(s"def mixinObjectFormat(json: com.dslplatform.json.DslJson[_]): com.dslplatform.json.runtime.FormatConverter[$pkg.TGenImpl[_]]")
      src must contain("if (json.tryFindReader(classOf[Object]) != null && json.tryFindWriter(classOf[Object]) != null) {")
      src must contain("try new TObjectFormatConverter(json, Array[java.lang.reflect.Type](classOf[Object]))")
      src must contain("catch { case _: com.dslplatform.json.ConfigurationException => null }")
      // TGenImpl is OBJECT-only — no array factory
      src must not contain("def mixinArrayFormat")
      // non-participant emission carries no wiring factories
      build(classOf[models.TGenImpl[_]]) must not contain("def mixinObjectFormat")
    }
  }
}
