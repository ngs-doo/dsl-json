package com.dslplatform.json;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Object for processing JSON from byte[] and InputStream.
 * DSL-JSON works on byte level (instead of char level).
 * Deserialized instances can obtain TContext information provided with this reader.
 * <p>
 * JsonReader can be reused by calling process methods.
 *
 * @param <TContext> context passed to deserialized object instances
 */
public final class JsonReader<TContext> {

	private static final boolean[] WHITESPACE = new boolean[256];

	static {
		WHITESPACE[9 + 128] = true;
		WHITESPACE[10 + 128] = true;
		WHITESPACE[11 + 128] = true;
		WHITESPACE[12 + 128] = true;
		WHITESPACE[13 + 128] = true;
		WHITESPACE[32 + 128] = true;
		WHITESPACE[-96 + 128] = true;
		WHITESPACE[-31 + 128] = true;
		WHITESPACE[-30 + 128] = true;
		WHITESPACE[-29 + 128] = true;
	}

	private int tokenStart;
	private int nameEnd;
	private boolean preserveName;
	private int currentIndex = 0;
	private long currentPosition = 0;
	private byte last = ' ';

	private int length;
	private final char[] tmp;

	public final TContext context;
	protected byte[] buffer;
	protected char[] chars;

	private InputStream stream;
	private int readLimit;
	//always leave some room for reading special stuff, so that buffer contains enough padding for such optimizations
	private int bufferLenWithExtraSpace;

	private final StringCache keyCache;
	private final StringCache valuesCache;
	private final TypeLookup typeLookup;

	private final byte[] originalBuffer;
	private final int originalBufferLenWithExtraSpace;

	final RyuParser ryuParser = new RyuParser();

	public enum ErrorInfo {
		WITH_STACK_TRACE,
		DESCRIPTION_AND_POSITION,
		DESCRIPTION_ONLY,
		MINIMAL
	}

	@Deprecated
	public enum DoublePrecision {
		EXACT,
		HIGH,
		DEFAULT,
		LOW
	}

	public enum UnknownNumberParsing {
		LONG_AND_BIGDECIMAL,
		LONG_AND_DOUBLE,
		BIGDECIMAL,
		DOUBLE
	}

	protected final ErrorInfo errorInfo;
	protected final UnknownNumberParsing unknownNumbers;
	protected final int maxNumberDigits;
	private final int maxStringBuffer;
	private final int maxNestingDepth;
	private int nestingDepth;

	private JsonReader(
			final char[] tmp,
			final byte[] buffer,
			final int length,
			@Nullable final TContext context,
			@Nullable final StringCache keyCache,
			@Nullable final StringCache valuesCache,
			@Nullable final TypeLookup typeLookup,
			final ErrorInfo errorInfo,
			final UnknownNumberParsing unknownNumbers,
			final int maxNumberDigits,
			final int maxStringBuffer,
			final int maxNestingDepth) {
		this.tmp = tmp;
		this.buffer = buffer;
		this.length = length;
		this.bufferLenWithExtraSpace = buffer.length - 38; //currently maximum padding is for uuid
		this.context = context;
		this.chars = tmp;
		this.keyCache = keyCache;
		this.valuesCache = valuesCache;
		this.typeLookup = typeLookup;
		this.errorInfo = errorInfo;
		this.unknownNumbers = unknownNumbers;
		this.maxNumberDigits = maxNumberDigits;
		this.maxStringBuffer = maxStringBuffer;
		this.maxNestingDepth = maxNestingDepth;
		this.originalBuffer = buffer;
		this.originalBufferLenWithExtraSpace = bufferLenWithExtraSpace;
	}

	JsonReader(
			final byte[] buffer,
			final int length,
			@Nullable final TContext context,
			final char[] tmp,
			@Nullable final StringCache keyCache,
			@Nullable final StringCache valuesCache,
			@Nullable final TypeLookup typeLookup,
			final ErrorInfo errorInfo,
			final UnknownNumberParsing unknownNumbers,
			final int maxNumberDigits,
			final int maxStringBuffer,
			final int maxNestingDepth) {
		this(tmp, buffer, length, context, keyCache, valuesCache, typeLookup, errorInfo, unknownNumbers, maxNumberDigits, maxStringBuffer, maxNestingDepth);
		if (tmp == null) {
			throw new IllegalArgumentException("tmp buffer provided as null.");
		}
		if (length > buffer.length) {
			throw new IllegalArgumentException("length can't be longer than buffer.length");
		} else if (length < buffer.length) {
			buffer[length] = '\0';
		}
	}

	/**
	 * Will be removed. Exists only for backward compatibility
	 * @param stream process stream
	 * @throws IOException error reading from stream
	 */
	@Deprecated
	public final void reset(final InputStream stream) throws IOException {
		process(stream);
	}

	/**
	 * Will be removed. Exists only for backward compatibility
	 * @param size size of byte[] input to use
	 */
	@Deprecated
	final void reset(final int size) {
		process(null, size);
	}

	/**
	 * Reset reader after processing input
	 * It will release reference to provided byte[] or InputStream input
	 */
	final void reset() {
		this.buffer = this.originalBuffer;
		this.bufferLenWithExtraSpace = this.originalBufferLenWithExtraSpace;
		currentIndex = 0;
		this.length = 0;
		this.readLimit = 0;
		this.stream = null;
	}

	/**
	 * Bind input stream for processing.
	 * Stream will be processed in byte[] chunks.
	 * If stream is null, reference to stream will be released.
	 *
	 * @param stream set input stream
	 * @return itself
	 * @throws IOException unable to read from stream
	 */
	public final JsonReader<TContext> process(@Nullable final InputStream stream) throws IOException {
		this.currentPosition = 0;
		this.currentIndex = 0;
		this.preserveName = false;
		this.stream = stream;
		if (stream != null) {
			this.readLimit = this.length < bufferLenWithExtraSpace ? this.length : bufferLenWithExtraSpace;
			final int available = readFully(buffer, stream, 0);
			readLimit = available < bufferLenWithExtraSpace ? available : bufferLenWithExtraSpace;
			this.length = available;
		}
		return this;
	}

	/**
	 * Bind byte[] buffer for processing.
	 * If this method is used in combination with process(InputStream) this buffer will be used for processing chunks of stream.
	 * If null is sent for byte[] buffer, new length for valid input will be set for existing buffer.
	 *
	 * @param newBuffer new buffer to use for processing
	 * @param newLength length of buffer which can be used
	 * @return itself
	 */
	public final JsonReader<TContext> process(@Nullable final byte[] newBuffer, final int newLength) {
		if (newBuffer != null) {
			this.buffer = newBuffer;
			this.bufferLenWithExtraSpace = buffer.length - 38; //currently maximum padding is for uuid
		}
		if (newLength > buffer.length) {
			throw new IllegalArgumentException("length can't be longer than buffer.length");
		}
		currentIndex = 0;
		this.length = newLength;
		this.stream = null;
		this.readLimit = newLength;
		return this;
	}

	/**
	 * Valid length of the input buffer.
	 *
	 * @return size of JSON input
	 */
	public final int length() {
		return length;
	}

