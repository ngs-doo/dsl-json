package com.dslplatform.json
package runtime

import java.io.ByteArrayOutputStream

/**
 * Dedicated decoder for `Iterator[E]`, mirroring `JsonReader.iterateOver`: elements are
 * deserialized on demand, one per `next()` call, instead of draining the array up front.
 *
 * The array's raw bytes are captured once — a token-skipping copy that allocates no element
 * objects — and the live reader is left positioned after the array's `]`, exactly like the
 * eager collection decoders. That is required, not cosmetic: an enclosing object parser
 * continues with the next field as soon as the value's `read()` returns, and `DslJsonScala`
 * decodes through a thread-local reader, so an iterator holding the live reader would corrupt
 * both the enclosing object and the next document decoded on that thread. Elements are then
 * parsed lazily by a child reader over the capture, which stays valid for the iterator's
 * whole (possibly abandoned) lifetime.
 */
final class IteratorDecoder[E](
  decoder: JsonReader.ReadObject[E],
  json: DslJson[_]
) extends JsonReader.ReadObject[Iterator[E]] {

  require(decoder ne null, "decoder can't be null")
  require(json ne null, "json can't be null")

  override def read(reader: JsonReader[_]): Iterator[E] = {
    if (reader.last != '[') {
      throw reader.newParseError("Expecting '[' for array start")
    }
    val captured = captureArray(reader)
    val child = json.newReader(captured)
    child.getNextToken() // the captured '['
    if (child.getNextToken() == ']') Iterator.empty
    else new LazyIterator(child, decoder)
  }

  /**
   * Copy the array starting at the reader's current `[` token, stopping after the matching
   * `]`. Whitespace between tokens is dropped (the child re-parses compact JSON), strings are
   * copied whole with escape handling mirroring `JsonReader.skipString`, and every other byte
   * is copied as it is tokenized — nothing is deserialized here.
   */
  private def captureArray(reader: JsonReader[_]): Array[Byte] = {
    val out = new ByteArrayOutputStream(256)
    out.write('[')
    var depth = 1
    var done = false
    while (!done) {
      val token = reader.getNextToken()
      out.write(token)
      if (token == '"') {
        var c = reader.read()
        out.write(c)
        var escaped = false
        while (c != '"' || escaped) {
          escaped = !escaped && c == '\\'
          c = reader.read()
          out.write(c)
        }
      } else if (token == '{' || token == '[') {
        depth += 1
      } else if (token == '}' || token == ']') {
        depth -= 1
        if (depth == 0) done = true
      }
    }
    out.toByteArray
  }

  /**
   * The child reader is primed with the first element's first token, so `next()` deserializes
   * exactly one element and then the separator — `hasNext` is the flag the previous `next()`
   * left, never a peek, same as `JsonReader`'s `WithReader`.
   */
  private final class LazyIterator(child: JsonReader[_], decoder: JsonReader.ReadObject[E])
      extends Iterator[E] {
    private var more = true

    override def hasNext: Boolean = more

    override def next(): E = {
      if (!more) throw new NoSuchElementException("next on empty iterator")
      val instance = decoder.read(child)
      more = child.getNextToken() == ','
      if (more) child.getNextToken()
      else if (child.last != ']') throw child.newParseError("Expecting ']' for iteration end")
      instance
    }
  }
}
