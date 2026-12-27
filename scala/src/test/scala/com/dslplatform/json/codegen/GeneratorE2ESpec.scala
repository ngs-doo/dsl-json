package com.dslplatform.json.codegen

import java.io.File
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Files

import com.dslplatform.json.{ConfigurationException, DslJson, DslJsonScala, JsonReader, ParsingException}
import com.dslplatform.json.runtime.{EnumAnalyzer, Generics}
import org.specs2.mutable.Specification

import scala.tools.nsc.{Global, Settings}

/**
 * End-to-end: generate converters from the compiled test models, compile the emitted
 * sources in-process, load them through an isolated classloader and round-trip through
 * DslJson — asserting the generated converters (not runtime reflection) are in use.
 */
class GeneratorE2ESpec extends Specification {
  private def testClassesDir: File =
    new File(classOf[models.TAll].getProtectionDomain.getCodeSource.getLocation.toURI)

  /**
   * The shared models exercise the external-annotation paths (Jackson wire names, ignores and
   * creators) — every family defaults to OFF (runtime parity), so the generation runs here opt
   * in. The defaults themselves are pinned by GeneratorUnitSpec.
   */
  private val scanAll = Array("--jackson=true", "--jsonb=true", "--gson=true")

  /** Set by the generation harness — the generated sources, their classes and the `--services` output of that run */
  private var generatedSources: File = _
  private var generatedClasses: File = _
  private var serviceFile: File = _

  /** A generated converter source from the harness run, by file name. */
  private def generatedSource(name: String): String = {
    val f = listScala(generatedSources).find(_.getName == name).getOrElse(sys.error(s"no generated source $name"))
    new String(Files.readAllBytes(f.toPath), StandardCharsets.UTF_8)
  }

  private lazy val (json, jsonOmitDefaults, jsonAllowArrays, jsonJavaEnums, jsonRuntime) = {
    val tmp = Files.createTempDirectory("dsljson-codegen-e2e").toFile
    val genDir = new File(tmp, "gen")
    val genClasses = new File(tmp, "gen-classes")
    genDir.mkdirs()
    genClasses.mkdirs()
    generatedSources = genDir
    generatedClasses = genClasses
    serviceFile = new File(tmp, "services")

    Main.main(Array(genDir.getAbsolutePath, testClassesDir.getAbsolutePath, "--services=" + serviceFile.getAbsolutePath) ++ scanAll)

    val sources = listScala(genDir)
    sources must not be empty
    compile(sources, sys.props("java.class.path") + File.pathSeparator + testClassesDir.getAbsolutePath, genClasses)

    // a missing class file is not a compile error — the probe just fails and the model silently
    // degrades to runtime reflection, which the assertions below would report as a wrong reader
    val missingClasses = sources.flatMap { source =>
      val relative = genDir.toPath.relativize(source.toPath).toString
        .replace(File.separatorChar, '/').stripSuffix(".scala")
      if (new File(genClasses, relative + ".class").isFile) None else Some(relative)
    }
    missingClasses must beEmpty

    val loader = new URLClassLoader(Array(genClasses.toURI.toURL, testClassesDir.toURI.toURL), getClass.getClassLoader)
    (new DslJson[Any](new DslJson.Settings[Any]().includeServiceLoader(loader)),
     new DslJson[Any](new DslJson.Settings[Any]().includeServiceLoader(loader).skipDefaultValues(true)),
     new DslJson[Any](new DslJson.Settings[Any]().includeServiceLoader(loader).allowArrayFormat(true)),
     // Java support is composed on top of the Scala service config; bare settings deliberately do not resolve Java enums
     new DslJson[Any](new DslJson.Settings[Any]().includeServiceLoader(loader)
       .resolveReader(EnumAnalyzer.CONVERTER)
       .resolveWriter(EnumAnalyzer.CONVERTER)),
     // runtime reflection in the chain: existential element delegates (List[Object])
     // resolve, so the otherwise-gated converters register
     new DslJson[Any](com.dslplatform.json.runtime.Settings.withRuntime().includeServiceLoader(loader)))
  }

  "generated converters" >> {
    // the probe is a one-shot latch per DslJson, so isolate it before anything populates
    // the shared instance's caches
    "are resolved through the naming convention on a fresh instance" >> {
      val _ = json // forces the lazily-run generation harness
      val probeLoader = new URLClassLoader(
        Array(generatedClasses.toURI.toURL, testClassesDir.toURI.toURL), getClass.getClassLoader)
      val probeJson = new DslJson[Any](new DslJson.Settings[Any]().includeServiceLoader(probeLoader))
      probeJson.tryFindReader(classOf[models.TAll]).getClass.getSimpleName must_=== "TAllReader"
      probeJson.tryFindReader(classOf[models.TConv]).getClass.getSimpleName must_=== "TConvReader"
      probeJson.tryFindWriter(classOf[models.TConv]).getClass.getSimpleName must_=== "TConvWriter"
    }

    "are discovered and used instead of runtime reflection" >> {
      json.tryFindReader(classOf[models.TAll]).getClass.getSimpleName must_=== "TAllReader"
      json.tryFindWriter(classOf[models.TAll]).getClass.getSimpleName must_=== "TAllWriter"
      json.tryFindReader(classOf[models.TInner]).getClass.getSimpleName must_=== "TInnerReader"
      json.tryFindReader(classOf[models.TColl]).getClass.getSimpleName must_=== "TCollReader"
      json.tryFindReader(classOf[models.TPlain]).getClass.getSimpleName must_=== "TPlainReader"
      json.tryFindReader(classOf[models.TAttr]).getClass.getSimpleName must_=== "TAttrReader"
    }

    "top-level null is rejected — a bare non-Option type is never null" >> {
      val input = "null".getBytes(StandardCharsets.UTF_8)
      json.deserialize(classOf[models.TAll], input, input.length) must throwA[ParsingException]
      json.deserialize(classOf[models.TShape], input, input.length) must throwA[ParsingException]
    }

    "DslJsonScala serves generated converters for concrete classes" >> {
      implicit val j: DslJson[_] = json
      val dj = new DslJsonScala(j)
      // the forced TypeTag analysis must not shadow conventionally loaded (generated)
      // converters — runtime reflection would silently ignore @JsonAttribute
      dj.decoder[models.TConv].getClass.getSimpleName must_=== "TConvReader"
      val m = dj.decode[models.TConv]("""{"s":"avaJ","n":1}""".getBytes(StandardCharsets.UTF_8))
      m.s must_=== "Java"
      m.n must_=== 1
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(m, os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"s":"avaJ","n":1}"""
    }

    "write path is not blocked by a pre-existing reader" >> {
      // bare settings: no reflection factories in the chain, so the probe semantics are
      // exercised directly — a registered reader must not mask the write path
      val bare = new DslJson[Any](new DslJson.Settings[Any]())
      bare.registerReader(classOf[TReaderOnly], new JsonReader.ReadObject[TReaderOnly] {
        override def read(reader: JsonReader[_]): TReaderOnly = throw new UnsupportedOperationException()
      })
      implicit val b: DslJson[_] = bare
      val os = new java.io.ByteArrayOutputStream()
      new DslJsonScala(bare).encode(new TReaderOnly("x", 1), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"str":"x","i":1}"""
    }

    "round-trip all supported types" >> {
      val t = new models.TAll(42, 99L, 1.5, true, "hello", Some("opt"), Some(7), new models.TInner(3))
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(t, os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"i\":42")
      js must contain("\"l\":99")
      js must contain("\"d\":1.5")
      js must contain("\"b\":true")
      js must contain("\"s\":\"hello\"")
      js must contain("\"o\":\"opt\"")
      js must contain("\"oi\":7")
      js must contain("\"n\":{\"a\":3}")

      val back: models.TAll = json.deserialize(classOf[models.TAll], os.toByteArray(), os.size())
      back.i must_=== 42
      back.l must_=== 99L
      back.d must_=== 1.5
      back.b must_=== true
      back.s must_=== "hello"
      back.o must beSome("opt")
      back.oi must beSome(7)
      back.n.a must_=== 3
    }

    "handle null options, missing and unknown fields" >> {
      val js1 = """{"i":1,"l":0,"d":0.0,"s":"a","b":true,"o":null,"oi":null,"n":{"a":7},"zzz":99}"""
      val r1: models.TAll = json.deserialize(classOf[models.TAll], js1.getBytes(StandardCharsets.UTF_8), js1.length)
      r1.i must_=== 1
      r1.b must_=== true
      r1.o must beNone
      r1.oi must beNone
      r1.n.a must_=== 7

      // every property is now inferred mandatory (no constructor defaults), so the
      // "missing field" case is expressed with explicit nulls instead of omissions
      val js2 = """{"i":2,"l":0,"d":0.0,"b":false,"s":"b","o":null,"oi":null,"n":{"a":0}}"""
      val r2: models.TAll = json.deserialize(classOf[models.TAll], js2.getBytes(StandardCharsets.UTF_8), js2.length)
      r2.i must_=== 2
      r2.b must_=== false
      r2.s must_=== "b"
      r2.o must beNone
      r2.oi must beNone
      r2.n.a must_=== 0
    }

    "write None options as null" >> {
      val t = new models.TAll(1, 2L, 3.0, false, "x", None, None, new models.TInner(9))
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(t, os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"o\":null")
      js must contain("\"oi\":null")
    }

    "round-trip collections and maps" >> {
      val tInner = new models.TInner(1)
      val t = new models.TColl(
        List("a", "b"),
        List(tInner),
        Vector(1, 2, 3),
        Set("x", "y"),
        Map("k" -> 1, "j" -> 2),
        scala.collection.mutable.ArrayBuffer("q"),
        List(Some("s1"), None),
        Array("w"))
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(t, os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"l\":[\"a\",\"b\"]")
      js must contain("\"v\":[1,2,3]")
      js must contain("\"m\":{\"k\":1,\"j\":2}")

      val back: models.TColl = json.deserialize(classOf[models.TColl], os.toByteArray(), os.size())
      back.l must_=== List("a", "b")
      back.ln.map(_.a) must_=== List(1)
      back.v must_=== Vector(1, 2, 3)
      back.s must_=== Set("x", "y")
      back.m must_=== Map("k" -> 1, "j" -> 2)
      back.ab.toList must_=== List("q")
      back.lo must_=== List(Some("s1"), None)
      back.arr.toList must_=== List("w")

      // uniform null handling: every nullable = true field passes JSON null through
      val nullJson = """{"l":null,"ln":null,"v":null,"s":null,"m":null,"ab":null,"lo":null,"arr":null}"""
      val nulls: models.TColl = json.deserialize(classOf[models.TColl], nullJson.getBytes(StandardCharsets.UTF_8), nullJson.length)
      nulls.l must beNull
      nulls.ln must beNull
      nulls.v must beNull
      nulls.s must beNull
      nulls.m must beNull
      nulls.ab must beNull
      nulls.lo must beNull
      nulls.arr must beNull
    }

    "serve existential containers through runtime element delegates" >> {
      // bare settings gate the generated converter: the List[Object] element delegate
      // needs an Object converter, which bare settings do not register (UNKNOWN_READER
      // comes with the runtime analyzers). Nothing generated is served — the raw-class
      // writer falls through to the runtime class analyzer (element writers resolve per
      // value at write time), the reader declines the existential field and stays null
      json.tryFindWriter(classOf[models.TWilder]).getClass.getSimpleName must not contain "TWilderWriter"
      json.tryFindReader(classOf[models.TWilder]) must beNull

      // with runtime reflection in the chain the element delegate resolves and the
      // generated converter registers
      jsonRuntime.tryFindReader(classOf[models.TWilder]).getClass.getSimpleName must_=== "TWilderReader"
      jsonRuntime.tryFindWriter(classOf[models.TWilder]).getClass.getSimpleName must_=== "TWilderWriter"

      val t = new models.TWilder(List[Any]("a", 1, true))
      val os = new java.io.ByteArrayOutputStream()
      jsonRuntime.serialize(t, os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"xs":["a",1,true]}"""

      val back: models.TWilder = jsonRuntime.deserialize(classOf[models.TWilder], os.toByteArray(), os.size())
      back.xs must_=== List[Any]("a", 1, true)
    }

    "support custom and alternative property names" >> {
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TAttr(5, "x"), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"custom_name\":5")
      js must contain("\"b2\":\"x\"")

      val r1: models.TAttr = json.deserialize(classOf[models.TAttr], js.getBytes(StandardCharsets.UTF_8), js.length)
      r1.a must_=== 5
      r1.b must_=== "x"

      val alt = """{"custom_name":6,"b_alt1":"y"}"""
      val r2: models.TAttr = json.deserialize(classOf[models.TAttr], alt.getBytes(StandardCharsets.UTF_8), alt.length)
      r2.a must_=== 6
      r2.b must_=== "y"
    }

    "round-trip plain classes" >> {
      val t = new models.TPlain
      t.x = 7
      t.s = "plain"
      t.o = Some(3)
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(t, os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"x\":7")
      js must contain("\"s\":\"plain\"")
      js must contain("\"o\":3")

      val back: models.TPlain = json.deserialize(classOf[models.TPlain], os.toByteArray(), os.size())
      back.x must_=== 7
      back.s must_=== "plain"
      back.o must beSome(3)
    }

    "round-trip a plain class with constructor parameters" >> {
      // val ctor parameters are ctor-bound properties: read into the constructor,
      // written through the getter; the body var stays setter-bound
      val t = new models.TPlainCtor(1, "a")
      t.x = 2.5
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(t, os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"n\":1")
      js must contain("\"s\":\"a\"")
      js must contain("\"x\":2.5")

      val back: models.TPlainCtor = json.deserialize(classOf[models.TPlainCtor], os.toByteArray(), os.size())
      back.n must_=== 1
      back.s must_=== "a"
      back.x must_=== 2.5
    }

    "recognize Jackson annotations the way the Java processor does" >> {
      val js = """{"renamed":1,"c":3,"attr":4}"""
      val back: models.TJackson = json.deserialize(classOf[models.TJackson], js.getBytes(StandardCharsets.UTF_8), js.length)
      back.a must_=== 1
      back.c must_=== 3
      back.d must_=== 4
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(back, os)
      val out = new String(os.toByteArray(), StandardCharsets.UTF_8)
      out must contain("\"renamed\":1")
      out must contain("\"attr\":4")
      out must not contain "\"b\""

      // a plain class var carries the annotations on the backing field/getter
      val pjs = """{"viaJackson":7}"""
      val pback: models.TJacksonPlain = json.deserialize(classOf[models.TJacksonPlain], pjs.getBytes(StandardCharsets.UTF_8), pjs.length)
      pback.keep must_=== 7
    }

    "build plain classes through the builder pattern" >> {
      val built = models.TScalaBuilder.builder().x(1).s("a").build()
      built.x must_=== 2 // x() doubles — the builder ran
      built.s must_=== "a"
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(built, os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"x":2,"s":"a"}"""
      val back: models.TScalaBuilder = json.deserialize(classOf[models.TScalaBuilder], os.toByteArray(), os.size())
      back.x must_=== 4 // deserialization constructs through the builder — doubles again
      back.s must_=== "a"
    }

    "build plain classes through an annotated build method (Case A)" >> {
      // no factory method — the generated converter constructs via `new Builder()`
      val built = new models.TBuilderAnnotatedBuild.Builder().x(1).s("a").build()
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(built, os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"x":1,"s":"a"}"""
      val back: models.TBuilderAnnotatedBuild = json.deserialize(classOf[models.TBuilderAnnotatedBuild], os.toByteArray(), os.size())
      back.x must_=== 1
      back.s must_=== "a"
    }

    "build plain classes through @JsonCreator constructors" >> {
      // creator constructor: the auxiliary ctor doubles the value — proof construction
      // went through it (parameters matched to properties by name)
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TCtorCreator(1, "x"), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"a":2,"b":"x"}"""
      val back: models.TCtorCreator = json.deserialize(classOf[models.TCtorCreator], os.toByteArray(), os.size())
      back.a must_=== 4 // doubled again by the creator
      back.b must_=== "x"

      // wire name on a ctor-bound val parameter (parameter annotations)
      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TCtorWireName(5), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== """{"x":5}"""
      val js = """{"x":7}"""
      val back2: models.TCtorWireName = json.deserialize(classOf[models.TCtorWireName], js.getBytes(StandardCharsets.UTF_8), js.length)
      back2.y must_=== 7

      // a case class with @JsonCreator on its constructor works out of the box
      val js3 = """{"renamed":1}"""
      val back3: models.TCjcCtor = json.deserialize(classOf[models.TCjcCtor], js3.getBytes(StandardCharsets.UTF_8), js3.length)
      back3.a must_=== 1
    }

    "associate standalone @JsonConverter types automatically" >> {
      // the association beats the default behaviour for the JsonbTarget property; the
      // explicit @JsonAttribute(converter) still wins for the String property (it
      // reverses — the association would not)
      val js = """{"auto":"abc","explicit":"xyz"}"""
      val back: models.TAssoc = json.deserialize(classOf[models.TAssoc], js.getBytes(StandardCharsets.UTF_8), js.length)
      back.auto.v must_=== "abc"
      back.explicit must_=== "zyx"
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(back, os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"auto":"abc","explicit":"xyz"}"""
    }

    "build through @JsonCreator companion factories" >> {
      // factory creator: construction goes through the companion method — the doubled
      // value proves the factory ran instead of the constructor
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TFactoryModel(1, "x"), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"a":1,"bName":"x"}"""
      val back: models.TFactoryModel = json.deserialize(classOf[models.TFactoryModel], os.toByteArray(), os.size())
      back.a must_=== 2
      back.b must_=== "x"

      // creator-only class: no @CompiledJson — discovered through the companion's
      // creator method and factory-constructed
      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TCreatorOnlyModel("v"), os2)
      val back2: models.TCreatorOnlyModel = json.deserialize(classOf[models.TCreatorOnlyModel], os2.toByteArray(), os2.size())
      back2.v must_=== "v"
    }