	@Override
	public String toString() {
		return new String(buffer, 0, length, StandardCharsets.UTF_8);
	}

	private static int readFully(final byte[] buffer, final InputStream stream, final int offset) throws IOException {
		int read;
		int position = offset;
		while (position < buffer.length
				&& (read = stream.read(buffer, position, buffer.length - position)) != -1) {
			position += read;
		}
		return position;
	}

	private static class EmptyEOFException extends EOFException {
		@Override
		public synchronized Throwable fillInStackTrace() {
			return this;
		}
	}
	private static final EOFException eof = new EmptyEOFException();

	boolean withStackTrace() {
		return errorInfo == ErrorInfo.WITH_STACK_TRACE;
	}

	/**
	 * Read next byte from the JSON input.
	 * If buffer has been read in full IOException will be thrown
	 *
	 * @return next byte
	 * @throws IOException when end of JSON input
	 */
	public final byte read() throws IOException {
		if (stream != null && currentIndex > readLimit) {
			prepareNextBlock();
		}
		if (currentIndex >= length) {
			throw ParsingException.create("Unexpected end of JSON input", eof, withStackTrace());
		}
		return last = buffer[currentIndex++];
	}

	private int prepareNextBlock() throws IOException {
		final boolean keepName = preserveName && nameEnd != -1 && tokenStart >= 0 && tokenStart < currentIndex;
		final int fromPosition = keepName ? tokenStart : currentIndex;
		final int len = length - fromPosition;
		System.arraycopy(buffer, fromPosition, buffer, 0, len);
		final int available = readFully(buffer, stream, len);
		currentPosition += fromPosition;
		if (available == len) {
			readLimit = length - fromPosition;
			length = readLimit;
		} else {
			readLimit = available < bufferLenWithExtraSpace ? available : bufferLenWithExtraSpace;
			this.length = available;
		}
		if (keepName) {
			tokenStart -= fromPosition;
			nameEnd -= fromPosition;
		}
		currentIndex -= fromPosition;
		return available;
	}

	final boolean isEndOfStream() throws IOException {
		if (stream == null) {
			return length == currentIndex;
		}
		if (length != currentIndex) {
			return false;
		}
		return prepareNextBlock() == 0;
	}

	/**
	 * Which was last byte read from the JSON input.
	 * JsonReader doesn't allow to go back, but it remembers previously read byte
	 *
	 * @return which was the last byte read
	 */
	public final byte last() {
		return last;
	}

	public String positionDescription() {
		return positionDescription(0);
	}

	public String positionDescription(int offset) {
		final StringBuilder error = new StringBuilder(60);
		positionDescription(offset, error);
		return error.toString();
	}

	private void positionDescription(int offset, StringBuilder error) {
		error.append("at position: ").append(positionInStream(offset));
		if (currentIndex > offset) {
			try {
				int maxLen = Math.min(currentIndex - offset, 20);
				String prefix = new String(buffer, currentIndex - offset - maxLen, maxLen, StandardCharsets.UTF_8);
				error.append(", following: `");
				error.append(prefix);
				error.append('`');
			} catch (Exception ignore) {
			}
		}
		if (currentIndex - offset < readLimit) {
			try {
				int maxLen = Math.min(readLimit - currentIndex + offset, 20);
				String suffix = new String(buffer, currentIndex - offset, maxLen, StandardCharsets.UTF_8);
				error.append(", before: `");
				error.append(suffix);
				error.append('`');
			} catch (Exception ignore) {
			}
		}
	}

	private final StringBuilder error = new StringBuilder(0);
	private final Formatter errorFormatter = new Formatter(error);

	public final ParsingException newParseError(final String description) {
		return newParseError(description, 0);
	}

	public final ParsingException newParseError(final String description, final int positionOffset) {
		if (errorInfo == ErrorInfo.MINIMAL) return ParsingException.create(description, false);
		error.setLength(0);
		error.append(description);
		error.append(". Found ");
		error.append((char)last);
		if (errorInfo == ErrorInfo.DESCRIPTION_ONLY) return ParsingException.create(error.toString(), false);
		error.append(" ");
		positionDescription(positionOffset, error);
		return ParsingException.create(error.toString(), withStackTrace());
	}

	public final ParsingException newParseErrorAt(final String description, final int positionOffset) {
		if (errorInfo == ErrorInfo.MINIMAL || errorInfo == ErrorInfo.DESCRIPTION_ONLY) {
			return ParsingException.create(description, false);
		}
		error.setLength(0);
		error.append(description);
		error.append(" ");
		positionDescription(positionOffset, error);
		return ParsingException.create(error.toString(), withStackTrace());
	}

	public final ParsingException newParseErrorAt(final String description, final int positionOffset, final Exception cause) {
		if (cause == null) throw new IllegalArgumentException("cause can't be null");
		if (errorInfo == ErrorInfo.MINIMAL) return ParsingException.create(description, cause, false);
		error.setLength(0);
		final String msg = cause.getMessage();
		if (msg != null && msg.length() > 0) {
			error.append(msg);
			if (!msg.endsWith(".")) {
				error.append(".");
			}
			error.append(" ");
		}
		error.append(description);
		if (errorInfo == ErrorInfo.DESCRIPTION_ONLY) return ParsingException.create(error.toString(), cause, false);
		error.append(" ");
		positionDescription(positionOffset, error);
		return ParsingException.create(error.toString(), withStackTrace());
	}

	public final ParsingException newParseErrorFormat(final String shortDescription, final int positionOffset, final String longDescriptionFormat, Object... arguments) {
		if (errorInfo == ErrorInfo.MINIMAL) return ParsingException.create(shortDescription, false);
		error.setLength(0);
		errorFormatter.format(longDescriptionFormat, arguments);
		if (errorInfo == ErrorInfo.DESCRIPTION_ONLY) return ParsingException.create(error.toString(), false);
		error.append(" ");
		positionDescription(positionOffset, error);
		return ParsingException.create(error.toString(), withStackTrace());
	}

	public final ParsingException newParseErrorWith(
			final String description, @Nullable Object argument) {
		return newParseErrorWith(description, 0, "", description, argument, "");
	}

	public final ParsingException newParseErrorWith(
			final String shortDescription,
			final int positionOffset,
			final String longDescriptionPrefix,
			final String longDescriptionMessage, @Nullable Object argument,
			final String longDescriptionSuffix) {
		if (errorInfo == ErrorInfo.MINIMAL) return ParsingException.create(shortDescription, false);
		error.setLength(0);
		error.append(longDescriptionPrefix);
		error.append(longDescriptionMessage);
		if (argument != null) {
			error.append(": '");
			error.append(argument.toString());
			error.append("'");
		}
		error.append(longDescriptionSuffix);
		if (errorInfo == ErrorInfo.DESCRIPTION_ONLY) return ParsingException.create(error.toString(), false);
		error.append(" ");
		positionDescription(positionOffset, error);
		return ParsingException.create(error.toString(), withStackTrace());
	}

