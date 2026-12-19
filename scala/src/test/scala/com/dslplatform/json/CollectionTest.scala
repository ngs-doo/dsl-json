package com.dslplatform.json

import java.io.ByteArrayOutputStream

import org.specs2.ScalaCheck
import org.specs2.mutable.Specification
import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer

case class IteratorHolder(a: Int)
case class IteratorProperty(items: Iterator[String])

class CollectionTest extends Specification with ScalaCheck {

  private lazy implicit val dslJson = new DslJson[Any]()

  "encoding" >> {
    "string seq serialize" >> {
      val os = new ByteArrayOutputStream()
      dslJson.encode(Seq("test"), os)
      "[\"test\"]" === os.toString("UTF-8")
    }
    "int seq serialize" >> {
      val os = new ByteArrayOutputStream()
      dslJson.encode(Seq(1), os)
      "[1]" === os.toString("UTF-8")
    }
    "option seq opt long serialize" >> {
      val os = new ByteArrayOutputStream()
      dslJson.encode(Some(Seq(Option(1L))), os)
      "[1]" === os.toString("UTF-8")
    }
  }
  "decoding" >> {
    "string seq deserialize" >> {
      val input = "[\"test\"]".getBytes("UTF-8")
      val value = dslJson.decode[Seq[String]](input)
      Seq("test") === value
    }
    "int seq deserialize" >> {
      val input = "[1]".getBytes("UTF-8")
      val value = dslJson.decode[Seq[Int]](input)
      Seq(1) === value
      "java.lang.Integer" === value.head.asInstanceOf[Any].getClass.getTypeName
    }
    "null seq is rejected — a bare non-Option type is never null" >> {
      val input = "null".getBytes("UTF-8")
      dslJson.decode[List[Int]](input) must throwA[ParsingException].like {
        case e => e.getMessage must contain("Expecting '[' for array start")
      }
    }
    "null collections are rejected — a bare non-Option type is never null" >> {
      val input = "null".getBytes("UTF-8")
      dslJson.decode[Seq[Int]](input) must throwA[ParsingException]
      dslJson.decode[Vector[Int]](input) must throwA[ParsingException]
      dslJson.decode[Set[Int]](input) must throwA[ParsingException]
      dslJson.decode[collection.mutable.ArrayBuffer[Int]](input) must throwA[ParsingException]
    }
    "null array is rejected — a bare non-Option type is never null" >> {
      val input = "null".getBytes("UTF-8")
      dslJson.decode[Array[String]](input) must throwA[ParsingException].like {
        case e => e.getMessage must contain("Expecting '[' for array start")
      }
    }
    "opt seq opt long deserialize" >> {
      val input = "[1]".getBytes("UTF-8")
      val value = dslJson.decode[Option[Seq[Option[Long]]]](input)
      Some(Seq(Some(1L))) === value
      "java.lang.Long" === value.get.head.get.asInstanceOf[Any].getClass.getTypeName
    }
    "mutable array buffer deserialize" >> {
      val input = "[\"test\"]".getBytes("UTF-8")
      val value = dslJson.decode[ArrayBuffer[String]](input)
      ArrayBuffer("test") === value
    }
    "indexed seq deserialize" >> {
      val input = "[2,3]".getBytes("UTF-8")
      val value = dslJson.decode[IndexedSeq[Long]](input)
      IndexedSeq(2L, 3L) === value
    }
    "list deserialize" >> {
      val input = "[1,2,3]".getBytes("UTF-8")
      val value = dslJson.decode[List[Int]](input)
      List(1, 2, 3) === value
    }
    "vector deserialize" >> {
      val input = "[1,2,3]".getBytes("UTF-8")
      val value = dslJson.decode[Vector[Int]](input)
      Vector(1, 2, 3) === value
    }
    "set primitive deserialize" >> {
      val input = "[1,2,3]".getBytes("UTF-8")
      val value = dslJson.decode[Set[Long]](input)
      Set(1L, 2L, 3L) === value
    }
    "set object deserialize" >> {
      val input = "[1,2,3]".getBytes("UTF-8")
      val value = dslJson.decode[Set[BigDecimal]](input)
      Set(BigDecimal(1), BigDecimal(2), BigDecimal(3)) === value
    }
    "mutable set deserialize" >> {
      val input = "[1,2,3]".getBytes("UTF-8")
      val value = dslJson.decode[mutable.Set[Long]](input)
      mutable.Set(1L, 2L, 3L) === value
    }
    "mutable stack deserialize" >> {
      val input = "[1,2,3]".getBytes("UTF-8")
      val value = dslJson.decode[mutable.Stack[Long]](input)
      mutable.Stack(1L, 2L, 3L) === value
    }
    "mutable queue deserialize" >> {
      val input = "[1,2,3]".getBytes("UTF-8")
      val value = dslJson.decode[mutable.Queue[Long]](input)
      mutable.Queue(1L, 2L, 3L) === value
    }
    "array boolean deserialize" >> {
      val input = "[true,false,true]".getBytes("UTF-8")
      val value = dslJson.decode[Array[Boolean]](input)
      Array(true, false, true) === value
    }
    "base indexed seq deserialize" >> {
      val input = "[2,3]".getBytes("UTF-8")
      val value = dslJson.decode[scala.collection.IndexedSeq[Long]](input)
      IndexedSeq(2L, 3L) === value
    }
    "iterator deserialize" >> {
      val input = "[1,2,3]".getBytes("UTF-8")
      dslJson.decode[Iterator[Long]](input).toList === List(1L, 2L, 3L)
    }
    "empty iterator deserialize" >> {
      dslJson.decode[Iterator[Long]]("[]".getBytes("UTF-8")).hasNext === false
    }
    "iterator of objects deserialize" >> {
      val input = """[{"a":1},{"a":2}]""".getBytes("UTF-8")
      dslJson.decode[Iterator[IteratorHolder]](input).map(_.a).toList === List(1, 2)
    }
    "null elements decode to null" >> {
      val input = """[{"a":1},null]""".getBytes("UTF-8")
      dslJson.decode[Iterator[IteratorHolder]](input).toList === List(IteratorHolder(1), null)
    }
  }