    "respect omitDefaults when writing" >> {
      val os = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(new models.TInner(0), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== "{}"

      val os2 = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(new models.TInner(5), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"a\":5}"
    }

    "are discovered for the attribute option models" >> {
      json.tryFindReader(classOf[models.TIgnored]).getClass.getSimpleName must_=== "TIgnoredReader"
      json.tryFindWriter(classOf[models.TIgnored]).getClass.getSimpleName must_=== "TIgnoredWriter"
      json.tryFindReader(classOf[models.TMandatory]).getClass.getSimpleName must_=== "TMandatoryReader"
      json.tryFindReader(classOf[models.TMandatorySingle]).getClass.getSimpleName must_=== "TMandatorySingleReader"
      json.tryFindReader(classOf[models.TIndexed]).getClass.getSimpleName must_=== "TIndexedReader"
      json.tryFindReader(classOf[models.TAlwaysAttr]).getClass.getSimpleName must_=== "TAlwaysAttrReader"
      json.tryFindReader(classOf[models.TConv]).getClass.getSimpleName must_=== "TConvReader"
      json.tryFindReader(classOf[models.TConvArray]).getClass.getSimpleName must_=== "TConvArrayReader"
      json.tryFindReader(classOf[models.TIgnoredPrimitive]).getClass.getSimpleName must_=== "TIgnoredPrimitiveReader"
      json.tryFindReader(classOf[models.TNullableIgnored]).getClass.getSimpleName must_=== "TNullableIgnoredReader"
      json.tryFindReader(classOf[models.TPlainAttr]).getClass.getSimpleName must_=== "TPlainAttrReader"
      json.tryFindReader(classOf[models.TEmpty]).getClass.getSimpleName must_=== "TEmptyReader"
      json.tryFindReader(classOf[models.TAllIgnored]).getClass.getSimpleName must_=== "TAllIgnoredReader"
    }

    "fall back to runtime reflection when converter usage is invalid" >> {
      json.tryFindReader(classOf[models.TBadConverter]).getClass.getSimpleName must not contain "TBadConverterReader"
      json.tryFindReader(classOf[models.TConvPrimitive]).getClass.getSimpleName must not contain "TConvPrimitiveReader"

      // the classes still round-trip through the runtime analyzers
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TBadConverter("x"), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"x\":\"x\"")
      val back: models.TBadConverter = json.deserialize(classOf[models.TBadConverter], js.getBytes(StandardCharsets.UTF_8), js.length)
      back.x must_=== "x"

      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TConvPrimitive(5), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must contain("\"i\":5")
      val back2: models.TConvPrimitive = json.deserialize(classOf[models.TConvPrimitive], os2.toByteArray(), os2.size())
      back2.i must_=== 5
    }

    "round-trip Java-declaration-form converters (legacy read/write, getJSON_* accessors)" >> {
      // the generated code references the members the Java converter declares —
      // TLegacyConv.read/write and TGetterConv.getJSON_READER/getJSON_WRITER
      // (pass-through String converters)
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TLegacyField("avaJ"), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must_=== """{"s":"avaJ"}"""
      val back: models.TLegacyField = json.deserialize(classOf[models.TLegacyField], js.getBytes(StandardCharsets.UTF_8), js.length)
      back.s must_=== "avaJ"

      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TGetterField("avaJ"), os2)
      val js2 = new String(os2.toByteArray(), StandardCharsets.UTF_8)
      js2 must_=== """{"s":"avaJ"}"""
      val back2: models.TGetterField = json.deserialize(classOf[models.TGetterField], js2.getBytes(StandardCharsets.UTF_8), js2.length)
      back2.s must_=== "avaJ"
    }

    "serve instance-reuse binding for bindable plain classes" >> {
      // TPlain: plain class, no-arg constructor, setter-bound properties — the generated
      // reader doubles as the binder (Java's FormatConverter + BindObject pattern), so
      // reader.next(Type, instance) binds into the given instance
      json.tryFindBinder(classOf[models.TPlain]).getClass.getSimpleName must_=== "TPlainReader"
      val inst = new models.TPlain
      inst.x = 1
      inst.s = "old"
      inst.o = Some(9)
      val bytes = """{"x":7,"s":"seven","o":3}""".getBytes(StandardCharsets.UTF_8)
      val reader = json.newReader()
      reader.process(bytes, bytes.length)
      val bound = reader.next(classOf[models.TPlain], inst)
      (bound eq inst) must beTrue
      bound.x must_=== 7
      bound.s must_=== "seven"
      bound.o must beSome(3)
    }

    "do not bind case classes — instance reuse stays with the runtime analyzers" >> {
      // case classes, generics and ctor-bound plain classes cannot rebind an existing
      // instance: no binder is registered and next(Type, instance) keeps failing fast
      Option(json.tryFindBinder(classOf[models.TAll])).isEmpty must beTrue
      Option(json.tryFindBinder(classOf[models.TConv])).isEmpty must beTrue
    }