	/**
	 * Enter a nested array or object during deserialization.
	 * Increments the current nesting depth and throws a {@link ParsingException}
	 * when the configured maximum nesting depth would be exceeded.
	 * Must be paired with {@link #exitNesting()} in a finally block.
	 *
	 * @throws ParsingException when maximum nesting depth is exceeded
	 */
	public final void enterNesting() throws ParsingException {
		if (nestingDepth >= maxNestingDepth) {
			throw newParseErrorWith("Maximum nesting depth limit exceeded", maxNestingDepth);
		}
		nestingDepth++;
	}

	/**
	 * Leave a nested array or object during deserialization.
	 * Must be called after {@link #enterNesting()}.
	 */
	public final void exitNesting() {
		nestingDepth--;
	}

	public final int getTokenStart() {
		return tokenStart;
	}

	public final int getCurrentIndex() {
		return currentIndex;
	}

	/**
	 * will be removed. not used anymore
	 *
	 * @return parsed chars from a number
	 */
	@Deprecated
	public final char[] readNumber() {
		tokenStart = currentIndex - 1;
		tmp[0] = (char) last;
		int i = 1;
		int ci = currentIndex;
		byte bb = last;
		while (i < tmp.length && ci < length) {
			bb = buffer[ci++];
			if (bb == ',' || bb == '}' || bb == ']') break;
			tmp[i++] = (char) bb;
		}
		currentIndex += i - 1;
		last = bb;
		return tmp;
	}

	public final int scanNumber() {
		tokenStart = currentIndex - 1;
		int i = 1;
		int ci = currentIndex;
		byte bb = last;
		while (ci < length) {
			bb = buffer[ci++];
			if (bb == ',' || bb == '}' || bb == ']') break;
			i++;
		}
		currentIndex += i - 1;
		last = bb;
		return tokenStart;
	}

	/**
	 * Post-state matches {@link #scanNumber()}; the caller must have consumed the token's
	 * first byte already (e.g. via getNextToken()) and stay within {@link #length()}.
	 */
	public final void advance(final int size) {
		tokenStart = currentIndex - 1;
		currentIndex += size;
		if (currentIndex < length) {
			last = buffer[currentIndex];
		}
	}

	final char[] prepareBuffer(final int start, final int len) throws ParsingException {
		if (len > maxNumberDigits) {
			throw newParseErrorWith("Too many digits detected in number", len, "", "Too many digits detected in number", len, "");
		}
		while (chars.length < len) {
			chars = Arrays.copyOf(chars, chars.length * 2);
		}
		final char[] _tmp = chars;
		final byte[] _buf = buffer;
		for (int i = 0; i < len; i++) {
			_tmp[i] = (char) _buf[start + i];
		}
		return _tmp;
	}

	final boolean allWhitespace(final int start, final int end) {
		final byte[] _buf = buffer;
		for (int i = start; i < end; i++) {
			if (!WHITESPACE[_buf[i] + 128]) return false;
		}
		return true;
	}

	final int findNonWhitespace(final int end) {
		final byte[] _buf = buffer;
		for (int i = end - 1; i > 0; i--) {
			if (!WHITESPACE[_buf[i] + 128]) return i + 1;
		}
		return 0;
	}

	/**
	 * Read simple ascii string. Will not use values cache to create instance.
	 *
	 * @return parsed string
	 * @throws ParsingException unable to parse string
	 */
	public final String readSimpleString() throws ParsingException {
		if (last != '"') throw newParseError("Expecting '\"' for string start");
		int i = 0;
		int ci = currentIndex;
		try {
			while (i < tmp.length) {
				final byte bb = buffer[ci++];
				if (bb == '"') break;
				tmp[i++] = (char) bb;
			}
		} catch (ArrayIndexOutOfBoundsException ignore) {
			throw newParseErrorAt("JSON string was not closed with a double quote", 0);
		}
		if (ci > length) throw newParseErrorAt("JSON string was not closed with a double quote", 0);
		currentIndex = ci;
		return new String(tmp, 0, i);
	}

	/**
	 * Read simple "ascii string" into temporary buffer.
	 * String length must be obtained through getTokenStart and getCurrentToken
	 *
	 * @return temporary buffer
	 * @throws ParsingException unable to parse string
	 */
	public final char[] readSimpleQuote() throws ParsingException {
		if (last != '"') throw newParseError("Expecting '\"' for string start");
		int ci = tokenStart = currentIndex;
		try {
			for (int i = 0; i < tmp.length; i++) {
				final byte bb = buffer[ci++];
				if (bb == '"') break;
				tmp[i] = (char) bb;
			}
		} catch (ArrayIndexOutOfBoundsException ignore) {
			throw newParseErrorAt("JSON string was not closed with a double quote", 0);
		}
		if (ci > length) throw newParseErrorAt("JSON string was not closed with a double quote", 0);
		currentIndex = ci;
		return tmp;
	}

	final int scanSimpleQuote() throws ParsingException {
		if (last != '"') throw newParseError("Expecting '\"' for string start");
		tokenStart = currentIndex;
		int ci = currentIndex;
		while (ci < length && buffer[ci] != '"') ci++;
		if (ci >= length) throw newParseErrorAt("JSON string was not closed with a double quote", 0);
		currentIndex = ci + 1;
		return tokenStart;
	}

	/**
	 * Read string from JSON input.
	 * If values cache is used, string will be looked up from the cache.
	 * <p>
	 * String value must start and end with a double quote (").
	 *
	 * @return parsed string
	 * @throws IOException error reading string input
	 */
	public final String readString() throws IOException {
		final int len = parseString();
		return valuesCache == null ? new String(chars, 0, len) : valuesCache.get(chars, len);
	}

	public final StringBuilder appendString(StringBuilder builder) throws IOException {
		final int len = parseString();
		builder.append(chars, 0, len);
		return builder;
	}

	public final StringBuffer appendString(StringBuffer buffer) throws IOException {
		final int len = parseString();
		buffer.append(chars, 0, len);
		return buffer;
	}

