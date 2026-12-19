package com.dslplatform.json.codegen

import org.specs2.mutable.Specification

import scala.reflect.runtime.universe.runtimeMirror

/**
 * The diagnostics matrix — the Scala counterpart of the annotation processor's
 * dedicated error-message test project (tests-processor): every warn-and-skip
 * diagnostic with its expected message, the warning-only option diagnostics and
 * the Main-level mixin wiring warnings (pins). The hard-error paths live in
 * in-process compilation (GeneratorUnitSpec and below) — a failing model must
 * never live in the shared test classes, because a hard error aborts the whole
 * generation run by design.
 */
class GeneratorDiagnosticsSpec extends Specification {
  private val mirror = runtimeMirror(getClass.getClassLoader)

  // every family scanned: the diagnostics below are written against models that carry
  // external annotations (@JacksonInject, @JsonCreator), and the scan defaults are off
  private def shapeOf(cls: Class[_]) = ModelShape.extract(mirror, cls, scan = ScanOptions.All)

  private def stderrOf(block: => Any): String = {
    val buf = new java.io.ByteArrayOutputStream
    Console.withErr(new java.io.PrintStream(buf)) { block }
    new String(buf.toByteArray, "UTF-8")
  }

  "diagnostics" >> {
    "warn-and-skip with a precise message" >> {
      val expected = Seq[Tuple2[Class[_], String]](
        classOf[models.TDuplicateFormat] -> "duplicate format",
        classOf[models.TInjectParam] -> "is @JacksonInject-injected",
        classOf[models.TInjectPlain] -> "are @JacksonInject-injected",
        classOf[models.TGenPlainCtor[_]] -> "generic plain class with constructor parameters",
        classOf[models.TGenPlainArr[_]] -> "array of a type parameter",
        classOf[models.TBuilderMissingMethod] -> "have no fluent builder method",
        classOf[models.TBuilderWrongReturn] -> "Skipping over method 'a'",
        classOf[models.TCreatorPrivateCtor] -> "@JsonCreator constructor is not accessible")
      val results = expected.map { case (cls, fragment) =>
        val name = cls.getSimpleName
        val err = stderrOf(shapeOf(cls))
        require(shapeOf(cls).isEmpty, s"$name: expected the class to be skipped, got a shape")
        require(err.contains(fragment), s"$name: expected '$fragment' in the diagnostics, got: $err")
        true
      }
      results must containTheSameElementsAs(Seq.fill(expected.length)(true))
    }

    "warn on option diagnostics but keep extracting" >> {
      val full = stderrOf(shapeOf(classOf[models.TFullPolicy]))
      full must contain("includeToMinimal=ALWAYS on 'a' has no effect")
      shapeOf(classOf[models.TFullPolicy]).map(_.fields.map(_.name)) must beSome(Seq("a"))

      val dsa = stderrOf(shapeOf(classOf[models.TDeserializeAsIgnored]))
      dsa must contain("deserializeAs on")
      dsa must contain("is ignored")
      shapeOf(classOf[models.TDeserializeAsIgnored]) must beSome

      val excl = stderrOf(shapeOf(classOf[models.TExcludeIgnored]))
      excl must contain("typeSignature = EXCLUDE")
      excl must contain("has no effect")
      shapeOf(classOf[models.TExcludeIgnored]) must beSome
    }

    "fail generation hard for unreachable members — including a private constructor" >> {
      // the same in-process harness as GeneratorUnitSpec's: the failing models are
      // compiled against a temp dir so they never enter the shared test classes
      import scala.tools.nsc.{Global, Settings}
      val tmp = java.nio.file.Files.createTempDirectory("dsljson-diagerrors").toFile
      val srcDir = new java.io.File(tmp, "src"); val outDir = new java.io.File(tmp, "classes"); val genDir = new java.io.File(tmp, "gen")
      Seq(srcDir, outDir, genDir).foreach(_.mkdirs())
      val src = new java.io.File(srcDir, "TErrors.scala")
      java.nio.file.Files.write(src.toPath, ("""package errmodel
        |import com.dslplatform.json.CompiledJson
        |@CompiledJson
        |class TErrPrivateCtor private (val n: Int)
        |@CompiledJson
        |class TErrUnknown {
        |  var x: Either[Int, String] = _
        |}
        |@CompiledJson
        |class TErrBuilder {
        |  var a: Int = 0
        |}
        |object TErrBuilder {
        |  class Builder {
        |    def build(): TErrBuilder = new TErrBuilder
        |  }
        |  def builder(): Builder = new Builder
        |}
        |@CompiledJson
        |class TErrBlocked {
        |  private var _v: String = _
        |  def v: String = _v
        |  private def v_=(x: String): Unit = { _v = x }
        |}""".stripMargin).getBytes("UTF-8"))
      val settings = new Settings
      settings.classpath.value = sys.props("java.class.path")
      settings.outputDirs.setSingleOutput(outDir.getAbsolutePath)
      val global = new Global(settings)
      val run = new global.Run
      run.compile(List(src.getAbsolutePath))
      global.reporter.hasErrors must beFalse
      val out = new java.io.ByteArrayOutputStream
      val errMsg = Console.withOut(new java.io.PrintStream(out)) {
        try { Main.main(Array(genDir.getAbsolutePath, outDir.getAbsolutePath)); "" }
        catch { case e: RuntimeException => e.getMessage }
      }
      errMsg must contain("3 error(s)")
      val text = new String(out.toByteArray, "UTF-8")
      text must contain("ERROR")
      text must contain("not accessible from generated code")
      text must contain("inaccessible setter")
      text must contain("no fluent builder method")
      // the same models under --unknown=ERROR: the unsupported field is a hard error too
      val genDir2 = new java.io.File(tmp, "gen2")
      genDir2.mkdirs()
      val errOut2 = new java.io.ByteArrayOutputStream
      val errMsg2 = Console.withOut(new java.io.PrintStream(errOut2)) {
        try { Main.main(Array("--unknown=ERROR", genDir2.getAbsolutePath, outDir.getAbsolutePath)); "" }
        catch { case e: RuntimeException => e.getMessage }
      }
      errMsg2 must contain("4 error(s)")
      new String(errOut2.toByteArray, "UTF-8") must contain("unknown-types=ERROR")
    }

    "fail hard for inaccessible @JsonCreator members" >> {
      // the same in-process harness: the failing models are compiled against a temp dir
      // so they never enter the shared test classes. Java reports an error for both
      // shapes ("Constructor/Factory method ... is annotated with @JsonCreator, but
      // it's not accessible.") — @CompiledJson classes must fail the same way here
      import scala.tools.nsc.{Global, Settings}
      val tmp = java.nio.file.Files.createTempDirectory("dsljson-diagcreators").toFile
      val srcDir = new java.io.File(tmp, "src"); val outDir = new java.io.File(tmp, "classes"); val genDir = new java.io.File(tmp, "gen")
      Seq(srcDir, outDir, genDir).foreach(_.mkdirs())
      val src = new java.io.File(srcDir, "TCreators.scala")
      java.nio.file.Files.write(src.toPath, ("""package errmodel2
        |import com.dslplatform.json.CompiledJson
        |import com.fasterxml.jackson.annotation.JsonCreator
        |@CompiledJson
        |class TFctPrivate(val a: String)
        |object TFctPrivate {
        |  @JsonCreator private def make(a: String): TFctPrivate = new TFctPrivate(a)
        |}
        |@CompiledJson
        |class TCtorPrivate(val a: Int) {
        |  @JsonCreator private def this(b: String) = this(b.length)
        |}
        |""".stripMargin).getBytes("UTF-8"))
      val settings = new Settings
      settings.classpath.value = sys.props("java.class.path")
      settings.outputDirs.setSingleOutput(outDir.getAbsolutePath)
      val global = new Global(settings)
      val run = new global.Run
      run.compile(List(src.getAbsolutePath))
      global.reporter.hasErrors must beFalse
      val out = new java.io.ByteArrayOutputStream
      val errMsg = Console.withOut(new java.io.PrintStream(out)) {
        try { Main.main(Array("--jackson=true", genDir.getAbsolutePath, outDir.getAbsolutePath)); "" }
        catch { case e: RuntimeException => e.getMessage }
      }
      errMsg must contain("2 error(s)")
      val text = new String(out.toByteArray, "UTF-8")
      text must contain("factory method 'make' is not accessible from generated code")
      text must contain("the @JsonCreator constructor is not accessible from generated code")
    }

    "skip ignore-listed classes entirely and keep the rest" >> {
      // the same in-process harness: the would-hard-fail model is compiled against a temp
      // dir so it never enters the shared test classes. The ignore list filters a class
      // before extraction — its hard error never fires, a class referencing it keeps the
      // field as a runtime-resolved delegate, and the runtime analyzers stay free to serve it
      import scala.tools.nsc.{Global, Settings}
      val tmp = java.nio.file.Files.createTempDirectory("dsljson-diagignore").toFile
      val srcDir = new java.io.File(tmp, "src"); val outDir = new java.io.File(tmp, "classes"); val genDir = new java.io.File(tmp, "gen")
      Seq(srcDir, outDir, genDir).foreach(_.mkdirs())
      val src = new java.io.File(srcDir, "TIgnore.scala")
      java.nio.file.Files.write(src.toPath, ("""package errmodel3
        |import com.dslplatform.json.CompiledJson
        |import com.fasterxml.jackson.annotation.JsonCreator
        |@CompiledJson
        |class TIgnoredCtor(val a: Int) {
        |  @JsonCreator private def this(b: String) = this(b.length)
        |}
        |@CompiledJson
        |case class TIgnoredHolder(x: String, ref: TIgnoredCtor)
        |@CompiledJson
        |case class TKeep(b: String)
        |""".stripMargin).getBytes("UTF-8"))
      val settings = new Settings
      settings.classpath.value = sys.props("java.class.path")
      settings.outputDirs.setSingleOutput(outDir.getAbsolutePath)
      val global = new Global(settings)
      val run = new global.Run
      run.compile(List(src.getAbsolutePath))
      global.reporter.hasErrors must beFalse
      val out = new java.io.ByteArrayOutputStream
      val errMsg = Console.withOut(new java.io.PrintStream(out)) {
        try { Main.main(Array("--jackson=true", "--ignore=errmodel3.TIgnoredCtor", genDir.getAbsolutePath, outDir.getAbsolutePath)); "" }
        catch { case e: RuntimeException => e.getMessage }
      }
      // without the ignore entry this run fails with "1 error(s)" — the private creator
      // constructor is a hard error on a @CompiledJson class
      errMsg must beEmpty
      val text = new String(out.toByteArray, "UTF-8")
      text must contain("the class is in the ignore list")
      def scalaFiles(d: java.io.File): List[java.io.File] =
        Option(d.listFiles()).toList.flatMap(_.toList.flatMap(f =>
          if (f.isDirectory) scalaFiles(f) else if (f.getName.endsWith(".scala")) List(f) else Nil))
      val names = scalaFiles(genDir).map(_.getName)
      names must contain("_TKeep_DslJsonConverter.scala")
      names must contain("_TIgnoredHolder_DslJsonConverter.scala")
      names must not contain "_TIgnoredCtor_DslJsonConverter.scala"
    }

    "pin the mixin wiring warnings at the Main level" >> {
      // the same in-process harness: the broken-wiring models are compiled against a
      // temp dir so they never enter the shared test classes. deserializeAs targets
      // must carry annotations to be discovered at all (the scanner is annotation-
      // driven), which shapes scenarios 3–5 below
      import scala.tools.nsc.{Global, Settings}
      val tmp = java.nio.file.Files.createTempDirectory("dsljson-mixinwarn").toFile
      val srcDir = new java.io.File(tmp, "src"); val outDir = new java.io.File(tmp, "classes"); val genDir = new java.io.File(tmp, "gen")
      Seq(srcDir, outDir, genDir).foreach(_.mkdirs())
      val src = new java.io.File(srcDir, "WarnModels.scala")
      // the quote-bearing discriminator/alias models use a <<Q>> placeholder replaced
      // below — escape mazes through the triple-quoted source are not worth it
      java.nio.file.Files.write(src.toPath, ("""package warnmodel
        |import com.dslplatform.json._
        |
        |// 1. mixin without implementations
        |@CompiledJson(discriminator = "kind")
        |trait WNoImpl
        |
        |// 2. deserializeAs target that is not a scanned class (a JDK type)
        |@CompiledJson(deserializeAs = classOf[java.util.UUID])
        |trait WUnscannedTarget
        |@CompiledJson
        |case class WUnscannedImpl(a: Int) extends WUnscannedTarget
        |
        |// 3. deserializeAs target that is concrete but not assignable to the mixin
        |@CompiledJson
        |case class WForeign(a: Int)
        |@CompiledJson(deserializeAs = classOf[WForeign])
        |trait WNotAssignable
        |@CompiledJson
        |case class WNotAssignableImpl(a: Int) extends WNotAssignable
        |
        |// 4. deserializeAs target that is concrete and assignable but never extracted
        |// (invalid converter usage still skips the class — unknown-type fields are now
        |// omitted, so the class extracts and only usage errors fail it)
        |@CompiledJson
        |class WBadShapePart extends WUnextracted {
        |  @JsonAttribute(converter = classOf[StringConverter]) var i: Int = 0
        |}
        |@CompiledJson(deserializeAs = classOf[WBadShapePart])
        |trait WUnextracted
        |@CompiledJson
        |case class WUnextractedImpl(a: Int) extends WUnextracted
        |
        |// 5. deserializeAs target that is abstract
        |@CompiledJson
        |abstract class WAbsPart
        |@CompiledJson(deserializeAs = classOf[WAbsPart])
        |trait WConcreteTarget
        |@CompiledJson
        |case class WConcreteImpl(a: Int) extends WConcreteTarget
        |
        |// 6. discriminator with a quote — MixinDescription rejects it at runtime
        |@CompiledJson(discriminator = "ba<<Q>>d")
        |trait WBadDisc
        |@CompiledJson
        |case class WBadDiscImpl(a: Int) extends WBadDisc
        |
        |// 7. discriminator colliding with an implementation property
        |@CompiledJson(discriminator = "a")
        |trait WDiscCollision
        |@CompiledJson
        |case class WDiscCollisionImpl(a: Int) extends WDiscCollision
        |
        |// 8. duplicate $type names across implementations
        |@CompiledJson
        |trait WDupNames
        |@CompiledJson(name = "same")
        |case class WDupNameA(a: Int) extends WDupNames
        |@CompiledJson(name = "same")
        |case class WDupNameB(b: Int) extends WDupNames
        |
        |// 9. name alias with a quote — the runtime writes $type values raw, so it is dropped
        |@CompiledJson
        |trait WBadName
        |@CompiledJson(name = "bad<<Q>>name")
        |case class WBadNameImpl(a: Int) extends WBadName
        |
        |// 10. EXCLUDE without deserializeAs — write-only mixin
        |@CompiledJson(typeSignature = CompiledJson.TypeSignature.EXCLUDE)
        |trait WExcludeNoTarget
        |@CompiledJson
        |case class WExcludeImpl(a: Int) extends WExcludeNoTarget
        |
        |// 11. class-level discriminator shadowed by a property (stderr warning)
        |@CompiledJson(discriminator = "hint")
        |case class WDiscShadowed(hint: String = "h", a: Int = 0)
        |""".stripMargin).replace("<<Q>>", "\\\"").getBytes("UTF-8"))
      val settings = new Settings
      settings.classpath.value = sys.props("java.class.path")
      settings.outputDirs.setSingleOutput(outDir.getAbsolutePath)
      val global = new Global(settings)
      val run = new global.Run
      run.compile(List(src.getAbsolutePath))
      global.reporter.hasErrors must beFalse
      val out = new java.io.ByteArrayOutputStream
      val err = new java.io.ByteArrayOutputStream
      Console.withOut(new java.io.PrintStream(out)) {
        Console.withErr(new java.io.PrintStream(err)) {
          Main.main(Array(genDir.getAbsolutePath, outDir.getAbsolutePath))
        }
      }
      val stdout = new String(out.toByteArray, "UTF-8")
      val stderr = new String(err.toByteArray, "UTF-8")
      // Main-level wiring warnings (stdout)
      stdout must contain("has no supported @CompiledJson implementations")
      stdout must contain("has no generated converter")
      stdout must contain("not assignable")
      stdout must contain("no extractable shape")
      stdout must contain("must be concrete")
      stdout must contain("invalid discriminator")
      stdout must contain("collides with a property")
      stdout must contain("duplicate deserialization names")
      stdout must contain("write-only")
      // extraction-level warnings (stderr)
      stderr must contain("excluded in favor of the property with the same name")
      stderr must contain("quotes or escape chars")
    }
  }
}