    "round-trip keyword-named properties" >> {
      // `type` is a Scala keyword — the generated converter compiles and round-trips
      // with the identifier escaped everywhere (the Instafin compile found this)
      val t = new models.TKeywordField("avaJ", 1)
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(t, os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"type":"avaJ","value":1}"""
      val back: models.TKeywordField = json.deserialize(classOf[models.TKeywordField], os.toByteArray(), os.size())
      back.`type` must_=== "avaJ"
      back.value must_=== 1
    }

    "delegate field binding to converter binders in the bind path" >> {
      // TPlainBind.target's converter declares JSON_BINDER — the generated bind
      // delegates to it with the current field value (Java's ConverterTemplate),
      // so the nested instance is reused; the read path stays construction-based
      json.tryFindBinder(classOf[models.TPlainBind]).getClass.getSimpleName must_=== "TPlainBindReader"
      val existing = new models.BindTarget
      existing.v = "old"
      val inst = new models.TPlainBind
      inst.target = existing
      inst.note = "n"
      val bytes = """{"target":"new","note":"m"}""".getBytes(StandardCharsets.UTF_8)
      val reader = json.newReader()
      reader.process(bytes, bytes.length)
      val bound = reader.next(classOf[models.TPlainBind], inst)
      (bound eq inst) must beTrue
      (bound.target eq existing) must beTrue
      bound.target.v must_=== "new"
      bound.note must_=== "m"

      // a null field value reaches the binder, which constructs (BindObject contract)
      val inst2 = new models.TPlainBind
      val reader2 = json.newReader()
      reader2.process(bytes, bytes.length)
      val bound2 = reader2.next(classOf[models.TPlainBind], inst2)
      (bound2.target != null) must beTrue
      bound2.target.v must_=== "new"

      // the read path is untouched: a fresh instance per deserialize
      val fresh: models.TPlainBind = json.deserialize(classOf[models.TPlainBind], bytes, bytes.length)
      (fresh.target eq existing) must beFalse
      fresh.target.v must_=== "new"
      fresh.note must_=== "m"
    }

    "honor ignored properties" >> {
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TIgnored("secret-value", 5), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must not contain "secret-value"
      js must contain("\"visible\":5")

      val input = """{"secret":"leak","visible":6}"""
      val r: models.TIgnored = json.deserialize(classOf[models.TIgnored], input.getBytes(StandardCharsets.UTF_8), input.length)
      r.visible must_=== 6
      r.secret must beNull

      // ignored primitives still receive constructor defaults
      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TIgnoredPrimitive(99, true, "n"), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"name\":\"n\"}"
      val input2 = """{"name":"m","count":5}"""
      val r2: models.TIgnoredPrimitive = json.deserialize(classOf[models.TIgnoredPrimitive], input2.getBytes(StandardCharsets.UTF_8), input2.length)
      r2 must_=== models.TIgnoredPrimitive(0, false, "m")
    }

    "enforce mandatory properties" >> {
      val ok = """{"a":1,"b":"x"}"""
      val rOk: models.TMandatory = json.deserialize(classOf[models.TMandatory], ok.getBytes(StandardCharsets.UTF_8), ok.length)
      rOk.a must_=== 1
      rOk.b must_=== "x"

      parseError(classOf[models.TMandatory], """{"a":1}""") must contain("Mandatory property (b) not found")
      parseError(classOf[models.TMandatory], "{}") must contain("Mandatory properties (a, b) not found")

      val singleOk = """{"a":9,"b":"z"}"""
      val rSingle: models.TMandatorySingle = json.deserialize(classOf[models.TMandatorySingle], singleOk.getBytes(StandardCharsets.UTF_8), singleOk.length)
      rSingle.a must_=== 9
      rSingle.b must_=== "z"
      parseError(classOf[models.TMandatorySingle], """{"a":9}""") must contain("Mandatory property (b) not found")

      // plain classes enforce mandatory properties the same way
      val plainJson = """{"px_json":4,"other":8}"""
      val rPlain: models.TPlainAttr = json.deserialize(classOf[models.TPlainAttr], plainJson.getBytes(StandardCharsets.UTF_8), plainJson.length)
      rPlain.px must_=== 4
      rPlain.other must_=== 8L
      parseError(classOf[models.TPlainAttr], """{"other":8}""") must contain("Mandatory property (px) not found")
    }

    "order writes by index" >> {
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TIndexed("C", 3, "A", 4L), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"a\":\"A\",\"c\":\"C\",\"d\":3,\"b\":4}"

      val input = """{"b":4,"a":"A","d":3,"c":"C"}"""
      val r: models.TIndexed = json.deserialize(classOf[models.TIndexed], input.getBytes(StandardCharsets.UTF_8), input.length)
      r must_=== new models.TIndexed("C", 3, "A", 4L)
    }

    "always write includeToMinimal properties" >> {
      // minimal serialization: ALWAYS fields are written even at default/null, the rest follow the usual rules
      val os = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(new models.TAlwaysAttr(null, 0, null), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"always\":null,\"alwaysZero\":0}"

      val os2 = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(new models.TAlwaysAttr("x", 7, "y"), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"always\":\"x\",\"alwaysZero\":7,\"opt\":\"y\"}"

      // full serialization writes everything
      val os3 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TAlwaysAttr(null, 0, null), os3)
      new String(os3.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"always\":null,\"alwaysZero\":0,\"opt\":null}"
    }

    "explicit mandatory forces writes under the omit policy" >> {
      // req (explicit mandatory) is written at its default; plain (inferred-only) is omitted
      val os = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(new models.TMandatoryWrite(0, 0), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"req\":0}"

      // nullable = true mandatory writes null under the omit policy
      val os2 = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(new models.TMandatoryNullable(null), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"n\":null}"

      // strict mandatory + null throws on write, as it would in FULL mode
      val os3 = new java.io.ByteArrayOutputStream()
      try {
        jsonOmitDefaults.serialize(new models.TMandatoryStrictNull(null), os3)
        sys.error("expected a ConfigurationException")
      } catch {
        case e: ConfigurationException => e.getMessage must contain("not allowed to be null")
      }
    }

    "explicit mandatory overrides a constructor default on read" >> {
      // explicit mandatory beats the ctor default: missing is still an error
      parseError(classOf[models.TMandatoryWithDefault], "{}") must contain("Mandatory property (x) not found")
      // a provided value is used normally
      val js = """{"x":9}"""
      val v: models.TMandatoryWithDefault = json.deserialize(classOf[models.TMandatoryWithDefault], js.getBytes(StandardCharsets.UTF_8), js.length)
      v must_=== new models.TMandatoryWithDefault(9)
      // write side: explicit mandatory is always emitted even at the type default
      val os = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(new models.TMandatoryWithDefault(0), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"x\":0}"
    }

    "apply per-property converters" >> {
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TConv("hello", 7), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"s\":\"olleh\"")
      js must contain("\"n\":7")

      val back: models.TConv = json.deserialize(classOf[models.TConv], js.getBytes(StandardCharsets.UTF_8), js.length)
      back.s must_=== "hello"
      back.n must_=== 7

      // null goes through the converter's null handling
      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TConv(null, 1), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must contain("\"s\":null")
      val back2: models.TConv = json.deserialize(classOf[models.TConv], os2.toByteArray(), os2.size())
      back2.s must beNull

      // byte arrays travel through a converter as well
      val os3 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TConvArray("dsl-json".getBytes(StandardCharsets.UTF_8)), os3)
      new String(os3.toByteArray(), StandardCharsets.UTF_8) must contain("\"bytes\":\"dsl-json\"")
      val back3: models.TConvArray = json.deserialize(classOf[models.TConvArray], os3.toByteArray(), os3.size())
      new String(back3.bytes, StandardCharsets.UTF_8) must_=== "dsl-json"
    }

    "read plain class annotations from backing fields" >> {
      val t = new models.TPlainAttr
      t.px = 7
      t.ordered = "o"
      t.other = 8L
      t.hidden = "secret"
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(t, os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"px_json\":7")
      js must contain("\"other\":8")
      js must not contain "secret"

      val input = """{"px_json":6,"other":9}"""
      val back: models.TPlainAttr = json.deserialize(classOf[models.TPlainAttr], input.getBytes(StandardCharsets.UTF_8), input.length)
      back.px must_=== 6
      back.other must_=== 9L
      back.hidden must beNull
    }

    "handle classes without generated properties" >> {
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TEmpty(), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== "{}"

      val input = """{"whatever":1,"more":[1,2]}"""
      val r: models.TEmpty = json.deserialize(classOf[models.TEmpty], input.getBytes(StandardCharsets.UTF_8), input.length)
      r must_=== models.TEmpty()

      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TAllIgnored(1, "x"), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== "{}"

      val input2 = """{"x":1}"""
      val r2: models.TAllIgnored = json.deserialize(classOf[models.TAllIgnored], input2.getBytes(StandardCharsets.UTF_8), input2.length)
      r2 must_=== models.TAllIgnored(0, null)
    }

    "coerce null to the type default for nullable = false" >> {
      // JSON null deserializes to the String default
      val input = """{"s":null}"""
      val r: models.TNullableIgnored = json.deserialize(classOf[models.TNullableIgnored], input.getBytes(StandardCharsets.UTF_8), input.length)
      r.s must_=== ""

      // a null field serializes to the default in full mode...
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TNullableIgnored(null), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"s\":\"\"}"

      // ...and is omitted in minimal mode (nothing is serialized to coerce)
      val os2 = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(new models.TNullableIgnored(null), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== "{}"
    }

    "are discovered for the class option models" >> {
      json.tryFindReader(classOf[models.TUnknownFail]).getClass.getSimpleName must_=== "TUnknownFailReader"
      json.tryFindReader(classOf[models.TPolicyFull]).getClass.getSimpleName must_=== "TPolicyFullReader"
      json.tryFindReader(classOf[models.TPolicyMinimal]).getClass.getSimpleName must_=== "TPolicyMinimalReader"
      json.tryFindReader(classOf[models.TPolicyNonNull]).getClass.getSimpleName must_=== "TPolicyNonNullReader"
      json.tryFindReader(classOf[models.TExplicitPolicy]).getClass.getSimpleName must_=== "TExplicitPolicyReader"
      json.tryFindReader(classOf[models.TExplicitPlain]).getClass.getSimpleName must_=== "TExplicitPlainReader"
      json.tryFindReader(classOf[models.TArrayOnly]).getClass.getSimpleName must_=== "TArrayOnlyReader"
      json.tryFindReader(classOf[models.TArrayNoIndex]).getClass.getSimpleName must_=== "TArrayNoIndexReader"
      json.tryFindReader(classOf[models.TArrayPlain]).getClass.getSimpleName must_=== "TArrayPlainReader"
      json.tryFindReader(classOf[models.TArrayDelegates]).getClass.getSimpleName must_=== "TArrayDelegatesReader"
      json.tryFindReader(classOf[models.TMinified]).getClass.getSimpleName must_=== "TMinifiedReader"
      json.tryFindReader(classOf[models.TStrategy]).getClass.getSimpleName must_=== "TStrategyReader"
      // dual formats are registered through the runtime FormatDescription dispatcher
      json.tryFindReader(classOf[models.TDualObjectFirst]).getClass.getSimpleName must_=== "FormatDescription"
      json.tryFindWriter(classOf[models.TDualObjectFirst]).getClass.getSimpleName must_=== "FormatDescription"
      json.tryFindReader(classOf[models.TDualArrayFirst]).getClass.getSimpleName must_=== "FormatDescription"
    }

    "round-trip wire names carrying special characters" >> {
      // escaped into the literal and into the JSON output
      val js = """{"q\"uote":1,"back\\slash":"x"}"""
      val sn: models.TSpecialNames = json.deserialize(classOf[models.TSpecialNames], js.getBytes(StandardCharsets.UTF_8), js.length)
      sn.q must_=== 1
      sn.alt must_=== "x"
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(sn, os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== js
      // an alternative name with a quote dispatches too
      val js2 = """{"alt\"na\"me":"y"}"""
      val sn2: models.TSpecialNames = json.deserialize(classOf[models.TSpecialNames], js2.getBytes(StandardCharsets.UTF_8), js2.length)
      sn2.alt must_=== "y"
    }

    "discover referenced unannotated types by default and honour the annotation-usage modes" >> {
      // IMPLICIT is the default: the referenced type gets a converter, and it is the one in use
      listScala(generatedSources).map(_.getName) must contain("_TReferencedPlain_DslJsonConverter.scala")
      json.tryFindReader(classOf[models.TReferencedPlain]).getClass.getSimpleName must_=== "TReferencedPlainReader"
      val holder = new models.TRefHolder(new models.TReferencedPlain(1), List(new models.TReferencedPlain(2)))
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(holder, os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"a\":1")
      js must contain("\"a\":2")
      json.deserialize(classOf[models.TRefHolder], os.toByteArray(), os.size()) must_=== holder

      // EXPLICIT: a reference to an unannotated type fails generation (Java's EXPLICIT)
      val tmp = Files.createTempDirectory("dsljson-usage").toFile
      val gen = new File(tmp, "gen"); gen.mkdirs()
      def run(mode: String): (Boolean, String) = {
        val out = new java.io.ByteArrayOutputStream
        val err = new java.io.ByteArrayOutputStream
        val threw = Console.withOut(new java.io.PrintStream(out)) {
          Console.withErr(new java.io.PrintStream(err)) {
            try { Main.main(Array(gen.getAbsolutePath, testClassesDir.getAbsolutePath, s"--annotation=$mode") ++ scanAll); false }
            catch { case _: RuntimeException => true }
          }
        }
        (threw, new String(out.toByteArray(), "UTF-8") + new String(err.toByteArray(), "UTF-8"))
      }
      val (exploded, explLog) = run("EXPLICIT")
      exploded must beTrue
      explLog must contain("Annotation usage is EXPLICIT")
      explLog must contain("TReferencedPlain")
      // NON_JAVA_OR_SCALA: a JDK type with no converter of its own fails instead of skipping
      val (nonJava, nonJavaLog) = run("NON_JAVA_OR_SCALA")
      nonJava must beTrue
      nonJavaLog must contain("Annotation usage is NON_JAVA_OR_SCALA")
      nonJavaLog must contain("java.io.File")
      // an invalid mode is rejected outright
      val invalid = Console.withErr(new java.io.PrintStream(new java.io.ByteArrayOutputStream)) {
        try { Main.main(Array(gen.getAbsolutePath, testClassesDir.getAbsolutePath, "--annotation=NOPE")); false }
        catch { case e: RuntimeException => e.getMessage }
      }
      invalid.toString must contain("invalid --annotation value")
    }

    "round-trip Iterator properties" >> {
      json.tryFindReader(classOf[models.TIteratorField]).getClass.getSimpleName must_=== "TIteratorFieldReader"
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TIteratorField(Iterator(1, 2), Some(Iterator("a"))), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"items\":[1,2]")
      js must contain("\"names\":[\"a\"]")
      // the decoded value is a one-shot iterator, so compare the materialized form
      val back: models.TIteratorField = json.deserialize(classOf[models.TIteratorField], os.toByteArray(), os.size())
      back.items.toList must_=== List(1, 2)
      back.names.map(_.toList) must beSome(List("a"))
    }

    "round-trip tuples through the generated converters" >> {
      // scala.TupleN is a case class, so a tuple field is a nested delegate whose type expression
      // resolves to the runtime's ScalaTupleAnalyzer — ARRAY (positional) wire format
      json.tryFindReader(classOf[models.TTupleField]).getClass.getSimpleName must_=== "TTupleFieldReader"
      val t = new models.TTupleField((1, "x"), (2, "y", true), (None, List("a")), Some((3, "z")))
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(t, os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must_=== """{"p":[1,"x"],"t3":[2,"y",true],"nested":[null,["a"]],"opt":[3,"z"]}"""
      json.deserialize(classOf[models.TTupleField], os.toByteArray(), os.size()) must_=== t
      // runtime analysis of the same model produces the same bytes — the two paths interoperate
      val os2 = new java.io.ByteArrayOutputStream()
      jsonRuntime.serialize(t, os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== js
      // the runtime builds the existential element lazily, so the converter is gated on an Object
      // converter existing — bare settings have none, the runtime chain does
      json.tryFindReader(classOf[models.TTupleAny]).getClass.getSimpleName must not contain "TTupleAnyReader"
      jsonRuntime.tryFindReader(classOf[models.TTupleAny]).getClass.getSimpleName must_=== "TTupleAnyReader"
      val anyTuple = new models.TTupleAny((7, 1))
      val os3 = new java.io.ByteArrayOutputStream()
      jsonRuntime.serialize(anyTuple, os3)
      new String(os3.toByteArray(), StandardCharsets.UTF_8) must_=== """{"p":[7,1]}"""
      val anyBack: models.TTupleAny = jsonRuntime.deserialize(classOf[models.TTupleAny], os3.toByteArray(), os3.size())
      anyBack.p._1 must_=== 7
      anyBack.p._2 must_=== 1
    }

    "fall back to runtime for invalid class options" >> {
      json.tryFindReader(classOf[models.TExplicitBad]).getClass.getSimpleName must not contain "TExplicitBadReader"
      json.tryFindReader(classOf[models.TArrayDupIndex]).getClass.getSimpleName must not contain "TArrayDupIndexReader"
      json.tryFindReader(classOf[models.TArrayPlainNoIndex]).getClass.getSimpleName must not contain "TArrayPlainNoIndexReader"
      json.tryFindReader(classOf[models.TBadStrategy]).getClass.getSimpleName must not contain "TBadStrategyReader"

      // they still round-trip through runtime reflection (object format)
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TExplicitBad(1, "x"), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must contain("\"a\":1")
    }

    "generate converters for recursive shapes" >> {
      // the recursive field is a lazy delegate: resolving it during the converter's own configure
      // would hit the external-converter re-entrancy guard
      json.tryFindReader(classOf[models.TRecursiveNode]).getClass.getSimpleName must_=== "TRecursiveNodeReader"
      json.tryFindWriter(classOf[models.TRecursiveNode]).getClass.getSimpleName must_=== "TRecursiveNodeWriter"
      json.tryFindReader(classOf[models.TMutualA]).getClass.getSimpleName must_=== "TMutualAReader"
      json.tryFindReader(classOf[models.TMutualB]).getClass.getSimpleName must_=== "TMutualBReader"
      // the emitted reader resolves the recursive delegate lazily, not at configure time
      val src = generatedSource("_TRecursiveNode_DslJsonConverter.scala")
      src must contain("private lazy val delegateReader0: com.dslplatform.json.JsonReader.ReadObject[Option[com.dslplatform.json.codegen.models.TRecursiveNode]]")
      val configure = src.substring(src.indexOf("override def configure"), src.indexOf("class TRecursiveNodeReader"))
      configure must not contain "tryFindReader"

      val node = new models.TRecursiveNode(1, Some(new models.TRecursiveNode(2, Some(new models.TRecursiveNode(3, None)))))
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(node, os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"value\":1")
      js must contain("\"next\"")
      js must contain("\"value\":3")
      val back: models.TRecursiveNode = json.deserialize(classOf[models.TRecursiveNode], os.toByteArray(), os.size())
      back must_=== node
      // mutual recursion across two generated converters
      val a = new models.TMutualA(Some(new models.TMutualB(Some(new models.TMutualA(None)))))
      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(a, os2)
      val back2: models.TMutualA = json.deserialize(classOf[models.TMutualA], os2.toByteArray(), os2.size())
      back2 must_=== a
      // and the runtime analyzers still serve the same shapes (settings without codegen)
      val os3 = new java.io.ByteArrayOutputStream()
      jsonRuntime.serialize(node, os3)
      val back3: models.TRecursiveNode = jsonRuntime.deserialize(classOf[models.TRecursiveNode], os3.toByteArray(), os3.size())
      back3 must_=== node
      // plain (non-case) class recursion: generated, with the bindable reader and lazy delegates
      json.tryFindReader(classOf[models.TPlainRecursive]).getClass.getSimpleName must_=== "TPlainRecursiveReader"
      val pr = new models.TPlainRecursive
      pr.v = 1
      pr.next = new models.TPlainRecursive
      pr.next.v = 2
      val os5 = new java.io.ByteArrayOutputStream()
      json.serialize(pr, os5)
      new String(os5.toByteArray(), StandardCharsets.UTF_8) must contain("\"v\":1")
      val prBack: models.TPlainRecursive = json.deserialize(classOf[models.TPlainRecursive], os5.toByteArray(), os5.size())
      prBack.v must_=== 1
      prBack.next.v must_=== 2
      prBack.next.next must beNull
      // both formats: the nested FormatConverter classes carry the lazy delegate as well
      val dualSrc = generatedSource("_TRecursiveDual_DslJsonConverter.scala")
      dualSrc must contain("private lazy val delegateReader0: com.dslplatform.json.JsonReader.ReadObject[Option[com.dslplatform.json.codegen.models.TRecursiveDual]]")
      val dualNode = new models.TRecursiveDual(1, Some(new models.TRecursiveDual(2, None)))
      val osDual = new java.io.ByteArrayOutputStream()
      json.serialize(dualNode, osDual)
      val dualBack: models.TRecursiveDual = json.deserialize(classOf[models.TRecursiveDual], osDual.toByteArray(), osDual.size())
      dualBack must_=== dualNode
      // the array format reads positionally, through the same lazy delegate
      val osArr = new java.io.ByteArrayOutputStream()
      jsonAllowArrays.serialize(dualNode, osArr)
      val arrBack: models.TRecursiveDual = jsonAllowArrays.deserialize(classOf[models.TRecursiveDual], osArr.toByteArray(), osArr.size())
      arrBack must_=== dualNode
      // generic recursion: per-manifest converters, the lazy delegate resolved through actualTypes
      implicit val jg: DslJson[_] = json
      val dj = new DslJsonScala(jg)
      val g = new models.TRecursiveGen[Int](Some(1), Some(new models.TRecursiveGen[Int](Some(2), None)))
      val os4 = new java.io.ByteArrayOutputStream()
      dj.encode(g, os4)
      new String(os4.toByteArray(), StandardCharsets.UTF_8) must contain("\"value\":1")
      val back4 = dj.decode[models.TRecursiveGen[Int]](os4.toByteArray)
      back4 must_=== g
    }

    "fail on unknown properties with onUnknown=FAIL" >> {
      val ok = """{"a":1,"b":"x"}"""
      val r: models.TUnknownFail = json.deserialize(classOf[models.TUnknownFail], ok.getBytes(StandardCharsets.UTF_8), ok.length)
      r.a must_=== 1
      r.b must_=== "x"

      parseError(classOf[models.TUnknownFail], """{"a":1,"b":"x","zzz":9}""") must contain("Unknown property detected: 'zzz'")
      parseError(classOf[models.TUnknownFail], """{"zzz":1}""") must contain("Unknown property detected: 'zzz'")

      // control: without FAIL, unknown properties are skipped (all properties present —
      // they are inferred mandatory now)
      val ctrlJson = """{"i":1,"l":0,"d":0.0,"b":false,"s":"s","o":null,"oi":null,"n":{"a":0},"zzz":2}"""
      val ctrl: models.TAll = json.deserialize(classOf[models.TAll], ctrlJson.getBytes(StandardCharsets.UTF_8), ctrlJson.length)
      ctrl.i must_=== 1
    }

    "dispatch properties by hash and verify the name on demand" >> {
      // n3307663 and n519524 collide under FNV-1a-32: the generated reader dispatches on the
      // hash, so the colliding name binds by default (no fullMatch) and is
      // rejected once the property asks for an exact match
      val collision = """{"n519524":1}"""
      val on: models.TFullMatchOn = json.deserialize(classOf[models.TFullMatchOn], collision.getBytes(StandardCharsets.UTF_8), collision.length)
      on.n3307663 must_=== 1
      val off: models.TFullMatchOff = json.deserialize(classOf[models.TFullMatchOff], collision.getBytes(StandardCharsets.UTF_8), collision.length)
      off.n3307663 must_=== 7
      // the declared name still binds with the option on
      val exact = """{"n3307663":3}"""
      val bound: models.TFullMatchOff = json.deserialize(classOf[models.TFullMatchOff], exact.getBytes(StandardCharsets.UTF_8), exact.length)
      bound.n3307663 must_=== 3
      // onUnknown = FAIL turns the rejected collision into a parse error
      parseError(classOf[models.TFullMatchOffFail], collision) must contain("Unknown property detected")
      // the real name is accepted there too
      val okFail: models.TFullMatchOffFail = json.deserialize(classOf[models.TFullMatchOffFail], exact.getBytes(StandardCharsets.UTF_8), exact.length)
      okFail.n3307663 must_=== 3
    }

    "apply objectFormatPolicy overrides" >> {
      // FULL writes everything regardless of runtime settings
      val osFull = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(new models.TPolicyFull(0, null), osFull)
      new String(osFull.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"i\":0,\"s\":null}"

      // MINIMAL omits defaults even when the runtime serializes fully
      val osMin = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TPolicyMinimal(1, null), osMin)
      new String(osMin.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"i\":1}"

      // NON_NULL keeps primitive defaults but omits null references
      val osNn = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(new models.TPolicyNonNull(0, null), osNn)
      new String(osNn.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"i\":0}"

      val osNn2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TPolicyNonNull(5, "x"), osNn2)
      new String(osNn2.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"i\":5,\"s\":\"x\"}"
    }

    "apply the EXPLICIT object format policy" >> {
      // only annotated properties take part in serialization
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TExplicitPolicy(1, "x"), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"a\":1,\"b_json\":\"x\"}"

      val input = """{"a":2,"b_json":"y"}"""
      val r: models.TExplicitPolicy = json.deserialize(classOf[models.TExplicitPolicy], input.getBytes(StandardCharsets.UTF_8), input.length)
      r.a must_=== 2
      r.b must_=== "y"

      // plain classes simply drop unannotated properties
      val t = new models.TExplicitPlain
      t.px = 7
      t.other = "secret"
      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(t, os2)
      val js = new String(os2.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"px_json\":7")
      js must not contain "secret"

      val input2 = """{"px_json":8,"other":"ignored"}"""
      val back: models.TExplicitPlain = json.deserialize(classOf[models.TExplicitPlain], input2.getBytes(StandardCharsets.UTF_8), input2.length)
      back.px must_=== 8
      back.other must beNull
    }

    "serialize array format positionally" >> {
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TArrayOnly("second", 1), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== "[1,\"second\"]"

      val input = "[1,\"second\"]"
      val r: models.TArrayOnly = json.deserialize(classOf[models.TArrayOnly], input.getBytes(StandardCharsets.UTF_8), input.length)
      r.first must_=== 1
      r.second must_=== "second"

      // object JSON is rejected by the array reader
      parseError(classOf[models.TArrayOnly], """{"first":1,"second":"s"}""") must contain("Expecting '[' for object start")

      // case classes without indexes serialize in declaration order
      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TArrayNoIndex(1, "x"), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== "[1,\"x\"]"
      val r2: models.TArrayNoIndex = json.deserialize(classOf[models.TArrayNoIndex], os2.toByteArray(), os2.size())
      r2 must_=== models.TArrayNoIndex(1, "x")

      // delegates work inside arrays too
      val os3 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TArrayDelegates(List("a", "b"), Some(2)), os3)
      new String(os3.toByteArray(), StandardCharsets.UTF_8) must_=== "[[\"a\",\"b\"],2]"
      val r3: models.TArrayDelegates = json.deserialize(classOf[models.TArrayDelegates], os3.toByteArray(), os3.size())
      r3.items must_=== List("a", "b")
      r3.opt must beSome(2)

      // plain classes with fully indexed properties
      val t = new models.TArrayPlain
      t.first = 5
      t.second = "five"
      val os4 = new java.io.ByteArrayOutputStream()
      json.serialize(t, os4)
      new String(os4.toByteArray(), StandardCharsets.UTF_8) must_=== "[5,\"five\"]"
      val r4: models.TArrayPlain = json.deserialize(classOf[models.TArrayPlain], os4.toByteArray(), os4.size())
      r4.first must_=== 5
      r4.second must_=== "five"
    }

    "read and write both formats for dual converters" >> {
      // OBJECT-first: serialization uses the object format...
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TDualObjectFirst(1, "x"), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"a\":1,\"b\":\"x\"}"

      // ...but both formats deserialize
      val objJson = """{"a":2,"b":"y"}"""
      val ro: models.TDualObjectFirst = json.deserialize(classOf[models.TDualObjectFirst], objJson.getBytes(StandardCharsets.UTF_8), objJson.length)
      ro.a must_=== 2
      ro.b must_=== "y"
      val arrJson = "[3,\"z\"]"
      val ra: models.TDualObjectFirst = json.deserialize(classOf[models.TDualObjectFirst], arrJson.getBytes(StandardCharsets.UTF_8), arrJson.length)
      ra.a must_=== 3
      ra.b must_=== "z"

      // ARRAY-first: the array format is used only when the runtime allows it
      val osArr = new java.io.ByteArrayOutputStream()
      jsonAllowArrays.serialize(new models.TDualArrayFirst(1, "x"), osArr)
      new String(osArr.toByteArray(), StandardCharsets.UTF_8) must_=== "[1,\"x\"]"

      val osObj = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TDualArrayFirst(1, "x"), osObj)
      new String(osObj.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"a\":1,\"b\":\"x\"}"

      val rBothJson = "[4,\"w\"]"
      val rBoth: models.TDualArrayFirst = json.deserialize(classOf[models.TDualArrayFirst], rBothJson.getBytes(StandardCharsets.UTF_8), rBothJson.length)
      rBoth.a must_=== 4
      rBoth.b must_=== "w"
    }

    "coerce null to type defaults for nullable = false" >> {
      json.tryFindReader(classOf[models.TNullableCoercion]).getClass.getSimpleName must_=== "TNullableCoercionReader"

      val minUuid = "00000000-0000-0000-0000-000000000000"
      // null fields serialize to their defaults in full mode; unset fields pass through
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TNullableCoercion(null, null, null, null, null, "pass"), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"s\":\"\"")
      js must contain("\"d\":0")
      js must contain("\"bi\":0")
      js must contain("\"u\":\"" + minUuid + "\"")
      js must contain("\"ai\":[]")
      js must contain("\"n\":\"pass\"")

      // JSON null deserializes to the defaults (n is inferred mandatory now and strict,
      // so it is present as "" — the coercion intent for the five fields is unchanged)
      val input = "{\"s\":null,\"d\":null,\"bi\":null,\"u\":null,\"ai\":null,\"n\":\"\"}"
      val r: models.TNullableCoercion = json.deserialize(classOf[models.TNullableCoercion], input.getBytes(StandardCharsets.UTF_8), input.length)
      r.s must_=== ""
      r.d must_=== scala.BigDecimal(0)
      r.bi must_=== scala.BigInt(0)
      r.u must_=== java.util.UUID.fromString(minUuid)
      r.ai must_=== Array.empty[Int]
      r.n must_=== ""

      // normal values round-trip unchanged
      val uuid = java.util.UUID.fromString("550e8400-e29b-41d4-a716-446655440000")
      val t = new models.TNullableCoercion("x", scala.BigDecimal("1.5"), scala.BigInt("42"), uuid, Array(1, 2), "n")
      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(t, os2)
      val js2 = new String(os2.toByteArray(), StandardCharsets.UTF_8)
      js2 must contain("\"s\":\"x\"")
      js2 must contain("\"d\":1.5")
      js2 must contain("\"bi\":42")
      js2 must contain("\"u\":\"550e8400-e29b-41d4-a716-446655440000\"")
      js2 must contain("\"ai\":[1,2]")
      val back: models.TNullableCoercion = json.deserialize(classOf[models.TNullableCoercion], js2.getBytes(StandardCharsets.UTF_8), js2.length)
      back.s must_=== "x"
      back.d must_=== scala.BigDecimal("1.5")
      back.bi must_=== scala.BigInt("42")
      back.u must_=== uuid
      back.ai must_=== Array(1, 2)
      back.n must_=== "n"

      // minimal mode omits nulls — nothing to coerce
      val os3 = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(new models.TNullableCoercion(null, null, null, null, null, null), os3)
      new String(os3.toByteArray(), StandardCharsets.UTF_8) must_=== "{}"
    }

    "pass null through for nullable = true, unset and exempt fields" >> {
      json.tryFindReader(classOf[models.TNullableExplicit]).getClass.getSimpleName must_=== "TNullableExplicitReader"
      json.tryFindReader(classOf[models.TNullableNoDefault]).getClass.getSimpleName must_=== "TNullableNoDefaultReader"
      json.tryFindReader(classOf[models.TNullableExempt]).getClass.getSimpleName must_=== "TNullableExemptReader"

      // nullable = true passes null through explicitly
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TNullableExplicit(null), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must contain("\"s\":null")
      val input = "{\"s\":null}"
      val r: models.TNullableExplicit = json.deserialize(classOf[models.TNullableExplicit], input.getBytes(StandardCharsets.UTF_8), input.length)
      r.s must beNull

      // collections coerce null to empty, like BigDecimal coerces to 0
      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TNullableNoDefault(null, 1), os2)
      val js2 = new String(os2.toByteArray(), StandardCharsets.UTF_8)
      js2 must contain("\"xs\":[]")
      js2 must contain("\"a\":1")
      val input2 = "{\"xs\":null,\"a\":2}"
      val r2: models.TNullableNoDefault = json.deserialize(classOf[models.TNullableNoDefault], input2.getBytes(StandardCharsets.UTF_8), input2.length)
      r2.xs must_=== Nil
      r2.a must_=== 2

      // primitives and Option are exempt
      val os3 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TNullableExempt(5, None), os3)
      val js3 = new String(os3.toByteArray(), StandardCharsets.UTF_8)
      js3 must contain("\"i\":5")
      js3 must contain("\"o\":null")
    }

    "reject null for unset fields and keep nullable = false strict without a default" >> {
      json.tryFindReader(classOf[models.TBareStrict]).getClass.getSimpleName must_=== "TBareStrictReader"
      json.tryFindReader(classOf[models.TNullableNested]).getClass.getSimpleName must_=== "TNullableNestedReader"

      // unset fields: JSON null is a parsing error
      parseError(classOf[models.TBareStrict], "{\"s\":null,\"n\":{\"a\":1},\"l\":[1]}") must contain("Null value found for non-null attribute: 's'")
      parseError(classOf[models.TBareStrict], "{\"s\":\"x\",\"n\":null,\"l\":[1]}") must contain("Null value found for non-null attribute: 'n'")
      parseError(classOf[models.TBareStrict], "{\"s\":\"x\",\"n\":{\"a\":1},\"l\":null}") must contain("Null value found for non-null attribute: 'l'")

      // values round-trip
      val t = new models.TBareStrict("x", new models.TInner(1), List(1, 2))
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(t, os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"s\":\"x\"")
      js must contain("\"n\":{\"a\":1}")
      js must contain("\"l\":[1,2]")
      val back: models.TBareStrict = json.deserialize(classOf[models.TBareStrict], os.toByteArray(), os.size())
      back must_=== t

      // a null value fails serialization when it would reach the wire...
      serializeError(new models.TBareStrict(null, new models.TInner(1), Nil)) must contain("Property 's' is not allowed to be null")

      // ...while minimal serialization skips nulls silently
      val os2 = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(new models.TBareStrict(null, null, null), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== "{}"

      // nullable = false on a no-default type (nested) behaves as unset — strict
      parseError(classOf[models.TNullableNested], "{\"inner\":null}") must contain("Null value found for non-null attribute: 'inner'")
      serializeError(new models.TNullableNested(null)) must contain("Property 'inner' is not allowed to be null")

      // nullable = true on a nested class with a generated converter: JSON null passes through
      // (a generated reader would reject it) and a null field writes as null
      val nestedRef = new String("{\"inner\":null}".getBytes(StandardCharsets.UTF_8))
      val nr: models.TNullableNestedRef = json.deserialize(classOf[models.TNullableNestedRef], nestedRef.getBytes(StandardCharsets.UTF_8), nestedRef.length)
      nr.inner must beNull
      val osN = new java.io.ByteArrayOutputStream()
      json.serialize(models.TNullableNestedRef(null), osN)
      new String(osN.toByteArray(), StandardCharsets.UTF_8) must_=== """{"inner":null}"""
      // and a value still round-trips
      val osN2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TNullableNestedRef(new models.TInner(3)), osN2)
      new String(osN2.toByteArray(), StandardCharsets.UTF_8) must_=== """{"inner":{"a":3}}"""
    }

    "applies constructor defaults and infers mandatory for parameters without them" >> {
      json.tryFindReader(classOf[models.TDefaults]).getClass.getSimpleName must_=== "TDefaultsReader"
      json.tryFindReader(classOf[models.TInnerHolder.TInnerDef]).getClass.getSimpleName must_=== "TInnerHolder$TInnerDefReader"

      // missing defaulted properties deserialize to the declared defaults…
      val js1 = """{"req":1}"""
      val d1: models.TDefaults = json.deserialize(classOf[models.TDefaults], js1.getBytes(StandardCharsets.UTF_8), js1.length)
      d1 must_=== new models.TDefaults(BigDecimal(5), "hi", List(1, 2), 1)
      // …while a parameter without a default is inferred mandatory
      parseError(classOf[models.TDefaults], "{}") must contain("Mandatory property (req) not found")
      // present values win over the defaults
      val js2 = """{"bd":9,"s":"x","l":[3],"req":2}"""
      val d2: models.TDefaults = json.deserialize(classOf[models.TDefaults], js2.getBytes(StandardCharsets.UTF_8), js2.length)
      d2 must_=== new models.TDefaults(BigDecimal(9), "x", List(3), 2)

      // the declared default wins over the nullable = false coercion init (missing → 7, not 0)
      val js3 = "{}"
      val d3: models.TDefaultNullable = json.deserialize(classOf[models.TDefaultNullable], js3.getBytes(StandardCharsets.UTF_8), js3.length)
      d3 must_=== new models.TDefaultNullable(BigDecimal(7))

      // inner-class default getters resolve through the binary name
      val js4 = "{}"
      val d4: models.TInnerHolder.TInnerDef = json.deserialize(classOf[models.TInnerHolder.TInnerDef], js4.getBytes(StandardCharsets.UTF_8), js4.length)
      d4 must_=== new models.TInnerHolder.TInnerDef(9, "iy")
    }

    "resolves open delegate types; unregistered ones fail on first use" >> {
      json.tryFindReader(classOf[models.TDelegateType]).getClass.getSimpleName must_=== "TDelegateTypeReader"

      val d = java.time.LocalDate.of(2024, 3, 15)
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TDelegateType(d), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"when\":\"2024-03-15\"")
      val back: models.TDelegateType = json.deserialize(classOf[models.TDelegateType], js.getBytes(StandardCharsets.UTF_8), js.length)
      back.when must_=== d

      // java.io.File has no converter — the converter generates with the field kept as a
      // lazy runtime delegate (Java parity): the class resolves; touching the field fails,
      // because nothing can provide a File converter
      json.tryFindReader(classOf[models.TUnresolvable]).getClass.getSimpleName must_=== "TUnresolvableReader"
      val unres = """{"f":{}}"""
      json.deserialize(classOf[models.TUnresolvable], unres.getBytes(StandardCharsets.UTF_8), unres.length) must throwAn[Exception]
    }

    "minify and customize property names" >> {
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TMinified(1, "nm", Some("nn")), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"n\":1,\"n0\":\"nm\",\"n1\":\"nn\"}"

      val input = """{"n":2,"n0":"a","n1":null}"""
      val r: models.TMinified = json.deserialize(classOf[models.TMinified], input.getBytes(StandardCharsets.UTF_8), input.length)
      r.number must_=== 2
      r.name must_=== "a"
      r.nickname must beNone

      // custom naming strategy
      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TStrategy(7, "lbl"), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"value_x\":7,\"label_x\":\"lbl\"}"

      val input2 = """{"value_x":8,"label_x":"l"}"""
      val r2: models.TStrategy = json.deserialize(classOf[models.TStrategy], input2.getBytes(StandardCharsets.UTF_8), input2.length)
      r2.value must_=== 8
      r2.label must_=== "l"
    }

    "round-trip extra scalar types" >> {
      json.tryFindReader(classOf[models.TExtraScalars]).getClass.getSimpleName must_=== "TExtraScalarsReader"

      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TExtraScalars(1.5f, 2.toShort, 3.toByte), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"f\":1.5")
      js must contain("\"s\":2")
      js must contain("\"b\":3")

      val back: models.TExtraScalars = json.deserialize(classOf[models.TExtraScalars], js.getBytes(StandardCharsets.UTF_8), js.length)
      back.f must_=== 1.5f
      back.s must_=== 2.toShort
      back.b must_=== 3.toByte

      // omitDefaults skips the numeric defaults
      val os2 = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(new models.TExtraScalars(0.0f, 0.toShort, 0.toByte), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== "{}"

      val os3 = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(new models.TExtraScalars(2.5f, 0.toShort, 7.toByte), os3)
      val js3 = new String(os3.toByteArray(), StandardCharsets.UTF_8)
      js3 must contain("\"f\":2.5")
      js3 must contain("\"b\":7")
      js3 must not contain "\"s\":"
    }

    "round-trip BigDecimal, BigInt and UUID" >> {
      json.tryFindReader(classOf[models.TExtraDecimal]).getClass.getSimpleName must_=== "TExtraDecimalReader"

      val uuid = java.util.UUID.fromString("550e8400-e29b-41d4-a716-446655440000")
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TExtraDecimal(scala.BigDecimal("1.25"), scala.BigInt("123456789012345678901234567890"), uuid), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"d\":1.25")
      js must contain("\"bi\":123456789012345678901234567890")
      js must contain("\"u\":\"550e8400-e29b-41d4-a716-446655440000\"")

      val back: models.TExtraDecimal = json.deserialize(classOf[models.TExtraDecimal], js.getBytes(StandardCharsets.UTF_8), js.length)
      back.d must_=== scala.BigDecimal("1.25")
      back.bi must_=== scala.BigInt("123456789012345678901234567890")
      back.u must_=== uuid

      // nulls survive full serialization through null-guarded expressions
      val nulls = new models.TExtraDecimal(null, null, null)
      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(nulls, os2)
      val js2 = new String(os2.toByteArray(), StandardCharsets.UTF_8)
      js2 must contain("\"d\":null")
      js2 must contain("\"bi\":null")
      js2 must contain("\"u\":null")
      val back2: models.TExtraDecimal = json.deserialize(classOf[models.TExtraDecimal], js2.getBytes(StandardCharsets.UTF_8), js2.length)
      back2.d must beNull
      back2.bi must beNull
      back2.u must beNull

      // minimal serialization omits them
      val os3 = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(nulls, os3)
      new String(os3.toByteArray(), StandardCharsets.UTF_8) must_=== "{}"
    }

    "round-trip arrays" >> {
      json.tryFindReader(classOf[models.TExtraArrays]).getClass.getSimpleName must_=== "TExtraArraysReader"

      val t = new models.TExtraArrays(
        Array(1, 2, 3),
        Array(4L, 5L),
        Array(1.5, 2.5),
        Array(1.5f),
        Array(7.toShort),
        Array[Byte](1, 2, 3),
        Array(true, false),
        Some(Array(9)),
        List(1.5f))
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(t, os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"ai\":[1,2,3]")
      js must contain("\"al\":[4,5]")
      js must contain("\"ad\":[1.5,2.5]")
      js must contain("\"af\":[1.5]")
      js must contain("\"ash\":[7]")
      // byte arrays travel as base64, like the Java processor's byte[]
      js must contain("\"ab\":\"AQID\"")
      js must contain("\"abo\":[true,false]")
      js must contain("\"optArr\":[9]")
      js must contain("\"lf\":[1.5]")

      val back: models.TExtraArrays = json.deserialize(classOf[models.TExtraArrays], js.getBytes(StandardCharsets.UTF_8), js.length)
      back.ai must_=== Array(1, 2, 3)
      back.al must_=== Array(4L, 5L)
      back.ad must_=== Array(1.5, 2.5)
      back.af must_=== Array(1.5f)
      back.ash must_=== Array(7.toShort)
      back.ab must_=== Array[Byte](1, 2, 3)
      back.abo must_=== Array(true, false)
      back.optArr must beSome(Array(9))
      back.lf must_=== List(1.5f)

      // null arrays
      val nulls = new models.TExtraArrays(null, null, null, null, null, null, null, None, null)
      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(nulls, os2)
      val js2 = new String(os2.toByteArray(), StandardCharsets.UTF_8)
      js2 must contain("\"ai\":null")
      js2 must contain("\"optArr\":null")
      val back2: models.TExtraArrays = json.deserialize(classOf[models.TExtraArrays], js2.getBytes(StandardCharsets.UTF_8), js2.length)
      back2.ai must beNull
      back2.optArr must beNone

      // minimal serialization omits nulls — but None options are written as null,
      // exactly like the runtime analyzer does
      val os3 = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(nulls, os3)
      new String(os3.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"optArr\":null}"
    }

    "round-trip String arrays through the ArrayAnalyzer delegate" >> {
      json.tryFindReader(classOf[models.TArrayString]).getClass.getSimpleName must_=== "TArrayStringReader"

      val ts = new models.TArrayString(Array("a", "b"))
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(ts, os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"xs":["a","b"]}"""

      val back: models.TArrayString = json.deserialize(classOf[models.TArrayString], os.toByteArray(), os.size())
      back.xs must_=== Array("a", "b")
    }