	final int parseString() throws IOException {
		final int startIndex = currentIndex;
		if (last != '"') throw newParseError("Expecting '\"' for string start");
		else if (currentIndex == length) throw newParseErrorAt("Premature end of JSON string", 0);

		byte bb;
		int ci = currentIndex;
		char[] _tmp = chars;
		final int remaining = length - currentIndex;
		int _tmpLen = _tmp.length < remaining ? _tmp.length : remaining;
		int i = 0;
		while (i < _tmpLen) {
			bb = buffer[ci++];
			if (bb == '"') {
				currentIndex = ci;
				return i;
			}
			// If we encounter a backslash, which is a beginning of an escape sequence
			// or a high bit was set - indicating an UTF-8 encoded multibyte character,
			// there is no chance that we can decode the string without instantiating
			// a temporary buffer, so quit this loop
			if ((bb ^ '\\') < 1) break;
			_tmp[i++] = (char) bb;
		}
		if (i == _tmp.length) {
			final int newSize = chars.length * 2;
			if (newSize > maxStringBuffer) {
				throw newParseErrorWith("Maximum string buffer limit exceeded", maxStringBuffer);
			}
			_tmp = chars = Arrays.copyOf(chars, newSize);
		}
		_tmpLen = _tmp.length;
		currentIndex = ci;
		int soFar = --currentIndex - startIndex;

		while (!isEndOfStream()) {
			int bc = read();
			if (bc == '"') {
				return soFar;
			}

			if (bc == '\\') {
				if (soFar >= _tmpLen - 6) {
					final int newSize = chars.length * 2;
					if (newSize > maxStringBuffer) {
						throw newParseErrorWith("Maximum string buffer limit exceeded", maxStringBuffer);
					}
					_tmp = chars = Arrays.copyOf(chars, newSize);
					_tmpLen = _tmp.length;
				}
				bc = read();

				switch (bc) {
					case 'b':
						bc = '\b';
						break;
					case 't':
						bc = '\t';
						break;
					case 'n':
						bc = '\n';
						break;
					case 'f':
						bc = '\f';
						break;
					case 'r':
						bc = '\r';
						break;
					case '"':
					case '/':
					case '\\':
						break;
					case 'u':
						bc = (hexToInt(read()) << 12) +
								(hexToInt(read()) << 8) +
								(hexToInt(read()) << 4) +
								hexToInt(read());
						break;

					default:
						throw newParseErrorWith("Invalid escape combination detected", bc);
				}
			} else if ((bc & 0x80) != 0) {
				if (soFar >= _tmpLen - 4) {
					final int newSize = chars.length * 2;
					if (newSize > maxStringBuffer) {
						throw newParseErrorWith("Maximum string buffer limit exceeded", maxStringBuffer);
					}
					_tmp = chars = Arrays.copyOf(chars, newSize);
					_tmpLen = _tmp.length;
				}
				final int u2 = read();
				if ((bc & 0xE0) == 0xC0) {
					bc = ((bc & 0x1F) << 6) + (u2 & 0x3F);
				} else {
					final int u3 = read();
					if ((bc & 0xF0) == 0xE0) {
						bc = ((bc & 0x0F) << 12) + ((u2 & 0x3F) << 6) + (u3 & 0x3F);
					} else {
						final int u4 = read();
						if ((bc & 0xF8) == 0xF0) {
							bc = ((bc & 0x07) << 18) + ((u2 & 0x3F) << 12) + ((u3 & 0x3F) << 6) + (u4 & 0x3F);
						} else {
							// there are legal 5 & 6 byte combinations, but none are _valid_
							throw newParseErrorAt("Invalid unicode character detected", 0);
						}

						if (bc >= 0x10000) {
							// check if valid unicode
							if (bc >= 0x110000) {
								throw newParseErrorAt("Invalid unicode character detected", 0);
							}

							// split surrogates
							final int sup = bc - 0x10000;
							_tmp[soFar++] = (char) ((sup >>> 10) + 0xd800);
							_tmp[soFar++] = (char) ((sup & 0x3ff) + 0xdc00);
							continue;
						}
					}
				}
			} else if (soFar >= _tmpLen) {
				final int newSize = chars.length * 2;
				if (newSize > maxStringBuffer) {
					throw newParseErrorWith("Maximum string buffer limit exceeded", maxStringBuffer);
				}
				_tmp = chars = Arrays.copyOf(chars, newSize);
				_tmpLen = _tmp.length;
			}

			_tmp[soFar++] = (char) bc;
		}
		throw newParseErrorAt("JSON string was not closed with a double quote", 0);
	}

	private int hexToInt(final int value) throws ParsingException {
		if (value >= '0' && value <= '9') return value - 0x30;
		if (value >= 'A' && value <= 'F') return value - 0x37;
		if (value >= 'a' && value <= 'f') return value - 0x57;
		throw newParseErrorWith("Could not parse unicode escape, expected a hexadecimal digit", value);
	}

	private boolean wasWhiteSpace() {
		switch (last) {
			case 9:
			case 10:
			case 11:
			case 12:
			case 13:
			case 32:
			case -96:
				return true;
			case -31:
				if (currentIndex + 1 < length && buffer[currentIndex] == -102 && buffer[currentIndex + 1] == -128) {
					currentIndex += 2;
					last = ' ';
					return true;
				}
				return false;
			case -30:
				if (currentIndex + 1 < length) {
					final byte b1 = buffer[currentIndex];
					final byte b2 = buffer[currentIndex + 1];
					if (b1 == -127 && b2 == -97) {
						currentIndex += 2;
						last = ' ';
						return true;
					}
					if (b1 != -128) return false;
					switch (b2) {
						case -128:
						case -127:
						case -126:
						case -125:
						case -124:
						case -123:
						case -122:
						case -121:
						case -120:
						case -119:
						case -118:
						case -88:
						case -87:
						case -81:
							currentIndex += 2;
							last = ' ';
							return true;
						default:
							return false;
					}
				} else {
					return false;
				}
			case -29:
				if (currentIndex + 1 < length && buffer[currentIndex] == -128 && buffer[currentIndex + 1] == -128) {
					currentIndex += 2;
					last = ' ';
					return true;
				}
				return false;
			default:
				return false;
		}
	}

	/**
	 * Read next token (byte) from input JSON.
	 * Whitespace will be skipped and next non-whitespace byte will be returned.
	 *
	 * @return next non-whitespace byte in the JSON input
	 * @throws IOException unable to get next byte (end of stream, ...)
	 */
	public final byte getNextToken() throws IOException {
		read();
		if (WHITESPACE[last + 128]) {
			while (wasWhiteSpace()) {
				read();
			}
		}
		return last;
	}

	public final long positionInStream() {
		return currentPosition + currentIndex;
	}

	public final long positionInStream(final int offset) {
		return currentPosition + currentIndex - offset;
	}

	public final int fillName() throws IOException {
		final int hash = calcHash();
		preserveName = nameEnd != -1;
		if (read() != ':') {
			if (!wasWhiteSpace() || getNextToken() != ':') {
				throw newParseError("Expecting ':' after attribute name");
			}
		}
		preserveName = false;
		return hash;
	}

	/**
	 * Deprecated: unused. Dispatch runs on the FNV-1a hash from {@link #fillName()}; this byte-sum
	 * prefilter belonged to an earlier two-level dispatch which is no longer emitted.
	 */
	@Deprecated
	public final int fillNameWeakHash() throws IOException {
		final int hash = calcWeakHash();
		preserveName = nameEnd != -1;
		if (read() != ':') {
			if (!wasWhiteSpace() || getNextToken() != ':') {
				throw newParseError("Expecting ':' after attribute name");
			}
		}
		preserveName = false;
		return hash;
	}

	public final int calcHash() throws IOException {
		if (last != '"') throw newParseError("Expecting '\"' for attribute name start");
		tokenStart = currentIndex;
		int ci = currentIndex;
		long hash = 0x811c9dc5;
		if (stream != null) {
			while (ci < readLimit) {
				final byte b = buffer[ci];
				if (b == '"') {
					break;
				}
				if (b == '\\') {
				// escaped keys hash the DECODED name: "\role" is CR+"ole" per spec, never "role"
					return scanDecodedName(false);
				}
				ci++;
				hash ^= b;
				hash *= 0x1000193;
			}
			if (ci >= readLimit) {
				return scanDecodedName(false);
			}
			nameEnd = currentIndex = ci + 1;
		} else {
			while (ci < length) {
				final byte b = buffer[ci];
				if (b == '"') {
					ci++;
					break;
				}
				if (b == '\\') {
					return scanDecodedName(false);
				}
				ci++;
				hash ^= b;
				hash *= 0x1000193;
			}
			nameEnd = currentIndex = ci;
		}
		return (int) hash;
	}