  // Elements are parsed on next(), not during read(): a malformed later element only surfaces
  // when the iterator is advanced to it, and an enclosing object still parses to the end
  "iterator lazy decoding" >> {
    "a malformed later element surfaces on next(), not on read" >> {
      val it = dslJson.decode[Iterator[Long]]("[1, @]".getBytes("UTF-8"))
      it.next() === 1L
      it.hasNext === true
      it.next() must throwA[ParsingException].like {
        case e => e.getMessage must contain("Error parsing number")
      }
    }
    "a nested iterator stays lazy while the enclosing object parses" >> {
      val bytes = """{"items":["a", @]}""".getBytes("UTF-8")
      val holder = dslJson.deserialize(classOf[IteratorProperty], bytes, bytes.length)
      holder.items.next() === "a"
      holder.items.next() must throwA[ParsingException]
    }
    "the iterator is one-shot" >> {
      val it = dslJson.decode[Iterator[Long]]("[1,2]".getBytes("UTF-8"))
      it.toList === List(1L, 2L)
      it.hasNext === false
      it.next() must throwA[NoSuchElementException]
    }
    "elements parsed after the reader has moved on to another document" >> {
      // the capture is independent of the thread-local reader, so iteration may outlive it
      val it = dslJson.decode[Iterator[Long]]("[7,8]".getBytes("UTF-8"))
      dslJson.decode[Iterator[Long]]("[9]".getBytes("UTF-8")).toList === List(9L)
      it.toList === List(7L, 8L)
    }
  }

  // The wire format is the collection's and nothing else changes
  "iterator encoding" >> {
    "serialize" >> {
      val os = new ByteArrayOutputStream()
      dslJson.encode(Iterator(1, 2, 3), os)
      "[1,2,3]" === os.toString("UTF-8")
    }
    "empty serialize" >> {
      val os = new ByteArrayOutputStream()
      dslJson.encode(Iterator.empty[Long], os)
      "[]" === os.toString("UTF-8")
    }
    "objects serialize" >> {
      val os = new ByteArrayOutputStream()
      dslJson.encode(Iterator(new IteratorHolder(1)), os)
      """[{"a":1}]""" === os.toString("UTF-8")
    }
    "round-trips through a model property" >> {
      val os = new ByteArrayOutputStream()
      dslJson.serialize(new IteratorProperty(Iterator("a", "b")), os)
      """{"items":["a","b"]}""" === os.toString("UTF-8")
      val bytes = """{"items":["a","b"]}""".getBytes("UTF-8")
      dslJson.deserialize(classOf[IteratorProperty], bytes, bytes.length).items.toList === List("a", "b")
    }
  }
}