    "wire mixins through generated MixinDescriptions" >> {
      // the trait resolves to the generated wiring, not runtime reflection
      json.tryFindReader(classOf[models.TShape]).getClass.getSimpleName must_=== "StrictReader"
      json.tryFindWriter(classOf[models.TShape]).getClass.getSimpleName must_=== "MixinDescription"

      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TDrawing("sketch", new models.TCircle(2)), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"shape\":{\"$type\":\"com.dslplatform.json.codegen.models.TCircle\",\"radius\":2}")

      val back: models.TDrawing = json.deserialize(classOf[models.TDrawing], os.toByteArray(), os.size())
      back must_=== new models.TDrawing("sketch", new models.TCircle(2))

      // $type survives minimal serialization even when every field is omitted
      val os2 = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(new models.TDrawing("s", new models.TCircle(0)), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"name\":\"s\",\"shape\":{\"$type\":\"com.dslplatform.json.codegen.models.TCircle\"}}"
    }

    "round-trip mixin participants with delegates, dual formats and hierarchies" >> {
      // participant with a nested-class delegate: its factory resolved the delegate at configure time
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TDrawing("p", new models.TPoint(new models.TColor(1, 2, 3), 4)), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"$type\":\"com.dslplatform.json.codegen.models.TPoint\"")
      js must contain("\"color\":{\"r\":1,\"g\":2,\"b\":3}")