	/** Deprecated: unused, see {@link #fillNameWeakHash()}. */
	@Deprecated
	public final int calcWeakHash() throws IOException {
		if (last != '"') throw newParseError("Expecting '\"' for attribute name start");
		tokenStart = currentIndex;
		int ci = currentIndex;
		int hash = 0;
		if (stream != null) {
			while (ci < readLimit) {
				final byte b = buffer[ci];
				if (b == '"') {
					break;
				}
				if (b == '\\') {
					return scanDecodedName(true);
				}
				ci++;
				hash += b;
			}
			if (ci >= readLimit) {
				return scanDecodedName(true);
			}
			nameEnd = currentIndex = ci + 1;
		} else {
			while (ci < length) {
				final byte b = buffer[ci];
				if (b == '"') {
					ci++;
					break;
				}
				if (b == '\\') {
					return scanDecodedName(true);
				}
				ci++;
				hash += b;
			}
			nameEnd = currentIndex = ci;
		}
		return hash;
	}

	public final int getLastHash() {
		if (nameEnd == -1) {
			// decoded name lives in chars[] — recompute the same hash the scan produced
			return (int) hashCharsUtf8(lastNameLen);
		}
		long hash = 0x811c9dc5;
		int i = tokenStart;
		int end = nameEnd - 1;
		while (i < end) {
			final byte b = buffer[i++];
			hash ^= b;
			hash *= 0x1000193;
		}
		return (int)hash;
	}

	private int lastNameLen;

	private int scanDecodedName(final boolean weak) throws IOException {
		nameEnd = -1;
		preserveName = false;
		final int len = parseString();
		lastNameLen = len;
		return weak ? weakHashCharsUtf8(len) : (int) hashCharsUtf8(len);
	}

	private long hashCharsUtf8(final int len) {
		long hash = 0x811c9dc5L;
		final char[] c = chars;
		int i = 0;
		while (i < len) {
			int ch = c[i];
			i++;
			int cp = ch;
			if (ch >= 0xD800 && ch < 0xDC00 && i < len && c[i] >= 0xDC00 && c[i] < 0xE000) {
				cp = Character.toCodePoint((char) ch, c[i]);
				i++;
			}
			if (cp < 0x80) {
				hash ^= cp;
				hash *= 0x1000193L;
			} else if (cp < 0x800) {
				hash ^= (byte) (0xC0 | (cp >> 6));
				hash *= 0x1000193L;
				hash ^= (byte) (0x80 | (cp & 0x3F));
				hash *= 0x1000193L;
			} else if (cp < 0x10000) {
				hash ^= (byte) (0xE0 | (cp >> 12));
				hash *= 0x1000193L;
				hash ^= (byte) (0x80 | ((cp >> 6) & 0x3F));
				hash *= 0x1000193L;
				hash ^= (byte) (0x80 | (cp & 0x3F));
				hash *= 0x1000193L;
			} else {
				hash ^= (byte) (0xF0 | (cp >> 18));
				hash *= 0x1000193L;
				hash ^= (byte) (0x80 | ((cp >> 12) & 0x3F));
				hash *= 0x1000193L;
				hash ^= (byte) (0x80 | ((cp >> 6) & 0x3F));
				hash *= 0x1000193L;
				hash ^= (byte) (0x80 | (cp & 0x3F));
				hash *= 0x1000193L;
			}
		}
		return hash;
	}

	private int weakHashCharsUtf8(final int len) {
		int hash = 0;
		final char[] c = chars;
		int i = 0;
		while (i < len) {
			int ch = c[i];
			i++;
			int cp = ch;
			if (ch >= 0xD800 && ch < 0xDC00 && i < len && c[i] >= 0xDC00 && c[i] < 0xE000) {
				cp = Character.toCodePoint((char) ch, c[i]);
				i++;
			}
			if (cp < 0x80) {
				hash += cp;
			} else if (cp < 0x800) {
				hash += (byte) (0xC0 | (cp >> 6));
				hash += (byte) (0x80 | (cp & 0x3F));
			} else if (cp < 0x10000) {
				hash += (byte) (0xE0 | (cp >> 12));
				hash += (byte) (0x80 | ((cp >> 6) & 0x3F));
				hash += (byte) (0x80 | (cp & 0x3F));
			} else {
				hash += (byte) (0xF0 | (cp >> 18));
				hash += (byte) (0x80 | ((cp >> 12) & 0x3F));
				hash += (byte) (0x80 | ((cp >> 6) & 0x3F));
				hash += (byte) (0x80 | (cp & 0x3F));
			}
		}
		return hash;
	}

	public final boolean wasLastName(final String name) {
		// NOT stream-guarded on purpose: nameEnd == -1 occurs in buffer mode too (scanDecodedName)
		if (nameEnd == -1) {
			if (name.length() != lastNameLen) {
				return false;
			}
			for (int i = 0; i < name.length(); i++) {
				if (name.charAt(i) != chars[i]) {
					return false;
				}
			}
			return true;
		}
		if (name.length() != nameEnd - tokenStart - 1) {
			return false;
		}
		//TODO: not correct with escaping
		for (int i = 0; i < name.length(); i++) {
			if (name.charAt(i) != buffer[tokenStart + i]) {
				return false;
			}
		}
		return true;
	}

	public final boolean wasLastName(final byte[] name) {
		// NOT stream-guarded on purpose: nameEnd == -1 occurs in buffer mode too (scanDecodedName)
		if (nameEnd == -1) {
			if (name.length != lastNameLen) {
				return false;
			}
			for (int i = 0; i < name.length; i++) {
				if (name[i] != chars[i]) {
					return false;
				}
			}
			return true;
		}
		if (name.length != nameEnd - tokenStart - 1) {
			return false;
		}
		for (int i = 0; i < name.length; i++) {
			if (name[i] != buffer[tokenStart + i]) {
				return false;
			}
		}
		return true;
	}

	public final String getLastName() throws IOException {
		// NOT stream-guarded on purpose: nameEnd == -1 occurs in buffer mode too (scanDecodedName)
		if (nameEnd == -1) {
			return new String(chars, 0, lastNameLen);
		}
		return new String(buffer, tokenStart, nameEnd - tokenStart - 1, "UTF-8");
	}

	private byte skipString() throws IOException {
		byte c = read();
		boolean inEscape = false;
		while (c != '"' || inEscape) {
			inEscape = !inEscape && c == '\\';
			c = read();
		}
		return getNextToken();
	}

