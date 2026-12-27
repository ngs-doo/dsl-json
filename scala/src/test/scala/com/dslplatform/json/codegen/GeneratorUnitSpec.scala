package com.dslplatform.json.codegen

import java.io.File

import com.dslplatform.json.DslJson
import org.specs2.mutable.Specification

import scala.reflect.runtime.universe.runtimeMirror

class GeneratorUnitSpec extends Specification {
  private val mirror = runtimeMirror(getClass.getClassLoader)

  private def in(fullName: String): FieldKind = FieldKind.Inline(InlineTable.find(fullName).get)

  private def testClassesDir: File =
    new File(classOf[models.TAll].getProtectionDomain.getCodeSource.getLocation.toURI)

  private def shapeOf(cls: Class[_]) = ModelShape.extract(mirror, cls)

  /** Models carrying external annotations — every family defaults OFF, so these opt in */
  private def shapeOfScanning(cls: Class[_]) = ModelShape.extract(mirror, cls, scan = ScanOptions.All)

  "ClassFileScanner" >> {
    "finds all annotated classes in class files" >> {
      val found = ClassFileScanner.scan(Seq(testClassesDir))
      found must contain("com.dslplatform.json.codegen.models.TAll")
      found must contain("com.dslplatform.json.codegen.models.TInner")
      found must contain("com.dslplatform.json.codegen.models.TUnsupported")
      found must contain("com.dslplatform.json.codegen.models.TColl")
      found must contain("com.dslplatform.json.codegen.models.TAttr")
      found must contain("com.dslplatform.json.codegen.models.TPlain")
      found must contain("com.dslplatform.json.codegen.models.TShape")
      // creator discovery is off by default: the companion of a creator-only class is not found
      found must not contain "com.dslplatform.json.codegen.models.TCreatorOnlyModel$"
      // opting Jackson in finds it again — @CompiledJson-annotated classes are unaffected either way
      ClassFileScanner.scan(Seq(testClassesDir), ScanOptions(jackson = true)) must contain("com.dslplatform.json.codegen.models.TCreatorOnlyModel$")
      ClassFileScanner.scan(Seq(testClassesDir), ScanOptions(jackson = true)) must contain("com.dslplatform.json.codegen.models.TAll")
      // JSON-B on its own does not: this creator is Jackson's
      ClassFileScanner.scan(Seq(testClassesDir), ScanOptions(jsonb = true)) must not contain "com.dslplatform.json.codegen.models.TCreatorOnlyModel$"
    }
  }

