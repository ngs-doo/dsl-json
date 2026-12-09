package com.dslplatform.json.codegen

import java.io.File
import java.nio.file.Files

import scala.collection.mutable.ArrayBuffer

/**
 * Finds @CompiledJson-annotated classes by scanning class files for the annotation
 * descriptor — it has CLASS retention (present in class files, invisible to reflection),
 * so a byte-level scan is the only discovery path without re-parsing sources. Creator
 * annotations (@JsonCreator/@JsonbCreator) are scanned too: like the Java processor, a
 * creator-annotated class is processed even without @CompiledJson. Creator annotations
 * on companion methods land in the companion's class file — Main redirects such
 * discoveries back to the model class.
 */
object ClassFileScanner {
  private val Descriptors = Seq(
    "Lcom/dslplatform/json/CompiledJson;".getBytes("US-ASCII"),
    "Lcom/fasterxml/jackson/annotation/JsonCreator;".getBytes("US-ASCII"),
    "Ljavax/json/bind/annotation/JsonbCreator;".getBytes("US-ASCII"),
    "Lcom/dslplatform/json/JsonConverter;".getBytes("US-ASCII"))

  def scan(classDirs: Seq[File]): List[String] = {
    val found = new ArrayBuffer[String]
    for (dir <- classDirs if dir.isDirectory) scanDir(dir, dir, found)
    found.toList.distinct
  }

  private def scanDir(root: File, dir: File, found: ArrayBuffer[String]): Unit = {
    val files = Option(dir.listFiles()).getOrElse(Array.empty)
    for (f <- files if f.isDirectory) scanDir(root, f, found)
    for (f <- files if f.isFile && f.getName.endsWith(".class")) {
      val name = f.getName.substring(0, f.getName.length - 6)
      if (name != "package-info" && name != "module-info" && hasDescriptor(f)) {
        val rel = root.toPath.relativize(f.toPath).toString
        val binaryName = rel.substring(0, rel.length - 6).replace(File.separatorChar, '.').replace('$', '$')
        found += binaryName
      }
    }
  }

  private def hasDescriptor(f: File): Boolean = {
    val bytes = Files.readAllBytes(f.toPath)
    Descriptors.exists(d => contains(bytes, d))
  }

  private def contains(bytes: Array[Byte], descriptor: Array[Byte]): Boolean = {
    var i = bytes.length - descriptor.length
    var j = 0
    while (i >= 0) {
      j = 0
      while (j < descriptor.length && bytes(i + j) == descriptor(j)) j += 1
      if (j == descriptor.length) return true
      i -= 1
    }
    false
  }
}