	/**
	 * Skip to next non-whitespace token (byte)
	 * Will not allocate memory while skipping over JSON input.
	 *
	 * @return next non-whitespace byte
	 * @throws IOException unable to read next byte (end of stream, invalid JSON, ...)
	 */
	public final byte skip() throws IOException {
		if (last == '"') return skipString();
		if (last == '{') {
			byte nextToken = getNextToken();
			if (nextToken == '}') return getNextToken();
			if (nextToken == '"') {
				nextToken = skipString();
			} else {
				throw newParseError("Expecting '\"' for attribute name");
			}
			if (nextToken != ':') throw newParseError("Expecting ':' after attribute name");
			getNextToken();
			nextToken = skip();
			while (nextToken == ',') {
				nextToken = getNextToken();
				if (nextToken == '"') {
					nextToken = skipString();
				} else {
					throw newParseError("Expecting '\"' for attribute name");
				}
				if (nextToken != ':') throw newParseError("Expecting ':' after attribute name");
				getNextToken();
				nextToken = skip();
			}
			if (nextToken != '}') throw newParseError("Expecting '}' for object end");
			return getNextToken();
		}
		if (last == '[') {
			getNextToken();
			byte nextToken = skip();
			while (nextToken == ',') {
				getNextToken();
				nextToken = skip();
			}
			if (nextToken != ']') throw newParseError("Expecting ']' for array end");
			return getNextToken();
		}
		if (last == 'n') {
			if (!wasNull()) throw newParseErrorAt("Expecting 'null' for null constant", 0);
			return getNextToken();
		}
		if (last == 't') {
			if (!wasTrue()) throw newParseErrorAt("Expecting 'true' for true constant", 0);
			return getNextToken();
		}
		if (last == 'f') {
			if (!wasFalse()) throw newParseErrorAt("Expecting 'false' for false constant", 0);
			return getNextToken();
		}
		while (last != ',' && last != '}' && last != ']') {
			read();
		}
		return last;
	}

	/**
	 * will be removed
	 *
	 * @return not used anymore
	 * @throws IOException throws if invalid JSON detected
	 */
	@Deprecated
	public String readNext() throws IOException {
		final int start = currentIndex - 1;
		skip();
		return new String(buffer, start, currentIndex - start - 1, "UTF-8");
	}

	public final byte[] readBase64() throws IOException {
		if (stream != null && Base64.findEnd(buffer, currentIndex) == buffer.length) {
			final int len = parseString();
			final byte[] input = new byte[len];
			for (int i = 0; i < input.length; i++) {
				input[i] = (byte) chars[i];
			}
			return Base64.decodeFast(input, 0, len);
		}
		if (last != '"') throw newParseError("Expecting '\"' for base64 start");
		final int start = currentIndex;
		final int end = Base64.findEnd(buffer, start);
		last = buffer[end];
		if (last != '"') throw newParseError("Expecting '\"' for base64 end");
		final byte[] result = Base64.decodeFast(buffer, start, end);
		if (result.length == 0 && end > start) {
			throw newParseErrorAt("Invalid base64 detected", 0);
		}
		currentIndex = end + 1;
		return result;
	}

	/**
	 * Read key value of JSON input.
	 * If key cache is used, it will be looked up from there.
	 *
	 * @return parsed key value
	 * @throws IOException unable to parse string input
	 */
	public final String readKey() throws IOException {
		final int len = parseString();
		final String key = keyCache != null ? keyCache.get(chars, len) : new String(chars, 0, len);
		if (getNextToken() != ':') throw newParseError("Expecting ':' after attribute name");
		getNextToken();
		return key;
	}

	/**
	 * Custom objects can be deserialized based on the implementation specified through this interface.
	 * Annotation processor creates custom deserializers at compile time and registers them into DslJson.
	 *
	 * @param <T> type
	 */
	public interface ReadObject<T> {
		@Nullable
		T read(JsonReader reader) throws IOException;
	}

	/**
	 * Existing instances can be provided as target for deserialization.
	 * Annotation processor creates custom deserializers at compile time and registers them into DslJson.
	 *
	 * @param <T> type
	 */
	public interface BindObject<T> {
		T bind(JsonReader reader, T instance) throws IOException;
	}

	public interface ReadJsonObject<T extends JsonObject> {
		@Nullable
		T deserialize(JsonReader reader) throws IOException;
	}

	/**
	 * Checks if 'null' value is at current position.
	 * This means last read byte was 'n' and 'ull' are next three bytes.
	 * If last byte was n but next three are not 'ull' it will throw since that is not a valid JSON construct.
	 *
	 * @return true if 'null' value is at current position
	 * @throws ParsingException invalid 'null' value detected
	 */
	public final boolean wasNull() throws ParsingException {
		if (last == 'n') {
			if (currentIndex + 2 < length && buffer[currentIndex] == 'u'
					&& buffer[currentIndex + 1] == 'l' && buffer[currentIndex + 2] == 'l') {
				currentIndex += 3;
				last = 'l';
				return true;
			}
			throw newParseErrorAt("Invalid null constant found", 0);
		}
		return false;
	}

	/**
	 * Checks if 'true' value is at current position.
	 * This means last read byte was 't' and 'rue' are next three bytes.
	 * If last byte was t but next three are not 'rue' it will throw since that is not a valid JSON construct.
	 *
	 * @return true if 'true' value is at current position
	 * @throws ParsingException invalid 'true' value detected
	 */
	public final boolean wasTrue() throws ParsingException {
		if (last == 't') {
			if (currentIndex + 2 < length && buffer[currentIndex] == 'r'
					&& buffer[currentIndex + 1] == 'u' && buffer[currentIndex + 2] == 'e') {
				currentIndex += 3;
				last = 'e';
				return true;
			}
			throw newParseErrorAt("Invalid true constant found", 0);
		}
		return false;
	}

	/**
	 * Checks if 'false' value is at current position.
	 * This means last read byte was 'f' and 'alse' are next four bytes.
	 * If last byte was f but next four are not 'alse' it will throw since that is not a valid JSON construct.
	 *
	 * @return true if 'false' value is at current position
	 * @throws ParsingException invalid 'false' value detected
	 */
	public final boolean wasFalse() throws ParsingException {
		if (last == 'f') {
			if (currentIndex + 3 < length && buffer[currentIndex] == 'a'
					&& buffer[currentIndex + 1] == 'l' && buffer[currentIndex + 2] == 's'
					&& buffer[currentIndex + 3] == 'e') {
				currentIndex += 4;
				last = 'e';
				return true;
			}
			throw newParseErrorAt("Invalid false constant found", 0);
		}
		return false;
	}

	/**
	 * Will advance to next token and check if it's comma
	 *
	 * @throws IOException it's not comma
	 */
	public final void comma() throws IOException {
		if (getNextToken() != ',') {
			if (currentIndex >= length) throw newParseErrorAt("Unexpected end in JSON", 0, eof);
			throw newParseError("Expecting ','");
		}
	}

	/**
	 * Will advance to next token and check if it's semicolon
	 *
	 * @throws IOException it's not semicolon
	 */
	public final void semicolon() throws IOException {
		if (getNextToken() != ':') {
			if (currentIndex >= length) throw newParseErrorAt("Unexpected end in JSON", 0, eof);
			throw newParseError("Expecting ':'");
		}
	}

	/**
	 * Will advance to next token and check if it's array start
	 *
	 * @throws IOException it's not array start
	 */
	public final void startArray() throws IOException {
		if (getNextToken() != '[') {
			if (currentIndex >= length) throw newParseErrorAt("Unexpected end in JSON", 0, eof);
			throw newParseError("Expecting '[' as array start");
		}
	}

