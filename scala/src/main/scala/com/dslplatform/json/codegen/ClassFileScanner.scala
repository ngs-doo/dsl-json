package com.dslplatform.json.codegen

import java.io.File
import java.nio.file.Files

import scala.collection.mutable.ArrayBuffer

/**
 * Finds @CompiledJson-annotated classes by scanning class files for the annotation
 * descriptor — it has CLASS retention (present in class files, invisible to reflection),
 * so a byte-level scan is the only discovery path without re-parsing sources. Creator
 * annotations (@JsonCreator/@JsonbCreator) are scanned too: like the Java processor, a
 * creator-annotated class is processed even without @CompiledJson, unless its family is switched
 * off in `scan`. Creator annotations on companion methods land in the companion's class file —
 * Main redirects such discoveries back to the model class.
 */
object ClassFileScanner {
  /** Creator descriptors follow `scan`: a family off means its creator-only classes are invisible */
  private def descriptors(scan: ScanOptions): Seq[Array[Byte]] = {
    val names = scala.collection.mutable.ArrayBuffer(
      "Lcom/dslplatform/json/CompiledJson;",
      "Lcom/dslplatform/json/JsonConverter;")
    if (scan.jackson) names += "Lcom/fasterxml/jackson/annotation/JsonCreator;"
    if (scan.jsonb) names += "Ljavax/json/bind/annotation/JsonbCreator;"
    names.map(_.getBytes("US-ASCII")).toSeq
  }

  def scan(classDirs: Seq[File], scan: ScanOptions = ScanOptions.None): List[String] = {
    val found = new ArrayBuffer[String]
    val wanted = descriptors(scan)
    for (dir <- classDirs if dir.isDirectory) scanDir(dir, dir, found, wanted)
    found.toList.distinct
  }

  private def scanDir(root: File, dir: File, found: ArrayBuffer[String], descriptors: Seq[Array[Byte]]): Unit = {
    val files = Option(dir.listFiles()).getOrElse(Array.empty)
    for (f <- files if f.isDirectory) scanDir(root, f, found, descriptors)
    for (f <- files if f.isFile && f.getName.endsWith(".class")) {
      val name = f.getName.substring(0, f.getName.length - 6)
      if (name != "package-info" && name != "module-info" && hasDescriptor(f, descriptors)) {
        val rel = root.toPath.relativize(f.toPath).toString
        val binaryName = rel.substring(0, rel.length - 6).replace(File.separatorChar, '.').replace('$', '$')
        found += binaryName
      }
    }
  }

  private def hasDescriptor(f: File, descriptors: Seq[Array[Byte]]): Boolean = {
    val bytes = Files.readAllBytes(f.toPath)
    descriptors.exists(d => contains(bytes, d))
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