      val back: models.TDrawing = json.deserialize(classOf[models.TDrawing], os.toByteArray(), os.size())
      back.shape must_=== new models.TPoint(new models.TColor(1, 2, 3), 4)

      // dual-format participant, object form
      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TDrawing("r", new models.TRect(3, 4)), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must contain("\"shape\":{\"$type\":\"com.dslplatform.json.codegen.models.TRect\",\"w\":3,\"h\":4}")
      val back2: models.TDrawing = json.deserialize(classOf[models.TDrawing], os2.toByteArray(), os2.size())
      back2.shape must_=== new models.TRect(3, 4)

      // the dual participant is also readable in array form
      val arr = """{"name":"r","shape":["com.dslplatform.json.codegen.models.TRect",3,4]}"""
      val back3: models.TDrawing = jsonAllowArrays.deserialize(classOf[models.TDrawing], arr.getBytes(StandardCharsets.UTF_8), arr.length)
      back3.shape must_=== new models.TRect(3, 4)

      // abstract hierarchy: implementations match transitively (TDog joins both wirings)
      val os3 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TZoo(new models.TDog("rex", 5)), os3)
      val js3 = new String(os3.toByteArray(), StandardCharsets.UTF_8)
      js3 must contain("\"animal\":{\"$type\":\"com.dslplatform.json.codegen.models.TDog\",\"name\":\"rex\",\"bark\":5}")
      val back4: models.TZoo = json.deserialize(classOf[models.TZoo], os3.toByteArray(), os3.size())
      back4.animal must_=== new models.TDog("rex", 5)

      // TDog is dispatchable through the trait wiring as well
      val os4 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TDrawing("a", new models.TDog("rex", 5)), os4)
      new String(os4.toByteArray(), StandardCharsets.UTF_8) must contain("\"$type\":\"com.dslplatform.json.codegen.models.TDog\"")
    }

    "reject unknown and missing $type in mixin payloads" >> {
      val unknown = """{"name":"x","shape":{"$type":"com.dslplatform.json.codegen.models.TGhost","radius":1}}"""
      try {
        json.deserialize(classOf[models.TDrawing], unknown.getBytes(StandardCharsets.UTF_8), unknown.length)
        sys.error("expected a ConfigurationException")
      } catch {
        case e: ConfigurationException => e.getMessage must contain("Unable to find decoder")
      }

      val missing = """{"name":"x","shape":{"radius":1}}"""
      parseError(classOf[models.TDrawing], missing) must contain("$type")

      // a real class with a registered converter, just outside the mixin's implementation
      // set, is rejected identically — $type selects among registered implementations and
      // never resolves or loads classes
      val outside = """{"name":"x","shape":{"$type":"com.dslplatform.json.codegen.models.TColor","x":1}}"""
      try {
        json.deserialize(classOf[models.TDrawing], outside.getBytes(StandardCharsets.UTF_8), outside.length)
        sys.error("expected a ConfigurationException")
      } catch {
        case e: ConfigurationException => e.getMessage must contain("Unable to find decoder")
      }
      // sanity: TColor itself is fully serializable in the same instance
      json.tryFindReader(classOf[models.TColor]).getClass.getSimpleName must_=== "TColorReader"
    }

    "wire participants nested inside an object (stable path references)" >> {
      // the inner-class participant stays skipped — the trait wires the object-nested one
      json.tryFindReader(classOf[models.TNestedMixin]).getClass.getSimpleName must_=== "StrictReader"
      implicit val j: DslJson[_] = json
      val dj = new DslJsonScala(j)
      val os = new java.io.ByteArrayOutputStream()
      dj.encode[models.TNestedMixin](new models.TNestedHolder.TObjNested(1), os)
      // the wire name is the binary name with '$' normalized to '.' (FormatDescription)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"$type":"com.dslplatform.json.codegen.models.TNestedHolder.TObjNested","a":1}"""
      val back = dj.decode[models.TNestedMixin]("""{"$type":"com.dslplatform.json.codegen.models.TNestedHolder.TObjNested","a":1}""".getBytes(StandardCharsets.UTF_8))
      back.asInstanceOf[models.TNestedHolder.TObjNested].a must_=== 1
    }

    "keep $type off direct concrete serialization and unannotated traits" >> {
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TCircle(7), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"radius\":7}"

      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TLooseImpl(1), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"x\":1}"
    }

    "apply deserializeAs without $type" >> {
      // write-only wiring on the writer side; the target's converter reads the trait
      json.tryFindWriter(classOf[models.TAlias]).getClass.getSimpleName must_=== "MixinWriter"
      json.tryFindReader(classOf[models.TAlias]).getClass.getSimpleName must_=== "TAliasDefaultReader"

      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.THolder("a", new models.TAliasDefault(-123)), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must not contain "$type"
      js must contain("\"i\":{\"y\":-123}")

      val back: models.THolder = json.deserialize(classOf[models.THolder], os.toByteArray(), os.size())
      back.i must_=== new models.TAliasDefault(-123)

      // a non-target implementation serializes with its own fields but reads back as the target
      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.THolder("b", new models.TAliasCustom(7)), os2)
      val js2 = new String(os2.toByteArray(), StandardCharsets.UTF_8)
      js2 must not contain "$type"
      js2 must contain("\"y\":7")
      val back2: models.THolder = json.deserialize(classOf[models.THolder], os2.toByteArray(), os2.size())
      back2.i must_=== new models.TAliasDefault(7)

      // root-level reads of the trait go straight to the target
      val root = """{"y":5}"""
      val r: models.TAlias = json.deserialize(classOf[models.TAlias], root.getBytes(StandardCharsets.UTF_8), root.length)
      r must_=== new models.TAliasDefault(5)
    }

    "apply discriminator and name aliases" >> {
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TKindHolder("h", new models.TKindCircle(2)), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"k\":{\"kind\":\"circle\",\"radius\":2}")

      val back: models.TKindHolder = json.deserialize(classOf[models.TKindHolder], os.toByteArray(), os.size())
      back.k must_=== new models.TKindCircle(2)

      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TKindHolder("r", new models.TKindRect(3, 4)), os2)
      val js2 = new String(os2.toByteArray(), StandardCharsets.UTF_8)
      js2 must contain("\"kind\":\"rect\",\"w\":3,\"h\":4}")

      val back2: models.TKindHolder = json.deserialize(classOf[models.TKindHolder], os2.toByteArray(), os2.size())
      back2.k must_=== new models.TKindRect(3, 4)
    }

    "treat typeSignature = EXCLUDE mixins as write-only" >> {
      json.tryFindWriter(classOf[models.TOut]).getClass.getSimpleName must_=== "MixinWriter"

      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TOutHolder("o", new models.TOutImpl(5)), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must not contain "$type"
      js must contain("\"item\":{\"x\":5}")

      // deserialization is impossible by design — the registered reader fails fast
      val bytes = os.toByteArray()
      try {
        json.deserialize(classOf[models.TOutHolder], bytes, bytes.length)
        sys.error("expected a ConfigurationException")
      } catch {
        case e: ConfigurationException =>
          e.getMessage must contain("Unable to find reader for")
          e.getMessage must contain("write-only")
      }
    }

    "apply class-level discriminator hints" >> {
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.THinted(1, "a"), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must_=== "{\"type\":\"com.dslplatform.json.codegen.models.THinted\",\"x\":1,\"s\":\"a\"}"

      val back: models.THinted = json.deserialize(classOf[models.THinted], os.toByteArray(), os.size())
      back must_=== new models.THinted(1, "a")

      // the hint survives minimal serialization even when every field is omitted
      val os2 = new java.io.ByteArrayOutputStream()
      jsonOmitDefaults.serialize(new models.THintFail(0), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"type\":\"com.dslplatform.json.codegen.models.THintFail\"}"

      // the name alias overrides the hint value
      val os3 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.THintedAlias(5), os3)
      new String(os3.toByteArray(), StandardCharsets.UTF_8) must contain("\"type\":\"custom\",\"x\":5")

      // a shadowing property wins and the hint is not emitted
      val os4 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.THintShadowed("k", 2), os4)
      new String(os4.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"kind\":\"k\",\"x\":2}"

      // FAIL mode consumes the matching hint and rejects a wrong value
      val os5 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.THintFail(1), os5)
      new String(os5.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"type\":\"com.dslplatform.json.codegen.models.THintFail\",\"x\":1}"
      val failBack: models.THintFail = json.deserialize(classOf[models.THintFail], os5.toByteArray(), os5.size())
      failBack must_=== new models.THintFail(1)
      parseError(classOf[models.THintFail], """{"x":1,"type":"nope"}""") must contain("Unknown property detected")

      // a class without properties still round-trips its hint-only object
      val os6 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.THintEmpty(), os6)
      new String(os6.toByteArray(), StandardCharsets.UTF_8) must_=== "{\"type\":\"com.dslplatform.json.codegen.models.THintEmpty\"}"
      json.deserialize(classOf[models.THintEmpty], os6.toByteArray(), os6.size()) must_=== new models.THintEmpty()

      // dual format: the hint belongs to the object form; the array form stays positional
      val os7 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.THintDual(1, 2), os7)
      val js7 = new String(os7.toByteArray(), StandardCharsets.UTF_8)
      js7 must_=== "{\"type\":\"com.dslplatform.json.codegen.models.THintDual\",\"x\":1,\"y\":2}"
      val objBack: models.THintDual = json.deserialize(classOf[models.THintDual], os7.toByteArray(), os7.size())
      objBack must_=== new models.THintDual(1, 2)
      val arr = """[3,4]"""
      jsonAllowArrays.deserialize(classOf[models.THintDual], arr.getBytes(StandardCharsets.UTF_8), arr.length) must_=== new models.THintDual(3, 4)
    }

    "serve case object participants with MODULE$ identity" >> {
      // the wire form of a case object is {} plus the $type dispatch entry; the $type
      // name is the stripped binary name (no trailing '$')
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TPurse("wallet", models.TCents), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_===
        """{"label":"wallet","coin":{"$type":"com.dslplatform.json.codegen.models.TCents"}}"""

      val back: models.TPurse = json.deserialize(classOf[models.TPurse], os.toByteArray(), os.size())
      back.label must_=== "wallet"
      // MODULE$ identity — the singleton itself, not a constructed copy
      (back.coin eq models.TCents) must beTrue

      // the name alias overrides the stripped binary name
      val os2 = new java.io.ByteArrayOutputStream()
      json.serialize(new models.TPurse("pocket", models.TPenny), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must contain("\"$type\":\"penny\"")
      val back2: models.TPurse = json.deserialize(classOf[models.TPurse], os2.toByteArray(), os2.size())
      (back2.coin eq models.TPenny) must beTrue
    }

    "round-trip a standalone case object" >> {
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(models.TToken, os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== "{}"

      val root = "{}"
      val back: models.TToken.type =
        json.deserialize(classOf[models.TToken.type], root.getBytes(StandardCharsets.UTF_8), root.length)
      (back eq models.TToken) must beTrue
    }

    "round-trip Java enums and sealed-trait enums" >> {
      // the contract: Java enums need the composed Java baseline; sealed-trait enums ship with the Scala config
      json.tryFindReader(classOf[java.time.DayOfWeek]) must beNull
      (json.tryFindReader(classOf[models.TStatus]) != null) must beTrue
      jsonJavaEnums.tryFindReader(classOf[models.TEnumHolder]).getClass.getSimpleName must_=== "TEnumHolderReader"

      val os = new java.io.ByteArrayOutputStream()
      jsonJavaEnums.serialize(new models.TEnumHolder("x", java.time.DayOfWeek.MONDAY, models.TStatus.ACTIVE, models.TNamedStatus.OK), os)
      val js = new String(os.toByteArray(), StandardCharsets.UTF_8)
      js must contain("\"day\":\"MONDAY\"")
      js must contain("\"status\":\"ACTIVE\"")
      js must contain("\"named\":\"OK\"")

      val back: models.TEnumHolder = jsonJavaEnums.deserialize(classOf[models.TEnumHolder], os.toByteArray(), os.size())
      back must_=== new models.TEnumHolder("x", java.time.DayOfWeek.MONDAY, models.TStatus.ACTIVE, models.TNamedStatus.OK)
    }

    "lists every generated converter in the service file" >> {
      // one Configuration per emitted converter, names matching the emitted sources
      val file = new File(serviceFile, "META-INF/services/com.dslplatform.json.Configuration")
      file.exists must beTrue
      val lines = scala.io.Source.fromFile(file, "UTF-8").getLines().filter(_.nonEmpty).toList
      lines must not be empty
      lines must contain("com.dslplatform.json.codegen.models._TAll_DslJsonConverter")
      // nothing stale, nothing invented, no converter left unlisted
      val sources = listScala(generatedSources).map(_.getAbsolutePath).toSet
      val unresolved = lines.filterNot(name => sources.exists(_.endsWith(name.replace('.', File.separatorChar) + ".scala")))
      unresolved must beEmpty
      lines.length must_=== sources.count(_.endsWith("_DslJsonConverter.scala"))
    }

    "skip @CompiledJson Java enums instead of extracting them" >> {
      // the scan must not choke on an annotated enum and must not emit a converter for it —
      // Java enums are served by the runtime EnumAnalyzer baseline or by the Java annotation
      // processor (which does emit enum converters), never by this codegen
      val tmp = Files.createTempDirectory("dsljson-enum-guard").toFile
      Main.main(Array(tmp.getAbsolutePath, testClassesDir.getAbsolutePath) ++ scanAll)
      val generated = listScala(tmp).map(_.getName)
      generated.exists(_.contains("TJavaAnnotatedEnum")) must beFalse
      // generation continued past the enum
      generated.exists(_.contains("TEnumHolder")) must beTrue
    }
  }

  "generated generic converters" >> {
    "are discovered through parameterized lookups" >> {
      val pt = Generics.makeParameterizedType(classOf[models.TGenBox[_]], classOf[java.lang.Integer])
      json.tryFindReader(pt).getClass.getSimpleName must_=== "TObjectFormatConverter"
      json.tryFindWriter(pt).getClass.getSimpleName must_=== "TObjectFormatConverter"
    }

    "round-trip a bare type parameter via the TypeTag consumer path" >> {
      implicit val j: DslJson[_] = json
      val dj = new DslJsonScala(j)
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(models.TGenBox(42), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"value":42}"""
      val back = dj.decode[models.TGenBox[Int]]("""{"value":42}""".getBytes(StandardCharsets.UTF_8))
      back.value must_=== 42
    }

    "round-trip List[T] and a reflective ctor default" >> {
      implicit val j: DslJson[_] = json
      val dj = new DslJsonScala(j)
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(models.TGenPage(List(1, 2)), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"items":[1,2],"size":1}"""
      val back = dj.decode[models.TGenPage[Int]]("""{"items":[3]}""".getBytes(StandardCharsets.UTF_8))
      back.items must_=== List(3)
      // the missing property falls back to the reflectively-read ctor default
      back.size must_=== 1
    }

    "omit primitive defaults under skipDefaultValues" >> {
      // the omit condition compares against the type's zero init (existing codegen
      // semantics), not the ctor default — size = 0 is omitted, 1 and 2 are written
      implicit val j: DslJson[_] = jsonOmitDefaults
      val dj = new DslJsonScala(j)
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(models.TGenPage(List(1), 0), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"items":[1]}"""
      val os2 = new java.io.ByteArrayOutputStream()
      dj.encode(models.TGenPage(List(1), 2), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== """{"items":[1],"size":2}"""
    }

    "handle multiple type parameters" >> {
      implicit val j: DslJson[_] = json
      val dj = new DslJsonScala(j)
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(models.TGenPair("a", 2, "n"), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"first":"a","second":2,"name":"n"}"""
      val back = dj.decode[models.TGenPair[String, Int]]("""{"first":"a","second":2,"name":"n"}""".getBytes(StandardCharsets.UTF_8))
      back.first must_=== "a"
      back.second must_=== 2
      back.name must_=== "n"
    }

    "handle Option[T] and Map[String, T]" >> {
      implicit val j: DslJson[_] = json
      val dj = new DslJsonScala(j)
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(models.TGenMixed(5, List(1, 2), None, Map("k" -> 3)), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"value":5,"items":[1,2],"maybe":null,"mapping":{"k":3}}"""
      val back = dj.decode[models.TGenMixed[Int]]("""{"value":5,"items":[1,2],"maybe":null,"mapping":{"k":3}}""".getBytes(StandardCharsets.UTF_8))
      back.value must_=== 5
      back.items must_=== List(1, 2)
      back.maybe must beNone
      back.mapping must_=== Map("k" -> 3)
      val os2 = new java.io.ByteArrayOutputStream()
      dj.encode(models.TGenMixed("s", Nil, Some("x"), Map.empty[String, String]), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== """{"value":"s","items":[],"maybe":"x","mapping":{}}"""
    }

    "resolve nested TypeParam delegates" >> {
      implicit val j: DslJson[_] = json
      val dj = new DslJsonScala(j)
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(models.TGenHolder(models.TGenBox(7)), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"inner":{"value":7}}"""
      val back = dj.decode[models.TGenHolder[Int]]("""{"inner":{"value":7}}""".getBytes(StandardCharsets.UTF_8))
      back.inner.value must_=== 7
    }

    "resolve concrete-argument nested generics in non-generic classes" >> {
      implicit val j: DslJson[_] = json
      val dj = new DslJsonScala(j)
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(models.TGenWrapper(models.TGenBox(1), models.TGenBox("s")), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"concrete":{"value":1},"other":{"value":"s"}}"""
      val back = dj.decode[models.TGenWrapper]("""{"concrete":{"value":1},"other":{"value":"s"}}""".getBytes(StandardCharsets.UTF_8))
      back.concrete.value must_=== 1
      back.other.value must_=== "s"
      val os2 = new java.io.ByteArrayOutputStream()
      dj.encode(models.TGenConsumer(models.TGenBox(1), models.TGenPage(List("a"))), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== """{"box":{"value":1},"page":{"items":["a"],"size":1}}"""
    }

    "seed reflective ctor defaults, including a bare-T null default" >> {
      implicit val j: DslJson[_] = json
      val dj = new DslJsonScala(j)
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(models.TGenDefault[String](null, 5), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"value":null,"count":5}"""
      val back = dj.decode[models.TGenDefault[String]]("""{"count":2}""".getBytes(StandardCharsets.UTF_8))
      back.value must beNull
      back.count must_=== 2
      val os2 = new java.io.ByteArrayOutputStream()
      dj.encode(models.TGenDefault("x", 3), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== """{"value":"x","count":3}"""
    }

    "keep non-deterministic ctor defaults fresh per parse" >> {
      implicit val j: DslJson[_] = json
      // the generated factory converter must serve this — runtime reflection would also
      // produce fresh values, so pin the path before asserting the semantics
      val pt = Generics.makeParameterizedType(classOf[models.TGenNonce[_]], classOf[java.lang.Integer])
      json.tryFindReader(pt).getClass.getSimpleName must_=== "TObjectFormatConverter"
      val dj = new DslJsonScala(j)
      val a = dj.decode[models.TGenNonce[Int]]("""{"xs":[1,2]}""".getBytes(StandardCharsets.UTF_8))
      val b = dj.decode[models.TGenNonce[Int]]("""{"xs":[3]}""".getBytes(StandardCharsets.UTF_8))
      a.xs must_=== List(1, 2)
      b.xs must_=== List(3)
      // the UUID default is re-evaluated per parse — not frozen at converter construction
      (a.nonce != null) must beTrue
      (b.nonce != null) must beTrue
      (a.nonce != b.nonce) must beTrue
      java.util.UUID.fromString(a.nonce) // throws IllegalArgumentException on malformed
      java.util.UUID.fromString(b.nonce)
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(a, os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must contain(s""""nonce":"${a.nonce}"""")
    }

    "round-trip generic plain classes through setter assignment" >> {
      implicit val j: DslJson[_] = json
      val pt = Generics.makeParameterizedType(classOf[models.TGenPlain[_]], classOf[java.lang.Integer])
      json.tryFindReader(pt).getClass.getSimpleName must_=== "TObjectFormatConverter"
      json.tryFindWriter(pt).getClass.getSimpleName must_=== "TObjectFormatConverter"
      val dj = new DslJsonScala(j)
      val p = new models.TGenPlain[Int]
      p.v = 42
      p.n = 7
      p.items = List(1, 2)
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(p, os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"v":42,"n":7,"items":[1,2]}"""
      // plain classes never infer mandatory — a missing property keeps its initializer
      val back = dj.decode[models.TGenPlain[Int]]("""{"v":9,"items":[3]}""".getBytes(StandardCharsets.UTF_8))
      back.v must_=== 9
      back.n must_=== 0
      back.items must_=== List(3)
    }

    "round-trip arrays of type parameters" >> {
      implicit val j: DslJson[_] = json
      val dj = new DslJsonScala(j)

      // reference element: the typed Any-instantiation path (their arrays are Object[] subtypes)
      val pt = Generics.makeParameterizedType(classOf[models.TGenArray[_]], classOf[java.lang.Integer])
      json.tryFindReader(pt).getClass.getSimpleName must_=== "TObjectFormatConverter"
      json.tryFindWriter(pt).getClass.getSimpleName must_=== "TObjectFormatConverter"

      val boxed = new models.TGenArray[java.lang.Integer](Array[java.lang.Integer](1, 2))
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(boxed, os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"arr":[1,2]}"""

      val back = dj.decode[models.TGenArray[java.lang.Integer]]("""{"arr":[3,4]}""".getBytes(StandardCharsets.UTF_8))
      back.arr must_=== Array[java.lang.Integer](3, 4)

      // primitive element: int[] fails the typed constructor's checkcast (Object[]) — the
      // converter constructs reflectively through the erased constructor instead
      val ptInt = Generics.makeParameterizedType(classOf[models.TGenArray[_]], java.lang.Integer.TYPE)
      json.tryFindReader(ptInt).getClass.getSimpleName must_=== "TObjectFormatConverter"

      val prim = dj.decode[models.TGenArray[Int]]("""{"arr":[5,6]}""".getBytes(StandardCharsets.UTF_8))
      prim.arr must_=== Array(5, 6)
      prim.arr.getClass.getName must_=== "[I"

      val os2 = new java.io.ByteArrayOutputStream()
      dj.encode(new models.TGenArray[Int](Array(7, 8)), os2)
      new String(os2.toByteArray(), StandardCharsets.UTF_8) must_=== """{"arr":[7,8]}"""
    }

    "round-trip converters on type parameters" >> {
      implicit val j: DslJson[_] = json
      val pt = Generics.makeParameterizedType(classOf[models.TGenConv[_]], classOf[java.lang.String])
      json.tryFindReader(pt).getClass.getSimpleName must_=== "TObjectFormatConverter"
      json.tryFindWriter(pt).getClass.getSimpleName must_=== "TObjectFormatConverter"

      // runtime-value semantics: the generation-time-fixed converter serves the manifest's
      // value — ReversedString reverses in both directions
      val dj = new DslJsonScala(j)
      val m = dj.decode[models.TGenConv[String]]("""{"value":"avaJ"}""".getBytes(StandardCharsets.UTF_8))
      m.value must_=== "Java"
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(m, os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"value":"avaJ"}"""
    }

    "keep ignored type parameters off the wire" >> {
      implicit val j: DslJson[_] = json
      val dj = new DslJsonScala(j)
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(models.TGenPhantom(5, "hidden"), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"x":5}"""
      val back = dj.decode[models.TGenPhantom[Int]]("""{"x":6}""".getBytes(StandardCharsets.UTF_8))
      back.x must_=== 6
    }

    "coerce nullable = false on widened collections" >> {
      implicit val j: DslJson[_] = json
      val dj = new DslJsonScala(j)
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(models.TGenNullable[String](null, null), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"items":[],"value":null}"""
      val back = dj.decode[models.TGenNullable[String]]("""{"items":null,"value":null}""".getBytes(StandardCharsets.UTF_8))
      back.items must beEmpty
      back.value must beNull
    }

    "fall back to runtime reflection for skipped generics" >> {
      // raw class lookup: the factory's Object-args path is gated off (no Object converter
      // is registered by default), so the runtime analyzer takes over
      (json.tryFindReader(classOf[models.TGenBox[_]]) != null) must beTrue
      // generic mixin participants are gated under bare settings (no Object converter),
      // so the trait stays unregistered and the raw-class lookup falls to the runtime
      (json.tryFindReader(classOf[models.TGenImpl[_]]) != null) must beTrue
      json.tryFindReader(classOf[models.TGenMixin]) must beNull
    }

    "round-trip the ARRAY-format generic through its factory converter" >> {
      implicit val j: DslJson[_] = json
      val dj = new DslJsonScala(j)
      // ARRAY-only generics serve the array converter directly — positional wire form
      (json.tryFindReader(Generics.makeParameterizedType(classOf[models.TGenArr[_]], classOf[java.lang.Integer])) != null) must beTrue
      val back = dj.decode[models.TGenArr[Int]]("[[1,2]]".getBytes(StandardCharsets.UTF_8))
      back.items must_=== List(1, 2)
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(new models.TGenArr[Int](List(3, 4)), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== "[[3,4]]"
    }

    "round-trip the dual-format generic in both formats" >> {
      implicit val j: DslJson[_] = json
      val dj = new DslJsonScala(j)
      // the factory serves a per-manifest FormatDescription dispatching on '{' / '['
      val obj = dj.decode[models.TGenDual[Int]]("""{"v":1,"n":2}""".getBytes(StandardCharsets.UTF_8))
      obj.v must_=== 1
      obj.n must_=== 2
      val arr = dj.decode[models.TGenDual[Int]]("[1,2]".getBytes(StandardCharsets.UTF_8))
      arr.v must_=== 1
      arr.n must_=== 2
      // writes go to the primary (object) format
      val os = new java.io.ByteArrayOutputStream()
      dj.encode(new models.TGenDual[Int](1, 2), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"v":1,"n":2}"""
    }

    "use the converter's JSON_DEFAULT instead of the type default" >> {
      // missing property: the var init carries JSON_DEFAULT (42) into construction
      val js = """{"other":"x"}"""
      val back: models.TConvDefault = json.deserialize(classOf[models.TConvDefault], js.getBytes(StandardCharsets.UTF_8), js.length)
      back.n must_=== "42"
      // a present value reads through the converter
      val js3 = """{"n":"7","other":"z"}"""
      val back3: models.TConvDefault = json.deserialize(classOf[models.TConvDefault], js3.getBytes(StandardCharsets.UTF_8), js3.length)
      back3.n must_=== "7"
      // and serialization writes through the converter
      val os = new java.io.ByteArrayOutputStream()
      json.serialize(back3, os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must contain("\"n\":\"7\"")
    }

    "wire generic mixins with erased (Object-filled) participants" >> {
      // the runtime chain provides the Object converters the erased participant needs;
      // under bare settings the participant drops out and the trait stays unregistered
      jsonRuntime.tryFindReader(classOf[models.TGenMixin]).getClass.getSimpleName must_=== "StrictReader"
      jsonRuntime.tryFindWriter(classOf[models.TGenMixin]).getClass.getSimpleName must_=== "MixinDescription"
      implicit val j: DslJson[_] = jsonRuntime
      val dj = new DslJsonScala(j)
      val os = new java.io.ByteArrayOutputStream()
      dj.encode[models.TGenMixin](new models.TGenImpl[Int](1), os)
      new String(os.toByteArray(), StandardCharsets.UTF_8) must_=== """{"$type":"com.dslplatform.json.codegen.models.TGenImpl","v":1}"""
      val back = dj.decode[models.TGenMixin]("""{"$type":"com.dslplatform.json.codegen.models.TGenImpl","v":1}""".getBytes(StandardCharsets.UTF_8))
      // erased values: v arrives as the Object reader materializes it (integers are Long —
      // NumberConverter.deserializeNumber never narrows), the instance is the raw class
      back.asInstanceOf[models.TGenImpl[Any]].v must_=== 1L
    }
  }

  private def serializeError(obj: Any): String = {
    val os = new java.io.ByteArrayOutputStream()
    try {
      json.serialize(obj, os)
      sys.error("expected a ConfigurationException")
    } catch {
      case e: ConfigurationException => e.getMessage
    }
  }

  private def parseError(cls: Class[_], js: String): String = {
    val bytes = js.getBytes(StandardCharsets.UTF_8)
    try {
      json.deserialize(cls, bytes, bytes.length)
      sys.error(s"expected a ParsingException for $js")
    } catch {
      case e: ParsingException => e.getMessage
    }
  }

  private def listScala(dir: File): Seq[File] =
    Option(dir.listFiles()).getOrElse(Array.empty).flatMap { f =>
      if (f.isDirectory) listScala(f)
      else if (f.getName.endsWith(".scala")) Seq(f)
      else Seq.empty
    }.toSeq

  private def compile(sources: Seq[File], cp: String, out: File): Unit = {
    val settings = new Settings()
    settings.classpath.value = cp
    settings.outputDirs.setSingleOutput(out.getAbsolutePath)
    // the generator writes UTF-8; pin the same encoding for the compiler so the run does not
    // depend on the platform default charset (a C/POSIX locale is not UTF-8 on JDK 17)
    settings.encoding.value = "UTF-8"
    val global = new Global(settings)
    val run = new global.Run
    run.compile(sources.map(_.getAbsolutePath).toList)
    if (global.reporter.hasErrors) sys.error("generated sources failed to compile")
  }
}

case class TReaderOnly(str: String, i: Int)