	/**
	 * Will advance to next token and check if it's array end
	 *
	 * @throws IOException it's not array end
	 */
	public final void endArray() throws IOException {
		if (getNextToken() != ']') {
			if (currentIndex >= length) throw newParseErrorAt("Unexpected end in JSON", 0, eof);
			throw newParseError("Expecting ']' as array end");
		}
	}

	/**
	 * Will advance to next token and check if it's object start
	 *
	 * @throws IOException it's not object start
	 */
	public final void startObject() throws IOException {
		if (getNextToken() != '{') {
			if (currentIndex >= length) throw newParseErrorAt("Unexpected end in JSON", 0, eof);
			throw newParseError("Expecting '{' as object start");
		}
	}

	/**
	 * Will advance to next token and check it it's object end
	 *
	 * @throws IOException it's not object end
	 */
	public final void endObject() throws IOException {
		if (getNextToken() != '}') {
			if (currentIndex >= length) throw newParseErrorAt("Unexpected end in JSON", 0, eof);
			throw newParseError("Expecting '}' as object end");
		}
	}

	public final void startAttribute(final String name) throws IOException {
		do {
			if (getNextToken() != '"') throw newParseError("Expecting '\"' as attribute start");
			fillNameWeakHash();
			if (wasLastName(name)) return;
			getNextToken();
		} while (skip() == ',');
		throw newParseErrorWith("Unable to find attribute", name);
	}

	/**
	 * Check if the last read token is an array end
	 *
	 * @throws IOException it's not array end
	 */
	public final void checkArrayEnd() throws IOException {
		if (last != ']') {
			if (currentIndex >= length) throw newParseErrorAt("Unexpected end of JSON in collection", 0, eof);
			throw newParseError("Expecting ']' as array end");
		}
	}

	/**
	 * Check if the last read token is an object end
	 *
	 * @throws IOException it's not object end
	 */
	public final void checkObjectEnd() throws IOException {
		if (last != '}') {
			if (currentIndex >= length) throw newParseErrorAt("Unexpected end of JSON in object", 0, eof);
			throw newParseError("Expecting '}' as object end");
		}
	}

	@Nullable
	private Object readNull(final Class<?> manifest) throws IOException {
		if (!wasNull()) throw newParseErrorAt("Expecting 'null' as null constant", 0);
		if (manifest.isPrimitive()) {
			if (manifest == int.class) return 0;
			else if (manifest == long.class) return 0L;
			else if (manifest == short.class) return (short)0;
			else if (manifest == byte.class) return (byte)0;
			else if (manifest == float.class) return 0f;
			else if (manifest == double.class) return 0d;
			else if (manifest == boolean.class) return false;
			else if (manifest == char.class) return '\0';
		}
		return null;
	}

	/**
	 * Will advance to next token and read the JSON into specified type
	 *
	 * @param manifest type to read into
	 * @param <T> type
	 * @return new instance from input JSON
	 * @throws IOException unable to process JSON
	 */
	@SuppressWarnings("unchecked")
	@Nullable
	public final <T> T next(final Class<T> manifest) throws IOException {
		if (manifest == null) throw new IllegalArgumentException("manifest can't be null");
		if (typeLookup == null) throw new ConfigurationException("typeLookup is not defined for this JsonReader. Unable to lookup specified type " + manifest);
		if (this.getNextToken() == 'n') {
			return (T)readNull(manifest);
		}
		final ReadObject<T> reader = typeLookup.tryFindReader(manifest);
		if (reader == null) {
			throw new ConfigurationException("Reader not found for " + manifest + ". Check if reader was registered");
		}
		return reader.read(this);
	}

	/**
	 * Will advance to next token and read the JSON into specified type
	 *
	 * @param reader reader to use
	 * @param <T> type
	 * @return new instance from input JSON
	 * @throws IOException unable to process JSON
	 */
	@Nullable
	public final <T> T next(final ReadObject<T> reader) throws IOException {
		if (reader == null) throw new IllegalArgumentException("reader can't be null");
		if (this.getNextToken() == 'n') {
			if (!wasNull()) throw newParseErrorAt("Expecting 'null' as null constant", 0);
			return null;
		}
		return reader.read(this);
	}

	/**
	 * Will advance to next token and bind the JSON to provided instance
	 *
	 * @param manifest type to read into
	 * @param instance instance to bind
	 * @param <T> type
	 * @return bound instance
	 * @throws IOException unable to process JSON
	 */
	@SuppressWarnings("unchecked")
	@Nullable
	public final <T> T next(final Class<T> manifest, final T instance) throws IOException {
		if (manifest == null) throw new IllegalArgumentException("manifest can't be null");
		if (instance == null) throw new IllegalArgumentException("instance can't be null");
		if (typeLookup == null) throw new ConfigurationException("typeLookup is not defined for this JsonReader. Unable to lookup specified type " + manifest);
		if (this.getNextToken() == 'n') {
			return (T)readNull(manifest);
		}
		final BindObject<T> binder = typeLookup.tryFindBinder(manifest);
		if (binder == null) throw new ConfigurationException("Binder not found for " + manifest + ". Check if binder was registered");
		return binder.bind(this, instance);
	}

	/**
	 * Will advance to next token and bind the JSON to provided instance
	 *
	 * @param binder binder to use
	 * @param instance instance to bind
	 * @param <T> type
	 * @return bound instance
	 * @throws IOException unable to process JSON
	 */
	@SuppressWarnings("unchecked")
	@Nullable
	public final <T> T next(final BindObject<T> binder, final T instance) throws IOException {
		if (binder == null) throw new IllegalArgumentException("binder can't be null");
		if (instance == null) throw new IllegalArgumentException("instance can't be null");
		if (this.getNextToken() == 'n') {
			if (!wasNull()) throw newParseErrorAt("Expecting 'null' as null constant", 0);
			return null;
		}
		return binder.bind(this, instance);
	}

	@Nullable
	public final <T> ArrayList<T> readCollection(final ReadObject<T> readObject) throws IOException {
		if (wasNull()) return null;
		if (last != '[') throw newParseError("Expecting '[' as collection start");
		if (getNextToken() == ']') return new ArrayList<T>(0);
		final ArrayList<T> res = new ArrayList<T>(4);
		res.add(readObject.read(this));
		while (getNextToken() == ',') {
			getNextToken();
			res.add(readObject.read(this));
		}
		checkArrayEnd();
		return res;
	}

	@Nullable
	public final <T> LinkedHashSet<T> readSet(final ReadObject<T> readObject) throws IOException {
		if (wasNull()) return null;
		if (last != '[') throw newParseError("Expecting '[' as set start");
		if (getNextToken() == ']') return new LinkedHashSet<T>(0);
		final LinkedHashSet<T> res = new LinkedHashSet<T>(4);
		res.add(readObject.read(this));
		while (getNextToken() == ',') {
			getNextToken();
			res.add(readObject.read(this));
		}
		checkArrayEnd();
		return res;
	}