  "ModelShape" >> {
    "detects mixin candidates" >> {
      ModelShape.isMixin(mirror, classOf[models.TShape]) must beTrue
      ModelShape.isMixin(mirror, classOf[models.TAnimal]) must beTrue
      ModelShape.isMixin(mirror, classOf[models.TCircle]) must beFalse
      ModelShape.isMixin(mirror, classOf[models.TLooseTrait]) must beFalse // unannotated
    }

    "classifies discovered mixins as delegates" >> {
      val shape = ModelShape.extract(mirror, classOf[models.TDrawing], None, Set(classOf[models.TShape]))
        .getOrElse(sys.error("expected a shape"))
      shape.fields.find(_.name == "shape").get.kind must_=== FieldKind.Delegate("com.dslplatform.json.codegen.models.TShape")
      // without the mixin set the trait stays abstract — the field is kept as a
      // runtime-resolved delegate preserving the trait type (Java never drops unknown
      // types from the wire contract)
      val noMixin = ModelShape.extract(mirror, classOf[models.TDrawing], None).getOrElse(sys.error("expected a shape"))
      noMixin.fields.find(_.name == "shape").get.kind must_=== FieldKind.LazyNested("com.dslplatform.json.codegen.models.TShape")
    }

    "matches mixin implementations transitively" >> {
      ModelShape.implements(classOf[models.TShape], classOf[models.TCircle]) must beTrue
      ModelShape.implements(classOf[models.TShape], classOf[models.TDog]) must beTrue // via TAnimal
      ModelShape.implements(classOf[models.TAnimal], classOf[models.TDog]) must beTrue
      ModelShape.implements(classOf[models.TShape], classOf[models.TLooseImpl]) must beFalse
      ModelShape.implements(classOf[models.TAnimal], classOf[models.TCircle]) must beFalse
    }

    "reads mixin annotation options" >> {
      ModelShape.mixinOptions(mirror, classOf[models.TAlias]).deserializeAs.map(_.replace('/', '.').replace('$', '.')) must beSome("com.dslplatform.json.codegen.models.TAliasDefault")
      ModelShape.mixinOptions(mirror, classOf[models.TKind]).discriminator must beSome("kind")
      ModelShape.mixinOptions(mirror, classOf[models.TOut]).typeSignature must beSome("EXCLUDE")
      ModelShape.mixinOptions(mirror, classOf[models.TShape]).typeSignature must beNone
      shapeOf(classOf[models.TKindCircle]).get.deserializeName must beSome("circle")
    }

    "classifies Java enums and sealed-trait enums as delegates" >> {
      val shape = shapeOf(classOf[models.TEnumHolder]).getOrElse(sys.error("expected a shape"))
      shape.fields.find(_.name == "day").get.kind must_=== FieldKind.Delegate("java.time.DayOfWeek")
      shape.fields.find(_.name == "status").get.kind must_=== FieldKind.Delegate("com.dslplatform.json.codegen.models.TStatus")
      shape.fields.find(_.name == "named").get.kind must_=== FieldKind.Delegate("com.dslplatform.json.codegen.models.TNamedStatus")
    }

    "detects enum-pattern traits" >> {
      ModelShape.isSealedTraitEnum(mirror, classOf[models.TStatus]) must beTrue
      ModelShape.isSealedTraitEnum(mirror, classOf[models.TNamedStatus]) must beTrue
      ModelShape.isSealedTraitEnum(mirror, classOf[models.TShape]) must beFalse // not sealed
      ModelShape.isSealedTraitEnum(mirror, classOf[models.TCircle]) must beFalse // case class
    }

    "extracts the full case class shape with types" >> {
      val shape = shapeOf(classOf[models.TAll]).getOrElse(sys.error("expected a shape"))
      shape.binaryName must_=== "com.dslplatform.json.codegen.models.TAll"
      shape.packageName must_=== "com.dslplatform.json.codegen.models"
      shape.isCase must beTrue
      shape.fields.map(_.name) must_=== Seq("i", "l", "d", "b", "s", "o", "oi", "n")
      val tInner = shapeOf(classOf[models.TInner]).get
      shape.fields.map(_.kind) must_=== Seq(
        in("scala.Int"),
        in("scala.Long"),
        in("scala.Double"),
        in("scala.Boolean"),
        in("java.lang.String"),
        FieldKind.Option(in("java.lang.String")),
        FieldKind.Option(in("scala.Int")),
        FieldKind.Nested("com.dslplatform.json.codegen.models.TInner", tInner))
    }

    "extracts collection and map shapes" >> {
      val shape = shapeOf(classOf[models.TColl]).getOrElse(sys.error("expected a shape"))
      val tInner = shapeOf(classOf[models.TInner]).get
      shape.fields.map(_.kind) must_=== Seq(
        FieldKind.Collection(in("java.lang.String"), "scala.collection.immutable.List"),
        FieldKind.Collection(FieldKind.Nested("com.dslplatform.json.codegen.models.TInner", tInner), "scala.collection.immutable.List"),
        FieldKind.Collection(in("scala.Int"), "scala.collection.immutable.Vector"),
        FieldKind.Collection(in("java.lang.String"), "scala.collection.immutable.Set"),
        FieldKind.Map2(in("java.lang.String"), in("scala.Int")),
        FieldKind.Collection(in("java.lang.String"), "scala.collection.mutable.ArrayBuffer"),
        FieldKind.Collection(FieldKind.Option(in("java.lang.String")), "scala.collection.immutable.List"),
        FieldKind.ArrayOf(in("java.lang.String")))
    }

    "classifies existential container arguments as Object delegates" >> {
      val exDelegate = FieldKind.Delegate("java.lang.Object", existential = true)
      val w = shapeOf(classOf[models.TWilder]).getOrElse(sys.error("expected a shape"))
      w.fields.map(_.kind) must_=== Seq(FieldKind.Collection(exDelegate, "scala.collection.immutable.List"))
      // List[Any] is indistinguishable from List[_] — same kind (documented semantics)
      val a = shapeOf(classOf[models.TWilderAny]).getOrElse(sys.error("expected a shape"))
      a.fields.map(_.kind) must_=== w.fields.map(_.kind)
      // Map[_, _] and Array[_] classify their existential arguments alike
      val o = shapeOf(classOf[models.TWilderOther]).getOrElse(sys.error("expected a shape"))
      o.fields.map(_.kind) must_=== Seq(
        FieldKind.Map2(exDelegate, exDelegate),
        FieldKind.ArrayOf(exDelegate))
    }

    "keeps bounded wildcards through their bound as delegates" >> {
      // List[_ <: Number] surfaces as List[Number] — indistinguishable from an explicit
      // bound; the Java processor maps bounded wildcards to their bound and errors
      // gracefully instead — the divergence is documented. The abstract bound is kept as
      // a runtime-resolved delegate preserving the declared type.
      val shape = shapeOf(classOf[models.TWilderBounded]).getOrElse(sys.error("expected a shape"))
      shape.fields.map(_.kind) must_=== Seq(
        FieldKind.Collection(FieldKind.LazyNested("java.lang.Number"), "scala.collection.immutable.List"))
    }

    "reads @JsonAttribute names and alternative names" >> {
      val shape = shapeOf(classOf[models.TAttr]).getOrElse(sys.error("expected a shape"))
      shape.fields.head.jsonName must_=== "custom_name"
      shape.fields.head.altNames must beEmpty
      shape.fields(1).jsonName must_=== "b2"
      shape.fields(1).altNames must_=== Seq("b_alt1", "b_alt2")
    }

    "extracts plain classes with constructor parameters as ctor-bound properties" >> {
      val shape = shapeOf(classOf[models.TPlainCtor]).getOrElse(sys.error("expected a shape"))
      shape.ctorArgs must_=== Seq("n", "s")
      shape.fields.map(f => (f.name, f.mandatory)) must_=== Seq("n" -> true, "s" -> true, "x" -> false)
      // a bare ctor parameter can never receive a value — skipped with a warning
      shapeOf(classOf[models.TPlainBareCtor]) must beNone
      val buf = new java.io.ByteArrayOutputStream
      Console.withErr(new java.io.PrintStream(buf)) { shapeOf(classOf[models.TPlainBareCtor]) }
      new String(buf.toByteArray, "UTF-8") must contain("not properties")
    }

    "extracts plain classes via getter/setter pairs" >> {
      val shape = shapeOf(classOf[models.TPlain]).getOrElse(sys.error("expected a shape"))
      shape.isCase must beFalse
      shape.fields.map(f => (f.name, f.kind)).sortBy(_._1) must_=== Seq(
        "o" -> FieldKind.Option(in("scala.Int")),
        "s" -> in("java.lang.String"),
        "x" -> in("scala.Int")).sortBy(_._1)
    }

    "generates classes with unsupported fields under the default mode, keeping them as delegates" >> {
      // Either is abstract — the field is kept as a runtime-resolved delegate preserving
      // the declared type instead of being dropped from the wire contract
      val shape = shapeOf(classOf[models.TUnsupported]).getOrElse(sys.error("expected a shape"))
      shape.fields.map(f => (f.name, f.kind)) must_=== Seq(
        "x" -> FieldKind.LazyNested("scala.util.Either[Int, java.lang.String]"))
    }

    "retains a probe-unresolvable simple field type as a lazy runtime delegate" >> {
      val bare = new DslJson[Any](new DslJson.Settings[Any]())
      val shape = ModelShape.extract(mirror, classOf[models.THolderUnknown], Some(bare)).getOrElse(sys.error("expected a shape"))
      shape.fields.head.kind must_=== FieldKind.LazyNested("com.dslplatform.json.codegen.models.TUnknownTarget")
      val src = ScalaCodeGenerator.build(shape, "_THolderUnknown_DslJsonConverter")
      src must contain("classOf[com.dslplatform.json.codegen.models.TUnknownTarget]")
      src must contain("lazy val delegateReader")
    }

    "skips factory classes whose factory parameter has no property and no default" >> {
      val buf = new java.io.ByteArrayOutputStream
      val shape = Console.withErr(new java.io.PrintStream(buf)) {
        shapeOfScanning(classOf[models.TFactoryGap])
      }
      shape must beNone
      new String(buf.toByteArray, "UTF-8") must contain("no matching property and no default")
    }

    "keeps abstract-typed fields as runtime-resolved delegates" >> {
      val shape = shapeOf(classOf[models.THoldsAbstract]).getOrElse(sys.error("expected a shape"))
      shape.fields.head.kind must_=== FieldKind.LazyNested("com.dslplatform.json.codegen.models.TAbstractValue")
      val src = ScalaCodeGenerator.build(shape, "_THoldsAbstract_DslJsonConverter")
      src must contain("classOf[com.dslplatform.json.codegen.models.TAbstractValue]")
      src must contain("lazy val delegateReader")
      // ERROR keeps the hard failure (Java's UnknownTypes.ERROR)
      ModelShape.extract(mirror, classOf[models.THoldsAbstract], None, Set.empty, "ERROR") must throwAn[CodegenErrorException]
    }

    "keeps parameterized unknown fields with their full type" >> {
      val shape = shapeOf(classOf[models.THoldsEither]).getOrElse(sys.error("expected a shape"))
      shape.fields.head.kind must_=== FieldKind.LazyNested("scala.util.Either[Int, java.lang.String]")
      val src = ScalaCodeGenerator.build(shape, "_THoldsEither_DslJsonConverter")
      src must contain("classOf[scala.util.Either[Int, java.lang.String]]")
      src must contain("ReadObject[scala.util.Either[Int, java.lang.String]]")
    }

    "recognizes Jackson annotations with @JsonAttribute precedence" >> {
      val shape = shapeOfScanning(classOf[models.TJackson]).getOrElse(sys.error("expected a shape"))
      shape.fields.map(f => (f.jsonName, f.mandatory)) must_=== Seq("renamed" -> false, "c" -> true, "attr" -> false)
      // on plain-class vars the annotations land on the backing field/getter
      val plain = shapeOfScanning(classOf[models.TJacksonPlain]).getOrElse(sys.error("expected a shape"))
      plain.fields.map(_.jsonName) must_=== Seq("viaJackson")
    }

    "ignores external annotations by default — runtime parity" >> {
      // no wire-name override, no ignore, no required: the family is off unless opted in, and
      // the @JsonAttribute name (not an external family) still applies
      val off = shapeOf(classOf[models.TJackson]).getOrElse(sys.error("expected a shape"))
      off.fields.map(f => (f.jsonName, f.mandatory)) must_=== Seq("a" -> false, "b" -> false, "c" -> false, "attr" -> false)
      // on plain classes the Jackson-derived name and the ignore are gone too
      val plainOff = shapeOf(classOf[models.TJacksonPlain]).getOrElse(sys.error("expected a shape"))
      plainOff.fields.map(_.name) must contain("skip")
      plainOff.fields.map(_.jsonName) must not contain "viaJackson"
      // opting in restores them
      shapeOfScanning(classOf[models.TJackson]).map(_.fields.map(_.jsonName)) must beSome(Seq("renamed", "c", "attr"))
    }

    "emits declared names for an unscanned family" >> {
      // with Jackson off the converter uses the Scala names and keeps the @JsonIgnore-annotated
      // property; @JsonAttribute (not an external family) still names its property
      val src = ScalaCodeGenerator.build(shapeOf(classOf[models.TJackson]).getOrElse(sys.error("expected a shape")), "_TJackson_DslJsonConverter")
      src must contain("""writer.writeAscii("\"a\":")""")
      src must not contain "renamed"
      src must contain("""writer.writeAscii("\"b\":")""")
      src must contain("""writer.writeAscii("\"attr\":")""")
      // the same model with the family scanned keeps the Jackson wire names
      val scanned = ScalaCodeGenerator.build(shapeOfScanning(classOf[models.TJackson]).getOrElse(sys.error("expected a shape")), "_TJackson_DslJsonConverter")
      scanned must contain("""writer.writeAscii("\"renamed\":")""")
      scanned must not contain """writer.writeAscii("\"b\":")"""
    }

    "classifies a recursive reference as a lazy delegate instead of skipping" >> {
      // Option(LazyNested(self)) — the nested shape is not extracted, so extraction cannot recurse
      val node = shapeOf(classOf[models.TRecursiveNode]).getOrElse(sys.error("expected a shape"))
      node.fields.find(_.name == "next").map(_.kind) must beSome(
        FieldKind.Option(FieldKind.LazyNested("com.dslplatform.json.codegen.models.TRecursiveNode")))
      // the lazy edge is the back-reference, one level down: A resolves B eagerly, and B's
      // configure needs nothing from A up front
      val a = shapeOf(classOf[models.TMutualA]).getOrElse(sys.error("expected a shape"))
      val bShape = a.fields.find(_.name == "b").get.kind.asInstanceOf[FieldKind.Option].inner
        .asInstanceOf[FieldKind.Nested].shape
      bShape.fields.find(_.name == "a").map(_.kind) must beSome(
        FieldKind.Option(FieldKind.LazyNested("com.dslplatform.json.codegen.models.TMutualA")))
      // a plain-class back-reference: the probe cannot resolve a class still being generated
      val plain = shapeOf(classOf[models.TPlainRecursive]).getOrElse(sys.error("expected a shape"))
      plain.fields.find(_.name == "next").map(_.kind) must beSome(
        FieldKind.LazyNested("com.dslplatform.json.codegen.models.TPlainRecursive"))
      // a non-recursive nested class stays an eagerly extracted Nested delegate
      val all = shapeOf(classOf[models.TAll]).getOrElse(sys.error("expected a shape"))
      all.fields.find(_.name == "n").get.kind.asInstanceOf[FieldKind.Nested].scalaName must_=== "com.dslplatform.json.codegen.models.TInner"
    }

    "emits lazy delegate resolution for a recursive reference" >> {
      val src = ScalaCodeGenerator.build(shapeOf(classOf[models.TRecursiveNode]).getOrElse(sys.error("expected a shape")), "_TRecursiveNode_DslJsonConverter")
      // the reader resolves the recursive delegate on first use
      src must contain("class TRecursiveNodeReader(json: com.dslplatform.json.DslJson[_])")
      src must contain("private lazy val delegateReader0: com.dslplatform.json.JsonReader.ReadObject[Option[com.dslplatform.json.codegen.models.TRecursiveNode]]")
      src must contain("private lazy val delegateWriter0: com.dslplatform.json.JsonWriter.WriteObject[Option[com.dslplatform.json.codegen.models.TRecursiveNode]]")
      // an unresolvable delegate fails loudly instead of NPE-ing mid-parse
      src must contain("ConfigurationException")
      // no gate, no constructor argument
      val configure = src.substring(src.indexOf("override def configure"), src.indexOf("class TRecursiveNodeReader"))
      configure must contain("new TRecursiveNodeReader(json)")
      configure must not contain "tryFindReader"
      // the read/write expressions still reference the delegate by index
      src must contain("next = delegateReader0.read(reader)")
      src must contain("delegateWriter0.write(writer, instance.next)")
    }

    "fails generation for implicitly referenced types under EXPLICIT" >> {
      // a referenced type must carry the annotation itself
      ModelShape.extract(mirror, classOf[models.TRefHolder], usage = AnnotationUsage.Explicit) must throwA[CodegenErrorException]
      // an annotated graph is unaffected, and the default mode extracts the same holder
      ModelShape.extract(mirror, classOf[models.TAll], usage = AnnotationUsage.Explicit) must beSome
      ModelShape.extract(mirror, classOf[models.TRefHolder]) must beSome
    }

    "collects referenced shapes through containers" >> {
      // nested delegates reached directly and through containers, deduplicated
      val holder = shapeOf(classOf[models.TRefHolder]).getOrElse(sys.error("expected a shape"))
      ModelShape.referencedShapes(Seq(holder)).map(_.binaryName) must contain("com.dslplatform.json.codegen.models.TReferencedPlain")
      val all = shapeOf(classOf[models.TAll]).getOrElse(sys.error("expected a shape"))
      ModelShape.referencedShapes(Seq(all)).map(_.binaryName) must contain("com.dslplatform.json.codegen.models.TInner")
      // the roots themselves are included — the caller drops the ones it emits anyway
      ModelShape.referencedShapes(Seq(all)).map(_.binaryName) must contain("com.dslplatform.json.codegen.models.TAll")
      // a recursive field contributes nothing — only the root, which the caller emits anyway
      val node = shapeOf(classOf[models.TRecursiveNode]).getOrElse(sys.error("expected a shape"))
      ModelShape.referencedShapes(Seq(node)).map(_.binaryName) must_=== Seq("com.dslplatform.json.codegen.models.TRecursiveNode")
    }

    "omits the package clause for a default-package model" >> {
      // a bare `package` clause would not compile
      val shape = CaseClassShape(
        binaryName = "TRootModel",
        scalaName = "TRootModel",
        packageName = "",
        fields = Seq(FieldShape("x", "x", Nil, in("scala.Int"))),
        isCase = true)
      val src = ScalaCodeGenerator.build(shape, "_TRootModel_DslJsonConverter")
      src must not contain "package "
      src must startWith("class _TRootModel_DslJsonConverter")
    }

    "emits no imports — library types are written out in full" >> {
      // generated sources carry no import statements at all (the Java processor's output does not
      // either), so there is no import list to keep in step with the shapes and nothing for a
      // -Ywarn-unused/-Xfatal-warnings build to flag
      val shape = shapeOf(classOf[models.TBareStrict]).getOrElse(sys.error("no shape"))
      val src = ScalaCodeGenerator.build(shape, "_X_DslJsonConverter")
      src must not contain "import "
      src must contain("extends com.dslplatform.json.Configuration")
      src must contain("com.dslplatform.json.JsonReader.ReadObject[")
      src must contain("com.dslplatform.json.StringConverter.deserializeNullable")
    }

    "a @JsonConverter target inside a wrapper gets the target type in the delegate lookup" >> {
      // Option[Custom] resolves through the runtime analyzer, so generation emits only the
      // target's type expression — this used to die with "not a delegate type: Custom(...)"
      val registry = ModelShape.buildConverterRegistry(mirror, Seq(classOf[models.JsonbTargetConv]), getClass.getClassLoader)
      val shape = ModelShape.extract(mirror, classOf[models.TAssocWrapped], converterRegistry = registry)
        .getOrElse(sys.error("expected a shape"))
      val src = ScalaCodeGenerator.build(shape, "_TAssocWrapped_DslJsonConverter")
      src must contain("classOf[com.dslplatform.json.codegen.models.JsonbTarget]")
    }

    "records the converter's JSON_DEFAULT as the field default" >> {
      val shape = ModelShape.extract(mirror, classOf[models.TConvDefault], None, Set.empty, "WARNING", getClass.getClassLoader)
        .getOrElse(sys.error("expected a shape"))
      val cu = shape.fields.head.kind.asInstanceOf[FieldKind.Custom]
      cu.defaultValue must beSome("\"42\"")
      // the idiomatic camelCase accessor form: def jsonDefault (val compiles to the same)
      val camel = ModelShape.extract(mirror, classOf[models.TConvCamel], None, Set.empty, "WARNING", getClass.getClassLoader)
        .getOrElse(sys.error("expected a shape"))
      camel.fields.head.kind.asInstanceOf[FieldKind.Custom].defaultValue must beSome("\"7\"")
    }

    "applies the unknown-types mode to unsupported fields" >> {
      // default (WARNING): parameterized unknown fields (Either is abstract) generate as
      // runtime-resolved delegates preserving the type, with a warning
      ModelShape.extract(mirror, classOf[models.TPartialUnknown], None, Set.empty, "WARNING")
        .map(_.fields.map(_.name)) must beSome(Seq("good", "bad"))
      // ALLOW: the same generation, silent (Java's UnknownTypes.ALLOW)
      ModelShape.extract(mirror, classOf[models.TPartialUnknown], None, Set.empty, "ALLOW")
        .map(_.fields.map(_.name)) must beSome(Seq("good", "bad"))
      // ERROR: hard failure
      ModelShape.extract(mirror, classOf[models.TPartialUnknown], None, Set.empty, "ERROR") must throwAn[CodegenErrorException]
    }

    "detects builder-pattern construction" >> {
      val shape = shapeOf(classOf[models.TScalaBuilder]).getOrElse(sys.error("expected a shape"))
      shape.builder.map(b => (b.factory, b.build)) must beSome((Some("builder"), "build"))
      shape.fields.map(_.name) must_=== Seq("x", "s")
      // builder properties are not ctor-mandatory — the builder supplies defaults
      shape.fields.forall(!_.mandatory) must beTrue
    }

    "detects an annotated build method as builder (Java Case A)" >> {
      // no factory method — the @JsonCreator build() inside the companion-nested
      // Builder is the discovery signal; construction emits `new Builder()...build()`
      val shape = shapeOfScanning(classOf[models.TBuilderAnnotatedBuild]).getOrElse(sys.error("expected a shape"))
      shape.builder.map(b => (b.factory, b.build)) must beSome((None, "build"))
      shape.builder.map(_.builderFq) must beSome("com.dslplatform.json.codegen.models.TBuilderAnnotatedBuild.Builder")
      shape.fields.map(_.name) must_=== Seq("x", "s")
    }

    "ignores annotated getters in builder models" >> {
      // the revenj aggregate pattern: trait-internal pseudo-getters marked @JsonIgnore
      // are not JSON properties — they must not require a fluent builder method
      // (TBuilderMissingMethod stays rejected: its unannotated getter has none)
      val shape = shapeOfScanning(classOf[models.TBuilderIgnored]).getOrElse(sys.error("expected a shape"))
      shape.builder.map(b => (b.factory, b.build)) must beSome((Some("builder"), "build"))
      shape.fields.map(_.name) must_=== Seq("a")
    }

    "creator annotations win over builder detection (Java's usesBuilder)" >> {
      // "builder can be invalid, so execute it only when other methods are not
      // available" — an explicit @JsonCreator IS the JSON contract; the incidental
      // builder() companion method must not hijack the class or its ctor rules
      // (the private bare-param primary ctor is exempted the same way)
      val shape = shapeOfScanning(classOf[models.TBuilderCreatorCtor]).getOrElse(sys.error("expected a shape"))
      shape.builder must beNone
      shape.creatorArgs must_=== Seq("a", "b")
    }

    "matches @JsonCreator constructor parameters to properties by name" >> {
      val shape = shapeOfScanning(classOf[models.TCtorCreator]).getOrElse(sys.error("expected a shape"))
      shape.creatorArgs must_=== Seq("a", "b")
      // wire name from the constructor PARAMETER annotation
      val wire = shapeOfScanning(classOf[models.TCtorWireName]).getOrElse(sys.error("expected a shape"))
      wire.fields.map(f => (f.name, f.jsonName)) must_=== Seq(("y", "x"))
    }

    "accepts package-private members reachable from generated code" >> {
      // private[models] — the converter is emitted in the model's package: reachable
      val shape = shapeOf(classOf[models.TReachablePrivate]).getOrElse(sys.error("expected a shape"))
      shape.fields.map(_.name) must contain("r")
    }

    "warns for unreachable members on non-annotated classes" >> {
      shapeOf(classOf[models.TBlockedSetterUnannotated]) must beNone
      val buf = new java.io.ByteArrayOutputStream
      Console.withErr(new java.io.PrintStream(buf)) { shapeOf(classOf[models.TBlockedSetterUnannotated]) }
      new String(buf.toByteArray, "UTF-8") must contain("inaccessible setter")
    }

    "fails generation for @CompiledJson classes with inaccessible members" >> {
      // the error model must not live in the shared test classes — a hard error fails
      // the whole run by design — so compile it in-process against a temp dir
      import scala.tools.nsc.{Global, Settings}
      val tmp = java.nio.file.Files.createTempDirectory("dsljson-errormodel").toFile
      val srcDir = new java.io.File(tmp, "src"); val outDir = new java.io.File(tmp, "classes"); val genDir = new java.io.File(tmp, "gen")
      Seq(srcDir, outDir, genDir).foreach(_.mkdirs())
      val src = new java.io.File(srcDir, "TErrBlocked.scala")
      java.nio.file.Files.write(src.toPath, ("""package errmodel
        |import com.dslplatform.json.CompiledJson
        |@CompiledJson
        |class TErrBlocked {
        |  private var _v: String = _
        |  def v: String = _v
        |  private def v_=(x: String): Unit = { _v = x }
        |}
        |@CompiledJson
        |class TErrPrivateCtor private (val n: Int)
        |@CompiledJson
        |class TErrCreatorMismatch {
        |  var a: Int = 0
        |  @com.fasterxml.jackson.annotation.JsonCreator
        |  def this(zzz: Int) { this(); this.a = zzz }
        |}""".stripMargin).getBytes("UTF-8"))
      val settings = new Settings
      settings.classpath.value = sys.props("java.class.path")
      settings.outputDirs.setSingleOutput(outDir.getAbsolutePath)
      val global = new Global(settings)
      val run = new global.Run
      run.compile(List(src.getAbsolutePath))
      global.reporter.hasErrors must beFalse
      val out = new java.io.ByteArrayOutputStream
      val threw = Console.withOut(new java.io.PrintStream(out)) {
        // the error model's creator constructor is Jackson's — the family must be on for it
        try { Main.main(Array(genDir.getAbsolutePath, outDir.getAbsolutePath, "--jackson=true")); false }
        catch { case _: RuntimeException => true }
      }
      threw must beTrue
      new String(out.toByteArray, "UTF-8") must contain("ERROR")
      new String(out.toByteArray, "UTF-8") must contain("inaccessible setter")
      // a creator constructor parameter without a matching property is the same severity split
      new String(out.toByteArray, "UTF-8") must contain("no matching property")
      new String(out.toByteArray, "UTF-8") must contain("not accessible from generated code")
    }

    "detects @JsonCreator companion factories" >> {
      val shape = shapeOfScanning(classOf[models.TFactoryModel]).getOrElse(sys.error("expected a shape"))
      shape.factory.map(_.methodName) must beSome("fromParts")
      shape.factory.map(_.params.map(p => (p.name, p.wireName))) must beSome(Seq(("a", None), ("b", Some("bName"))))
      // creator-only class: extracted without @CompiledJson, factory attached, ctor-bound val
      val creatorOnly = shapeOfScanning(classOf[models.TCreatorOnlyModel]).getOrElse(sys.error("expected a shape"))
      creatorOnly.factory.map(_.methodName) must beSome("create")
      creatorOnly.ctorArgs must_=== Seq("v")
    }

    "does not look for a creator by default — runtime parity" >> {
      // the runtime finds creators only through Settings.creatorMarker markers
      ModelShape.findFactory(mirror, classOf[models.TCreatorOnlyModel]) must beNone
      ModelShape.findFactory(mirror, classOf[models.TCreatorOnlyModel], ScanOptions(jackson = true)).map(_.methodName) must beSome("create")
      // the default shape keeps the Scala names — the factory's Jackson wire names go with it
      val plain = shapeOf(classOf[models.TFactoryModel]).getOrElse(sys.error("expected a shape"))
      plain.factory must beNone
      plain.fields.map(_.jsonName) must_=== Seq("a", "b")
      val scanning = shapeOfScanning(classOf[models.TFactoryModel]).getOrElse(sys.error("expected a shape"))
      scanning.factory.map(_.methodName) must beSome("fromParts")
    }

    "skips inner classes nested inside a class or trait" >> {
      // nested in an object: the path is stable — extracted
      shapeOf(classOf[models.TNestedHolder.TObjNested]).map(_.fields.map(_.name)) must beSome(Seq("a"))
      // nested in a class: an inner class — generated code cannot reference it
      shapeOf(classOf[models.TClassHolder#TClassInner]) must beNone
      val buf = new java.io.ByteArrayOutputStream
      Console.withErr(new java.io.PrintStream(buf)) { shapeOf(classOf[models.TClassHolder#TClassInner]) }
      new String(buf.toByteArray, "UTF-8") must contain("inner class")
    }

    "warns on stderr when omitting unsupported fields" >> {
      val buf = new java.io.ByteArrayOutputStream
      Console.withErr(new java.io.PrintStream(buf)) {
        shapeOf(classOf[models.TUnsupported])
      }
      new String(buf.toByteArray, "UTF-8") must contain("TUnsupported")
    }
  }

  "ScalaCodeGenerator" >> {
    "emits code covering all supported types" >> {
      val shape = shapeOf(classOf[models.TAll]).get
      val src = ScalaCodeGenerator.build(shape, "_TAll_DslJsonConverter")
      src must contain("class _TAll_DslJsonConverter extends com.dslplatform.json.Configuration")
      src must contain("NumberConverter.deserializeInt(reader)")
      src must contain("NumberConverter.deserializeLong(reader)")
      src must contain("NumberConverter.deserializeDouble(reader)")
      src must contain("BoolConverter.deserialize(reader)")
      src must contain("StringConverter.deserializeNullable(reader)")
      src must contain("var o: Option[String] = None")
      src must contain("var oi: Option[Int] = None")
      src must contain("var n: com.dslplatform.json.codegen.models.TInner = null")
      src must contain("Generics.makeParameterizedType(classOf[Option[_]], classOf[String])")
      src must contain("Generics.makeParameterizedType(classOf[Option[_]], classOf[Int])")
      src must contain("classOf[com.dslplatform.json.codegen.models.TInner]")
      src must contain("new com.dslplatform.json.codegen.models.TAll(i, l, d, b, s, o, oi, n)")
      src must contain("reader.fillName()")
      src must contain("reader.skip()")
      src must contain("private val omitDefaults = json.omitDefaults")
      src must contain("!omitDefaults || instance.i != 0")
      // no constructor defaults → coercion inits and the type-default inits are unchanged
      src must contain("var d: Double = 0.0")
      src must contain("var s: String = null")
    }

    "casts existential containers on write" >> {
      val src = ScalaCodeGenerator.build(shapeOf(classOf[models.TWilder]).get, "_TWilder_DslJsonConverter")
      src must contain("Generics.makeParameterizedType(classOf[scala.collection.immutable.List[_]], classOf[java.lang.Object])")
      src must contain("instance.xs.asInstanceOf[scala.collection.immutable.List[java.lang.Object]]")
      // non-existential delegate writes stay uncast
      val tcoll = ScalaCodeGenerator.build(shapeOf(classOf[models.TColl]).get, "_TColl_DslJsonConverter")
      tcoll must not contain "instance.l.asInstanceOf"
    }

    "initializes defaulted fields from the companion default getters" >> {
      val shape = shapeOf(classOf[models.TDefaults]).getOrElse(sys.error("expected a shape"))
      shape.fields.map(_.defaultGetter) must_=== Seq(
        Some("com.dslplatform.json.codegen.models.TDefaults.apply$default$1"),
        Some("com.dslplatform.json.codegen.models.TDefaults.apply$default$2"),
        Some("com.dslplatform.json.codegen.models.TDefaults.apply$default$3"),
        None)
      // parameters without a constructor default are inferred mandatory
      shape.fields.map(_.mandatory) must_=== Seq(false, false, false, true)
      val src = ScalaCodeGenerator.build(shape, "_TDefaults_DslJsonConverter")
      src must contain("var bd = com.dslplatform.json.codegen.models.TDefaults.apply$default$1")
      src must contain("var s = com.dslplatform.json.codegen.models.TDefaults.apply$default$2")
      src must contain("var l = com.dslplatform.json.codegen.models.TDefaults.apply$default$3")
      src must contain("var req: Int = 0")
      src must contain("var __seen_req = false")
      src must contain("Mandatory property")
      src must not contain "__seen_bd"
    }

    "lets the declared default win over the nullable = false coercion init" >> {
      val shape = shapeOf(classOf[models.TDefaultNullable]).get
      val src = ScalaCodeGenerator.build(shape, "_TDefaultNullable_DslJsonConverter")
      src must contain("var d = com.dslplatform.json.codegen.models.TDefaultNullable.apply$default$1")
    }

    "resolves default getters for inner classes" >> {
      val shape = shapeOf(classOf[models.TInnerHolder.TInnerDef]).getOrElse(sys.error("expected a shape"))
      val src = ScalaCodeGenerator.build(shape, "_TInnerDef_DslJsonConverter")
      src must contain("var x = com.dslplatform.json.codegen.models.TInnerHolder.TInnerDef.apply$default$1")
      src must contain("var y = com.dslplatform.json.codegen.models.TInnerHolder.TInnerDef.apply$default$2")
    }

    "emits custom and alternative names" >> {
      val shape = shapeOf(classOf[models.TAttr]).get
      val src = ScalaCodeGenerator.build(shape, "_TAttr_DslJsonConverter")
      // expected constants: FNV-1a-32 over UTF-8 wire names (JsonReader.calcHash-compatible)
      src must contain(s"""case ${fnv32("custom_name")} =>""")
      src must contain(s"""case ${fnv32("b2")} =>""")
      src must contain(s"""case ${fnv32("b_alt1")} =>""")
      src must contain(s"""case ${fnv32("b_alt2")} =>""")
      src must not contain "reader.wasLastName(\"custom_name\")"
      src must contain("""writer.writeAscii("\"custom_name\":")""")
    }

    "emits a verified chain for colliding property name hashes" >> {
      val shape = shapeOf(classOf[models.TCollideNames]).get
      val src = ScalaCodeGenerator.build(shape, "_TCollideNames_DslJsonConverter")
      val h = fnv32("n3307663")
      assert(h == fnv32("n519524"), "test names must actually collide")
      src must contain(s"case $h =>")
      src must contain(s"""case $h => { if(reader.wasLastName("n3307663"))""")
      src must contain("""else if(reader.wasLastName("n519524"))""")
    }

    "dispatches on the hash alone while the name is unambiguous" >> {
      val shape = shapeOf(classOf[models.TFullMatchOn]).get
      shape.fields.head.fullMatch must_===(false)
      val src = ScalaCodeGenerator.build(shape, "_TFullMatchOn_DslJsonConverter")
      src must contain(s"""case ${fnv32("n3307663")} => {""")
      src must not contain """reader.wasLastName("n3307663")"""
    }

    "verifies the wire name after the hash when fullMatch is set" >> {
      val shape = shapeOf(classOf[models.TFullMatchOff]).get
      shape.fields.head.fullMatch must_===(true)
      val src = ScalaCodeGenerator.build(shape, "_TFullMatchOff_DslJsonConverter")
      src must contain(s"""case ${fnv32("n3307663")} => { if (reader.wasLastName("n3307663"))""")
      // the mismatch falls into the unknown-property handling (skipped here)
      src must contain("""else { reader.getNextToken(); reader.skip() }""")
    }

    "rejects the mismatching name on a FAIL class with fullMatch" >> {
      val shape = shapeOf(classOf[models.TFullMatchOffFail]).get
      val src = ScalaCodeGenerator.build(shape, "_TFullMatchOffFail_DslJsonConverter")
      src must contain(s"""case ${fnv32("n3307663")} => { if (reader.wasLastName("n3307663"))""")
      src must contain("""else { val __unknown = reader.getLastName; throw reader.newParseErrorWith("Unknown property detected"""")
    }

    "emits setter-based reads for plain classes" >> {
      val shape = shapeOf(classOf[models.TPlain]).get
      val src = ScalaCodeGenerator.build(shape, "_TPlain_DslJsonConverter")
      // bindable plain class: the reader doubles as the binder — read binds into a
      // fresh instance, bind fills the given one (Java's FormatConverter pattern)
      src must contain("bind(reader, new com.dslplatform.json.codegen.models.TPlain())")
      src must contain("def bind(reader: com.dslplatform.json.JsonReader[_], inst: com.dslplatform.json.codegen.models.TPlain): com.dslplatform.json.codegen.models.TPlain")
      src must contain("inst.x = com.dslplatform.json.NumberConverter.deserializeInt(reader)")
      src must contain("inst\n")
      src must not contain "var x = 0"
    }

    "escapes keyword-named properties as backticked identifiers" >> {
      val shape = shapeOf(classOf[models.TKeywordField]).get
      val src = ScalaCodeGenerator.build(shape, "_TKeywordField_DslJsonConverter")
      // `type` is a Scala keyword — every identifier emission must be backticked;
      // the wire name and the non-keyword control stay plain
      src must contain("var `type`")
      src must contain("instance.`type`")
      src must contain("instance.value")
      src must not contain "instance.type"
      src must not contain "var type "
    }

    "emits mixin factories only for participants" >> {
      val shape = shapeOf(classOf[models.TPoint]).getOrElse(sys.error("expected a shape"))
      val src = ScalaCodeGenerator.build(shape, "_TPoint_DslJsonConverter", mixinParticipant = true)
      src must contain("def mixinObjectFormat(json: com.dslplatform.json.DslJson[_]): com.dslplatform.json.runtime.FormatConverter[com.dslplatform.json.codegen.models.TPoint]")
      src must contain("class TObjectFormatConverter")
      src must contain("json.tryFindReader(classOf[com.dslplatform.json.codegen.models.TColor])")
      // non-participant emission stays free of mixin plumbing
      ScalaCodeGenerator.build(shape, "_TPoint_DslJsonConverter") must not contain "mixinObjectFormat"
    }

    "emits mixin wiring over participant factories" >> {
      val mixin = MixinShape("com.dslplatform.json.codegen.models.TShape", Seq(
        shapeOf(classOf[models.TCircle]).get,
        shapeOf(classOf[models.TPoint]).get,
        shapeOf(classOf[models.TRect]).get))
      val src = ScalaCodeGenerator.buildMixin(mixin, "_TShape_DslJsonConverter")
      src must contain("class _TShape_DslJsonConverter extends com.dslplatform.json.Configuration")
      src must contain("new com.dslplatform.json.codegen.models._TCircle_DslJsonConverter().mixinObjectFormat(json)")
      src must contain("new com.dslplatform.json.codegen.models._TRect_DslJsonConverter().mixinArrayFormat(json)")
      src must contain("new com.dslplatform.json.runtime.FormatDescription(classOf[com.dslplatform.json.codegen.models.TRect], p2o, p2a, true, \"com.dslplatform.json.codegen.models.TRect\", json)")
      src must contain("new com.dslplatform.json.runtime.MixinDescription(classOf[com.dslplatform.json.codegen.models.TShape], json, descs.toArray)")
      src must contain("class StrictReader(private val description: com.dslplatform.json.runtime.MixinDescription[com.dslplatform.json.codegen.models.TShape]) extends com.dslplatform.json.JsonReader.ReadObject[com.dslplatform.json.codegen.models.TShape]")
      src must contain("json.registerReader(classOf[com.dslplatform.json.codegen.models.TShape], new StrictReader(description))")
      src must contain("json.registerWriter(classOf[com.dslplatform.json.codegen.models.TShape], description)")
    }

    "emits write-only wiring for deserializeAs mixins" >> {
      val mixin = MixinShape("com.dslplatform.json.codegen.models.TAlias", Seq(
        shapeOf(classOf[models.TAliasDefault]).get,
        shapeOf(classOf[models.TAliasCustom]).get),
        Some("com.dslplatform.json.codegen.models.TAliasDefault"))
      val src = ScalaCodeGenerator.buildMixin(mixin, "_TAlias_DslJsonConverter")
      src must contain("new com.dslplatform.json.runtime.MixinWriter(classOf[com.dslplatform.json.codegen.models.TAlias], json, descs.toArray)")
      src must contain("json.registerWriter(classOf[com.dslplatform.json.codegen.models.TAlias], writer)")
      src must contain("json.tryFindReader(classOf[com.dslplatform.json.codegen.models.TAliasDefault])")
      src must contain("json.registerReader(classOf[com.dslplatform.json.codegen.models.TAlias], targetReader)")
      src must not contain "MixinDescription"
    }

    "emits discriminator and name aliases into the wiring" >> {
      val mixin = MixinShape("com.dslplatform.json.codegen.models.TKind", Seq(
        shapeOf(classOf[models.TKindCircle]).get,
        shapeOf(classOf[models.TKindRect]).get), None, Some("kind"), None)
      val src = ScalaCodeGenerator.buildMixin(mixin, "_TKind_DslJsonConverter")
      src must contain("new com.dslplatform.json.runtime.MixinDescription(classOf[com.dslplatform.json.codegen.models.TKind], json, \"kind\", descs.toArray)")
      src must contain("new com.dslplatform.json.runtime.FormatDescription(classOf[com.dslplatform.json.codegen.models.TKindCircle], p0o, null, true, \"circle\", json)")
      src must contain("new com.dslplatform.json.runtime.FormatDescription(classOf[com.dslplatform.json.codegen.models.TKindRect], p1o, null, true, \"rect\", json)")
    }

    "emits a failing reader for write-only mixins" >> {
      val mixin = MixinShape("com.dslplatform.json.codegen.models.TOut", Seq(
        shapeOf(classOf[models.TOutImpl]).get), None, None, Some("EXCLUDE"))
      val src = ScalaCodeGenerator.buildMixin(mixin, "_TOut_DslJsonConverter")
      src must contain("new com.dslplatform.json.runtime.MixinWriter(classOf[com.dslplatform.json.codegen.models.TOut], json, descs.toArray)")
      src must contain("json.registerWriter(classOf[com.dslplatform.json.codegen.models.TOut], writer)")
      src must contain("Unable to find reader for com.dslplatform.json.codegen.models.TOut")
      src must not contain "MixinDescription"
    }

    "emits discriminator hints on writers and readers" >> {
      val shape = shapeOf(classOf[models.THinted]).getOrElse(sys.error("expected a shape"))
      val src = ScalaCodeGenerator.build(shape, "_THinted_DslJsonConverter")
      src must contain("""writer.writeAscii("\"type\":\"com.dslplatform.json.codegen.models.THinted\"")""")
      src must contain(s"""case ${fnv32("type")} => { reader.getNextToken(); reader.skip() }""")
      // shadowed discriminator: excluded in favor of the property
      shapeOf(classOf[models.THintShadowed]).get.discriminator must beNone
      // FAIL mode validates the hint value
      val failSrc = ScalaCodeGenerator.build(shapeOf(classOf[models.THintFail]).get, "_X_DslJsonConverter")
      failSrc must contain("""throw reader.newParseErrorWith("Unknown property detected", reader.getLastName.length + 3""")
    }
  }

  /** FNV-1a-32 over the UTF-8 bytes of the name — mirrors JsonReader.calcHash. */
  private def fnv32(name: String): Int = {
    val bytes = name.getBytes(java.nio.charset.StandardCharsets.UTF_8)
    var h = 0x811c9dc5
    var i = 0
    while (i < bytes.length) {
      h ^= bytes(i)
      h *= 0x1000193
      i += 1
    }
    h
  }
}