	@Nullable
	public final <K, V> LinkedHashMap<K, V> readMap(final ReadObject<K> readKey, final ReadObject<V> readValue) throws IOException {
		if (wasNull()) return null;
		if (last != '{') throw newParseError("Expecting '{' as map start");
		if (getNextToken() == '}') return new LinkedHashMap<K, V>(0);
		final LinkedHashMap<K, V> res = new LinkedHashMap<K, V>(4);
		K key = readKey.read(this);
		if (key == null) throw newParseErrorAt("Null detected as key", 0);
		if (getNextToken() != ':') throw newParseError("Expecting ':' after key attribute");
		getNextToken();
		V value = readValue.read(this);
		res.put(key, value);
		while (getNextToken() == ',') {
			getNextToken();
			key = readKey.read(this);
			if (key == null) throw newParseErrorAt("Null detected as key", 0);
			if (getNextToken() != ':') throw newParseError("Expecting ':' after key attribute");
			getNextToken();
			value = readValue.read(this);
			res.put(key, value);
		}
		checkObjectEnd();
		return res;
	}

	@Nullable
	public final <T> T[] readArray(final ReadObject<T> readObject, final T[] emptyArray) throws IOException {
		if (wasNull()) return null;
		if (last != '[') throw newParseError("Expecting '[' as array start");
		if (getNextToken() == ']') return emptyArray;
		final ArrayList<T> res = new ArrayList<T>(4);
		res.add(readObject.read(this));
		while (getNextToken() == ',') {
			getNextToken();
			res.add(readObject.read(this));
		}
		checkArrayEnd();
		return res.toArray(emptyArray);
	}

	public final <T, S extends T> ArrayList<T> deserializeCollection(final ReadObject<S> readObject) throws IOException {
		final ArrayList<T> res = new ArrayList<T>(4);
		deserializeCollection(readObject, res);
		return res;
	}

	public final <T, S extends T> void deserializeCollection(final ReadObject<S> readObject, final Collection<T> res) throws IOException {
		res.add(readObject.read(this));
		while (getNextToken() == ',') {
			getNextToken();
			res.add(readObject.read(this));
		}
		checkArrayEnd();
	}

	public final <T, S extends T> ArrayList<T> deserializeNullableCollection(final ReadObject<S> readObject) throws IOException {
		final ArrayList<T> res = new ArrayList<T>(4);
		deserializeNullableCollection(readObject, res);
		return res;
	}

	public final <T, S extends T> void deserializeNullableCollection(final ReadObject<S> readObject, final Collection<T> res) throws IOException {
		if (wasNull()) {
			res.add(null);
		} else {
			res.add(readObject.read(this));
		}
		while (getNextToken() == ',') {
			getNextToken();
			if (wasNull()) {
				res.add(null);
			} else {
				res.add(readObject.read(this));
			}
		}
		checkArrayEnd();
	}

	public final <T extends JsonObject> ArrayList<T> deserializeCollection(final ReadJsonObject<T> readObject) throws IOException {
		final ArrayList<T> res = new ArrayList<T>(4);
		deserializeCollection(readObject, res);
		return res;
	}

	public final <T extends JsonObject> void deserializeCollection(final ReadJsonObject<T> readObject, final Collection<T> res) throws IOException {
		if (last == '{') {
			getNextToken();
			res.add(readObject.deserialize(this));
		} else throw newParseError("Expecting '{' as collection start");
		while (getNextToken() == ',') {
			if (getNextToken() == '{') {
				getNextToken();
				res.add(readObject.deserialize(this));
			} else throw newParseError("Expecting '{' as object start within a collection");
		}
		checkArrayEnd();
	}

	public final <T extends JsonObject> ArrayList<T> deserializeNullableCollection(final ReadJsonObject<T> readObject) throws IOException {
		final ArrayList<T> res = new ArrayList<T>(4);
		deserializeNullableCollection(readObject, res);
		return res;
	}

	public final <T extends JsonObject> void deserializeNullableCollection(final ReadJsonObject<T> readObject, final Collection<T> res) throws IOException {
		if (last == '{') {
			getNextToken();
			res.add(readObject.deserialize(this));
		} else if (wasNull()) {
			res.add(null);
		} else throw newParseError("Expecting '{' as collection start");
		while (getNextToken() == ',') {
			if (getNextToken() == '{') {
				getNextToken();
				res.add(readObject.deserialize(this));
			} else if (wasNull()) {
				res.add(null);
			} else throw newParseError("Expecting '{' as object start within a collection");
		}
		checkArrayEnd();
	}

	public final <T> Iterator<T> iterateOver(final JsonReader.ReadObject<T> reader) {
		return new WithReader<T>(reader, this);
	}

	public final <T extends JsonObject> Iterator<T> iterateOver(final JsonReader.ReadJsonObject<T> reader) {
		return new WithObjectReader<T>(reader, this);
	}

	private static class WithReader<T> implements Iterator<T> {
		private final JsonReader.ReadObject<T> reader;
		private final JsonReader json;

		private boolean hasNext;

		WithReader(JsonReader.ReadObject<T> reader, JsonReader json) {
			this.reader = reader;
			this.json = json;
			hasNext = true;
		}

		@Override
		public boolean hasNext() {
			return hasNext;
		}

		@Override
		public void remove() {
		}

		@Nullable
		@Override
		public T next() {
			try {
				byte nextToken = json.last();
				final T instance;
				if (nextToken == 'n') {
					if (!json.wasNull()) throw json.newParseErrorAt("Expecting 'null' as null constant", 0);
					instance = null;
				} else {
					instance = reader.read(json);
				}
				hasNext = json.getNextToken() == ',';
				if (hasNext) {
					json.getNextToken();
				} else {
					if (json.last() != ']') throw json.newParseError("Expecting ']' for iteration end");
					//TODO: ideally we should release stream bound to reader
				}
				return instance;
			} catch (IOException e) {
				throw new SerializationException(e);
			}
		}
	}

	private static class WithObjectReader<T extends JsonObject> implements Iterator<T> {
		private final JsonReader.ReadJsonObject<T> reader;
		private final JsonReader json;

		private boolean hasNext;

		WithObjectReader(JsonReader.ReadJsonObject<T> reader, JsonReader json) {
			this.reader = reader;
			this.json = json;
			hasNext = true;
		}

		@Override
		public boolean hasNext() {
			return hasNext;
		}

		@Override
		public void remove() {
		}

		@Nullable
		@Override
		public T next() {
			try {
				byte nextToken = json.last();
				final T instance;
				if (nextToken == 'n') {
					if (!json.wasNull()) throw json.newParseErrorAt("Expecting 'null' as null constant", 0);
					instance = null;
				} else if (nextToken == '{') {
					json.getNextToken();
					instance = reader.deserialize(json);
				} else {
					throw json.newParseError("Expecting '{' for object start in iteration");
				}
				hasNext = json.getNextToken() == ',';
				if (hasNext) {
					json.getNextToken();
				} else {
					if (json.last() != ']') throw json.newParseError("Expecting ']' for iteration end");
					//TODO: ideally we should release stream bound to reader
				}
				return instance;
			} catch (IOException e) {
				throw new SerializationException(e);
			}
		}
	}
}
