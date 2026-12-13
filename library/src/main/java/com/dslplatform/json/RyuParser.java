package com.dslplatform.json;

/**
 * <p>
 * Java port of the s2d/s2f core of the Ryu algorithm (Ulf Adams, see
 * https://www.ryu-lang.org / github.com/ulfjack/ryu). Unlike a fixed-precision
 * approximation this implementation always produces exactly the same result as
 * {@link Double#parseDouble(String)} and {@link Float#parseFloat(String)}
 * (round-half-to-even), for any number of digits, and it performs no
 * allocations: numbers that fit in a single {@code long} are handled with 64-bit
 * arithmetic only, longer ones use a per-thread scratch buffer.
 */
final class RyuParser {

	/** floor(log2(10) * 2^40). */
	private static final long LOG2_10_F40 = 3652498566964L;

	/** Largest n such that 5^n fits in a positive long. */
	private static final int MAX_POW5_LONG = 27;

	/** 5^n for n = 0..tableSize-1, little-endian base 2^64. Grown on demand. */
	private static Pow5Table POW5_TABLE = buildPow5Table(900);

	/** 5^n for n = 0..MAX_POW5_LONG (single-word values). */
	private static final long[] POW5_LONG = new long[MAX_POW5_LONG + 1];

	static {
		for (int i = 0; i <= MAX_POW5_LONG; i++) {
			POW5_LONG[i] = POW5_TABLE.values[i][0];
		}
	}

	// exact in float for j <= 10 (5^j < 2^24); double powers of ten stay exact up to 1e22 (5^22 < 2^53)
	private static final float[] POW_10F = { 1e1f, 1e2f, 1e3f, 1e4f, 1e5f, 1e6f, 1e7f, 1e8f, 1e9f, 1e10f };

	private static final double[] POW_10 = {
			1e1,  1e2,  1e3,  1e4,  1e5, 1e6, 1e7, 1e8,  1e9,
			1e10, 1e11, 1e12, 1e13, 1e14, 1e15, 1e16, 1e17, 1e18, 1e19,
			1e20, 1e21, 1e22, 1e23, 1e24, 1e25, 1e26, 1e27, 1e28, 1e29,
			1e30, 1e31, 1e32, 1e33, 1e34, 1e35, 1e36, 1e37, 1e38, 1e39,
			1e40, 1e41, 1e42, 1e43, 1e44, 1e45, 1e46, 1e47, 1e48, 1e49,
			1e50, 1e51, 1e52, 1e53, 1e54, 1e55, 1e56, 1e57, 1e58, 1e59,
			1e60, 1e61, 1e62, 1e63, 1e64, 1e65
	};

	private long[] scratch = new long[64];
	private final Parsed parsed = new Parsed();

	private static final class Pow5Table {
		final long[][] values;
		final int[] words;
		final int[] bitLen;

		Pow5Table(final long[][] values, final int[] words, final int[] bitLen) {
			this.values = values;
			this.words = words;
			this.bitLen = bitLen;
		}
	}

	private static void ensurePow5(final int n) {
		if (n < POW5_TABLE.values.length) return;
		final int newSize = Math.max(n + 1, POW5_TABLE.values.length * 2);
		POW5_TABLE = buildPow5Table(newSize);
	}

	private static Pow5Table buildPow5Table(final int size) {
		final long[][] values = new long[size][];
		final int[] words = new int[size];
		final int[] bitLen = new int[size];
		long[] cur = {1};
		for (int i = 0; i < size; i++) {
			values[i] = cur;
			words[i] = cur.length;
			bitLen[i] = bitLength(cur, 0, cur.length);
			if (i + 1 < size) cur = mulBy5(cur);
		}
		return new Pow5Table(values, words, bitLen);
	}

	private static long[] mulBy5(final long[] a) {
		final int n = a.length;
		final long[] out = new long[n + 1];
		long carry = 0;
		for (int i = 0; i < n; i++) {
			final long lo = a[i] * 5;
			final long hi = mulHi(a[i], 5);
			final long sum = lo + carry;
			out[i] = sum;
			carry = hi + (Long.compareUnsigned(sum, lo) < 0 ? 1L : 0L);
		}
		if (carry != 0) out[n] = carry;
		int m = out.length;
		while (m > 1 && out[m - 1] == 0) m--;
		return m == out.length ? out : java.util.Arrays.copyOf(out, m);
	}

	/** Parsed significand and exponent of a number literal. */
	private static final class Parsed {
		long mLong;      // M when bigWords == 0
		int bigWords;    // word count of M in scratch[0..bigWords) (0 => use mLong)
		int totalDigits; // digit characters consumed
		int firstNonZero;// index (in the digit stream) of the first non-zero digit, -1 if none
		int exp;         // decimal exponent E = exponentPart - fractionDigitCount
		boolean negative;

	}

	double parseDouble(final JsonReader reader, final byte[] buf, final int start, final int end) throws ParsingException {
		final double fast = tryFastDouble(buf, start, end);
		if (!Double.isNaN(fast)) return fast;
		return toDouble(scan(reader, buf, start, end));
	}

	private double tryFastDouble(final byte[] buf, final int start, final int end) {
		if (end - start > 18) return Double.NaN;
		int i = start;
		final boolean neg = buf[i] == '-';
		if (neg) i++;
		if (i == end) return Double.NaN;
		long m = 0;
		int digits = 0;
		int fracCount = 0;
		if (i < end) {
			final int c = buf[i];
			if (c >= '0' && c <= '9') {
				if (c == '0' && i + 1 < end && buf[i + 1] >= '0' && buf[i + 1] <= '9') return Double.NaN;
				m = c - '0';
				digits = 1;
				i++;
				for (; i < end; i++) {
					final int d = buf[i];
					if (d < '0' || d > '9') break;
					m = m * 10 + (d - '0');
				}
			}
		}
		if (digits == 0 && i < end && buf[i] == '.') return Double.NaN;   // ".5": the scan rejects it - defer
		if (i < end && buf[i] == '.') {
			i++;
			if (i == end) return Double.NaN;
			for (; i < end; i++) {
				final int c = buf[i];
				if (c < '0' || c > '9') break;
				m = m * 10 + (c - '0');
				fracCount++;
			}
		}
		int expPart = 0;
		if (i < end && (buf[i] == 'e' || buf[i] == 'E')) {
			i++;
			boolean expNeg = false;
			if (i < end && (buf[i] == '-' || buf[i] == '+')) { expNeg = buf[i] == '-'; i++; }
			final int expStart = i;
			boolean saturated = false;
			for (; i < end; i++) {
				final int c = buf[i];
				if (c < '0' || c > '9') break;
				if (!saturated) {
					expPart = expPart * 10 + (c - '0');
					if (expPart > 10000) {
						expPart = 10000;
						saturated = true;
					}
				}
			}
			if (i == expStart) return Double.NaN;
			if (expNeg) expPart = -expPart;
		}
		for (; i < end; i++) {
			if (!isWs(buf[i])) return Double.NaN;
		}
		if (digits == 0) return Double.NaN;
		final int net = expPart - fracCount;   // value = m * 10^net
		// Single-op shortcut: |net| <= 22 keeps both powers of ten exact in a double, and an exact
		// mantissa means that one IEEE op rounds the exact value once.
		if (net >= -22 && net <= 22 && (long) (double) m == m) {
			final double scaled = net > 0 ? (double) m * POW_10[net - 1] : net < 0 ? (double) m / POW_10[-net - 1] : (double) m;
			return neg ? -scaled : scaled;
		}
		final Parsed p = parsed;
		p.mLong = m;
		p.bigWords = 0;
		p.exp = net;
		p.negative = neg;
		return toDouble(p);
	}

	private float tryFastFloat(final byte[] buf, final int start, final int end) {
		if (end - start > 18) return Float.NaN;
		int i = start;
		final boolean neg = buf[i] == '-';
		if (neg) i++;
		if (i == end) return Float.NaN;
		long m = 0;
		int digits = 0;
		int fracCount = 0;
		if (i < end) {
			final int c = buf[i];
			if (c >= '0' && c <= '9') {
				if (c == '0' && i + 1 < end && buf[i + 1] >= '0' && buf[i + 1] <= '9') return Float.NaN;
				m = c - '0';
				digits = 1;
				i++;
				for (; i < end; i++) {
					final int d = buf[i];
					if (d < '0' || d > '9') break;
					m = m * 10 + (d - '0');
				}
			}
		}
		if (digits == 0 && i < end && buf[i] == '.') return Float.NaN;   // ".5": the scan rejects it - defer
		if (i < end && buf[i] == '.') {
			i++;
			if (i == end) return Float.NaN;
			for (; i < end; i++) {
				final int c = buf[i];
				if (c < '0' || c > '9') break;
				m = m * 10 + (c - '0');
				fracCount++;
			}
		}
		int expPart = 0;
		if (i < end && (buf[i] == 'e' || buf[i] == 'E')) {
			i++;
			boolean expNeg = false;
			if (i < end && (buf[i] == '-' || buf[i] == '+')) { expNeg = buf[i] == '-'; i++; }
			final int expStart = i;
			boolean saturated = false;
			for (; i < end; i++) {
				final int c = buf[i];
				if (c < '0' || c > '9') break;
				if (!saturated) {
					expPart = expPart * 10 + (c - '0');
					if (expPart > 10000) {
						expPart = 10000;
						saturated = true;
					}
				}
			}
			if (i == expStart) return Float.NaN;
			if (expNeg) expPart = -expPart;
		}
		for (; i < end; i++) {
			if (!isWs(buf[i])) return Float.NaN;
		}
		if (digits == 0) return Float.NaN;
		final int net = expPart - fracCount;   // value = m * 10^net
		// Single-op shortcut, float-tight: M < 2^24 is exact in a float and |net| <= 10 keeps the power
		// of ten exact, so this one op rounds the exact value once - provably the toFloat() result.
		if (net >= -10 && net <= 10 && m < (1L << 24)) {
			final float f = (float) m;
			final float scaled = net > 0 ? f * POW_10F[net - 1] : net < 0 ? f / POW_10F[-net - 1] : f;
			return neg ? -scaled : scaled;
		}
		final Parsed p = parsed;
		p.mLong = m;
		p.bigWords = 0;
		p.exp = net;
		p.negative = neg;
		return toFloat(p);
	}

	float parseFloat(final JsonReader reader, final byte[] buf, final int start, final int end) throws ParsingException {
		final float fast = tryFastFloat(buf, start, end);
		if (!Float.isNaN(fast)) return fast;
		return toFloat(scan(reader, buf, start, end));
	}

	double parseQuotedDouble(final JsonReader reader, final byte[] buf, final int start, final int end) throws ParsingException {
		final double fast = tryFastDouble(buf, start + 1, end - 1);
		if (!Double.isNaN(fast)) return fast;
		return toDouble(scan(reader, buf, start + 1, end - 1, start, end));
	}

	float parseQuotedFloat(final JsonReader reader, final byte[] buf, final int start, final int end) throws ParsingException {
		final float fast = tryFastFloat(buf, start + 1, end - 1);
		if (!Float.isNaN(fast)) return fast;
		return toFloat(scan(reader, buf, start + 1, end - 1, start, end));
	}

	private Parsed scan(final JsonReader reader, final byte[] buf, final int start, final int end0) throws ParsingException {
		return scan(reader, buf, start, end0, start, end0);
	}

	private Parsed scan(final JsonReader reader, final byte[] buf, final int start, final int end0, final int errStart, final int errEnd) throws ParsingException {
		int end = end0;
		while (end > start && isWs(buf[end - 1])) end--;
		Parsed p = parsed;
		// every other Parsed field is overwritten before use on the success path
		p.negative = false;
		if (end == start) {
			// no digits at all: empty or whitespace-only span
			NumberConverter.numberException(reader, errStart, errEnd, end0 != start ? "Unknown digit" : "Digit not found", end0 != start ? ' ' : null);
		}
		int i = start;
		if (buf[i] == '-') {
			p.negative = true;
			i++;
		} else if (buf[i] == '+') {
			NumberConverter.numberException(reader, errStart, errEnd, "Unknown digit", '+');
		}
		if (end == i) NumberConverter.numberException(reader, errStart, errEnd, "Digit not found", null);
		long mLong = 0;
		int bigWords = 0;
		int totalDigits = 0;
		int firstNonZero = -1;
		final int digitsStart = i;
		// determined by the first integer digit alone; "Digit not found" throws before it is read otherwise
		final boolean leadingZero = buf[digitsStart] == '0';
		byte ch = ' ';
		// ---- integer part ----
		for (; i < end; i++) {
			ch = buf[i];
			if (ch == '.' || ch == 'e' || ch == 'E') break;
			final int ind = ch - 48;
			if (ind < 0 || ind > 9) {
				if (leadingZero && i > digitsStart + 1) NumberConverter.numberException(reader, errStart, errEnd, "Leading zero is not allowed", null);
				NumberConverter.numberException(reader, errStart, errEnd, "Unknown digit", (char) ch);
			}
			if (bigWords == 0) {
				if (mLong <= (Long.MAX_VALUE - ind) / 10) {
					mLong = mLong * 10 + ind;
				} else {
					final long[] s = ensureCapacity(scratch, 2);
					final long lo = mLong * 10;
					long hi = mulHi(mLong, 10);
					final long sum = lo + ind;
					if (Long.compareUnsigned(sum, lo) < 0) hi++;
					s[0] = sum;
					s[1] = hi; // mLong > Long.MAX_VALUE / 10 => hi >= 1
					bigWords = 2;
					// mLong holds the value of all digits so far and is >= 10^17 here, so its decimal digit count pins down firstNonZero
					firstNonZero = totalDigits - NumberConverter.decimalLength(mLong);
					mLong = 0;
				}
			} else {
				final long[] s = ensureCapacity(scratch, bigWords + 1);
				long carry = ind;
				for (int w = 0; w < bigWords; w++) {
					final long word = s[w];
					final long lo = word * 10;
					final long hi = mulHi(word, 10);
					final long sum = lo + carry;
					s[w] = sum;
					carry = hi + (Long.compareUnsigned(sum, lo) < 0 ? 1L : 0L);
				}
				if (carry != 0) s[bigWords++] = carry;
			}
			totalDigits++;
		}
		if (i == digitsStart) NumberConverter.numberException(reader, errStart, errEnd, "Digit not found", null);
		if (leadingZero && ch != '.' && i > digitsStart + 1) NumberConverter.numberException(reader, errStart, errEnd, "Leading zero is not allowed", null);
		int expPart = 0;
		int fracCount = 0;
		if (i < end && ch == '.') {
			i++;
			if (i == end) NumberConverter.numberException(reader, errStart, errEnd, "Number ends with a dot", null);
			for (; i < end; i++) {
				ch = buf[i];
				if (ch == 'e' || ch == 'E') break;
				final int ind = ch - 48;
				if (ind < 0 || ind > 9) {
					if (leadingZero && i > digitsStart + 1) NumberConverter.numberException(reader, errStart, errEnd, "Leading zero is not allowed", null);
					NumberConverter.numberException(reader, errStart, errEnd, "Unknown digit", (char) ch);
				}
				if (bigWords == 0) {
					if (mLong <= (Long.MAX_VALUE - ind) / 10) {
						mLong = mLong * 10 + ind;
					} else {
						final long[] s = ensureCapacity(scratch, 2);
						final long lo = mLong * 10;
						long hi = mulHi(mLong, 10);
						final long sum = lo + ind;
						if (Long.compareUnsigned(sum, lo) < 0) hi++;
						s[0] = sum;
						s[1] = hi; // mLong > Long.MAX_VALUE / 10 => hi >= 1
						bigWords = 2;
						// mLong holds the value of all digits so far and is >= 10^17 here, so its decimal digit count pins down firstNonZero
						firstNonZero = totalDigits - NumberConverter.decimalLength(mLong);
						mLong = 0;
					}
				} else {
					final long[] s = ensureCapacity(scratch, bigWords + 1);
					long carry = ind;
					for (int w = 0; w < bigWords; w++) {
						final long word = s[w];
						final long lo = word * 10;
						final long hi = mulHi(word, 10);
						final long sum = lo + carry;
						s[w] = sum;
						carry = hi + (Long.compareUnsigned(sum, lo) < 0 ? 1L : 0L);
					}
					if (carry != 0) s[bigWords++] = carry;
				}
				totalDigits++;
				fracCount++;
			}
		}
		if (i < end) { // ch == 'e' || ch == 'E'
			i++;
			boolean expNeg = false;
			if (i < end && (buf[i] == '-' || buf[i] == '+')) {
				expNeg = buf[i] == '-';
				i++;
			}
			final int expDigitsStart = i;
			boolean saturated = false;
			while (i < end) {
				final int ind = buf[i] - 48;
				if (ind < 0 || ind > 9) NumberConverter.numberException(reader, errStart, errEnd, "Unknown digit", (char) buf[i]);
				if (!saturated) {
					expPart = expPart * 10 + ind;
					if (expPart > 10000) {
						expPart = 10000;
						saturated = true;
					}
				}
				i++;
			}
			if (i == expDigitsStart) NumberConverter.numberException(reader, errStart, errEnd, "Digit not found", null);
			p.exp = (expNeg ? -expPart : expPart) - fracCount;
		} else {
			p.exp = -fracCount;
		}
		p.mLong = mLong;
		p.bigWords = bigWords;
		p.totalDigits = totalDigits;
		p.firstNonZero = firstNonZero;
		trimMantissa(p);
		return p;
	}

	/** Drop trailing zero words: promotion during digit accumulation is triggered by signed overflow, so
	 * values in [2^63, 2^64) may carry a high word of zero. */
	private void trimMantissa(final Parsed p) {
		if (p.bigWords > 1) {
			final long[] s = scratch;
			while (p.bigWords > 1 && s[p.bigWords - 1] == 0) p.bigWords--;
		}
	}



	private static boolean isWs(final byte b) {
		return (b >= 9 && b <= 13) || b == 32 || b == -96 || (b >= -31 && b <= -29);
	}

	private double toDouble(final Parsed p) {
		// bigWords > 0 implies a non-zero mantissa, so zero is exactly mLong == 0 in long mode
		if (p.bigWords == 0 && p.mLong == 0) return p.negative ? -0.0 : 0.0;
		final int E = p.exp;
		// V = M * 10^E with M < 2^53 and |E| <= 22: both operands are exactly representable, so the
		// single IEEE op below rounds the exact decimal value once - the same result as the full
		// pow5 boundary computation, without it
		if (p.bigWords == 0 && p.mLong < (1L << 53) && E >= -22 && E <= 22) {
			final double result = E == 0 ? p.mLong : (E > 0 ? p.mLong * POW_10[E - 1] : p.mLong / POW_10[-E - 1]);
			return p.negative ? -result : result;
		}
		// firstNonZero is only tracked from overflow promotion on, so derive the digit count for long-mode mantissas
		final int sig = p.bigWords == 0 ? NumberConverter.decimalLength(p.mLong) : p.totalDigits - p.firstNonZero;
		// range exits: V = M * 10^E with M having `sig` significant digits, M >= 1
		if (E + sig - 1 >= 309) return p.negative ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
		if (E + sig <= -325) return p.negative ? -0.0 : 0.0;

		final int nM = p.bigWords == 0 ? 1 : p.bigWords;
		final long[] s0 = scratch;
		if (p.bigWords == 0) s0[0] = p.mLong;

		final int aExp = E > 0 ? E : 0;
		final int bExp = E < 0 ? -E : 0;
		ensurePow5(Math.max(aExp, bExp));
		final Pow5Table tab = POW5_TABLE;
		final int n5max = Math.max(tab.words[aExp], tab.words[bExp]);
		// pre-allocate scratch for the whole computation so references stay valid
		final long[] s = ensureCapacity(scratch, 5 * nM + 7 * n5max + 128);

		// ---- find e such that 2^e <= V < 2^(e+1) ----
		final int blM = bitLength(s, 0, nM);
		int e = blM - 1 + (int) (((long) E * LOG2_10_F40) >> 40);
		while (gePow2(p, s, nM, e + 1)) e++;
		while (!gePow2(p, s, nM, e)) e--;

		final boolean subnormal = e < -1022;
		final int T = subnormal ? E + 1074 : E + 52 - e;

		// ---- R = V / ulp = M * 5^E * 2^T = A / D, round to nearest (ties to even) ----
		// With no decimal exponent the divisor slowDivide would build is 5^0 << (-T), a plain power of
		// two: the division is then a shift and the remainder just the shifted-out low bits, so a
		// two-word mantissa never needs the pow5 table, a bignum multiply or the correction loop.
		long q = E == 0 && nM == 2 && T < 0 && T > -64
				? pow2DivRound(s, -T)
				: fastDivide(p, s, T, aExp, bExp);
		if (q < 0) q = slowDivide(s, nM, T, aExp, bExp, subnormal ? 52 : 53);

		long bits;
		if (subnormal) {
			bits = q; // q <= 2^52; q == 2^52 encodes the smallest normal correctly
		} else {
			if (q == (1L << 53)) {
				e++;
				q = 1L << 52;
			}
			if (e > 1023) return p.negative ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
			bits = ((long) (e + 1023) << 52) | (q & 0xFFFFFFFFFFFFFL);
		}
		final double result = Double.longBitsToDouble(bits);
		return p.negative ? -result : result;
	}

	private float toFloat(final Parsed p) {
		// bigWords > 0 implies a non-zero mantissa, so zero is exactly mLong == 0 in long mode
		if (p.bigWords == 0 && p.mLong == 0) return p.negative ? -0f : 0f;
		final int E = p.exp;
		// same single-rounded-op exit as toDouble, float-tight: M < 2^24 and |E| <= 10
		if (p.bigWords == 0 && p.mLong < (1L << 24) && E >= -10 && E <= 10) {
			final float f = (float) p.mLong;
			final float result = E == 0 ? f : (E > 0 ? f * POW_10F[E - 1] : f / POW_10F[-E - 1]);
			return p.negative ? -result : result;
		}
		// firstNonZero is only tracked from overflow promotion on, so derive the digit count for long-mode mantissas
		final int sig = p.bigWords == 0 ? NumberConverter.decimalLength(p.mLong) : p.totalDigits - p.firstNonZero;
		// range exits: V = M * 10^E with M having `sig` significant digits, M >= 1
		if (E + sig - 1 >= 39) return p.negative ? Float.NEGATIVE_INFINITY : Float.POSITIVE_INFINITY;
		if (E + sig <= -47) return p.negative ? -0f : 0f;

		final int nM = p.bigWords == 0 ? 1 : p.bigWords;
		final long[] s0 = scratch;
		if (p.bigWords == 0) s0[0] = p.mLong;

		final int aExp = E > 0 ? E : 0;
		final int bExp = E < 0 ? -E : 0;
		ensurePow5(Math.max(aExp, bExp));
		final Pow5Table tab = POW5_TABLE;
		final int n5max = Math.max(tab.words[aExp], tab.words[bExp]);
		// pre-allocate scratch for the whole computation so references stay valid
		final long[] s = ensureCapacity(scratch, 5 * nM + 7 * n5max + 128);

		// ---- find e such that 2^e <= V < 2^(e+1) ----
		final int blM = bitLength(s, 0, nM);
		int e = blM - 1 + (int) (((long) E * LOG2_10_F40) >> 40);
		while (gePow2(p, s, nM, e + 1)) e++;
		while (!gePow2(p, s, nM, e)) e--;

		final boolean subnormal = e < -126;
		final int T = subnormal ? E + 149 : E + 23 - e;

		long q = fastDivide(p, s, T, aExp, bExp);
		if (q < 0) q = slowDivide(s, nM, T, aExp, bExp, subnormal ? 23 : 24);

		int bits;
		if (subnormal) {
			bits = (int) q; // q <= 2^23; q == 2^23 encodes the smallest normal correctly
		} else {
			if (q == (1L << 24)) {
				e++;
				q = 1L << 23;
			}
			if (e > 127) return p.negative ? Float.NEGATIVE_INFINITY : Float.POSITIVE_INFINITY;
			bits = ((e + 127) << 23) | (int) (q & 0x7FFFFFL);
		}
		final float result = Float.intBitsToFloat(bits);
		return p.negative ? -result : result;
	}

	/** Is V = M * 10^E >= 2^k? (M >= 1, stored in s[0..nM)) */
	private boolean gePow2(final Parsed p, final long[] s, final int nM, final int k) {
		final int E = p.exp;
		final int t = k - E; // V >= 2^k  <=>  M * 5^E >= 2^t
		ensurePow5(Math.max(E, -E));
		final Pow5Table tab = POW5_TABLE;
		if (E >= 0) {
			if (t <= 0) return true; // M * 5^E >= 1 >= 2^t
			final int blM = bitLength(s, 0, nM);
			final int bl5 = tab.bitLen[E];
			// M * 5^E has a bit length in [blM + bl5 - 1, blM + bl5]
			if (blM + bl5 - 1 >= t + 1) return true;
			if (blM + bl5 <= t) return false;
			// ambiguous: the product bit length is either t or t+1
			final int offP = nM + tab.words[E];
			ensureCapacity(s, offP + nM + tab.words[E]);
			final int nP = mul(s, 0, nM, tab.values[E], tab.words[E], offP);
			return bitLength(s, offP, nP) == t + 1;
		}
		// E < 0: V >= 2^k  <=>  M >= 5^(-E) * 2^t
		final int bExp = -E;
		if (t >= 0) {
			final int blR = t + tab.bitLen[bExp]; // exact bit length of 5^b << t (5^b is odd)
			final int blM = bitLength(s, 0, nM);
			if (blM > blR) return true;
			if (blM < blR) return false;
			final int offR = nM + tab.words[bExp] + 1;
			ensureCapacity(s, offR + tab.words[bExp] + 1);
			final int nR = shiftLeft(tab.values[bExp], 0, tab.words[bExp], t, offR);
			return cmp(s, 0, nM, s, offR, nR) >= 0;
		}
		// M * 2^(-t) >= 5^b
		final int sh = -t;
		final int blL = bitLength(s, 0, nM) + sh; // exact (left shift keeps all bits)
		if (blL > tab.bitLen[bExp]) return true;
		if (blL < tab.bitLen[bExp]) return false;
		final int offL = nM + tab.words[bExp] + 1;
		ensureCapacity(s, offL + nM + (sh >>> 6) + 2);
		final int nL = shiftLeft(s, 0, nM, sh, offL);
		return cmp(s, offL, nL, tab.values[bExp], 0, tab.words[bExp]) >= 0;
	}

	/** @return rounded quotient A/D, or -1 if the operands don't fit in 64 bits. */
	private static long fastDivide(final Parsed p, final long[] s, final int T, final int aExp, final int bExp) {
		if (p.bigWords != 0 || aExp > MAX_POW5_LONG || bExp > MAX_POW5_LONG) return -1;
		final long pow5a = POW5_LONG[aExp];
		if (p.mLong > Long.MAX_VALUE / pow5a) return -1;
		final long N = p.mLong * pow5a;
		if (T >= 0) {
			if (T >= 63) return -1;
			final long pow5b = POW5_LONG[bExp];
			if (N <= Long.MAX_VALUE >> T) return divRound(N << T, pow5b);
			// N * 2^T has outgrown one word, but the divisor still has not and the quotient is still
			// bounded by 2^maxBits, so a two-word divide settles it without the bignum path.
			return divRoundWide(N, T, pow5b);
		}
		final int sh = -T;
		final long pow5b = POW5_LONG[bExp];
		if (sh >= 64 || pow5b > Long.MAX_VALUE >> sh) return -1;
		return divRound(N, pow5b << sh);
	}

	/** Approximate big number s[off..off+n) as a double (n <= 16); relative error < 2^-51. */
	private static double approx(final long[] s, final int off, final int n) {
		final long w = s[off + n - 1];
		final double dw = (double) (w >>> 1) + ((w & 1L) != 0 ? 0.5 : 0.0); // w/2, relative error <= 2^-54
		if (n == 1) return dw * 2.0;
		final long v = s[off + n - 2];
		final double dv = (double) (v >>> 1) + ((v & 1L) != 0 ? 0.5 : 0.0);
		final int k = (n - 1) << 6;
		return Math.scalb(dw, k + 1) + Math.scalb(dv, k - 63);
	}

	/** @return the estimate q corrected to exactly floor(A / D), or -1 if more than 32 corrections were needed. */
	private long correctQuotient(final long[] s, final int offD, final int nD, final int offA, final int nA, long q, final int offT) {
		int guard = 0;
		for (;;) {
			final int nT = mulLong(s, offD, nD, q, offT);
			if (cmp(s, offT, nT, s, offA, nA) <= 0) break;
			if (++guard > 32) return -1;
			q--;
		}
		for (;;) {
			final int nT = mulLong(s, offD, nD, q + 1, offT);
			if (cmp(s, offT, nT, s, offA, nA) > 0) break;
			if (++guard > 32) return -1;
			q++;
		}
		return q;
	}

	/** A / D with round-to-nearest-even, both in [0, 2^63). */
	private static long divRound(final long A, final long D) {
		final long q = A / D;
		final long rem = A % D;
		final long half = D >>> 1;
		if (rem > half || (rem == half && (D & 1) == 0 && (q & 1) == 1)) return q + 1;
		return q;
	}

	private static long pow2DivRound(final long[] s, final int shift) {
		final long q = (s[0] >>> shift) | (s[1] << (64 - shift));
		final long rem = s[0] & ((1L << shift) - 1);
		final long half = 1L << (shift - 1);
		if (rem > half || (rem == half && (q & 1) == 1)) return q + 1;
		return q;
	}

	private static long divRoundWide(final long N, final int shift, final long D) {
		final long aLo = N << shift;
		final long aHi = N >>> (64 - shift);
		// A as a double. aHi == 0 means A landed in [2^63, 2^64), where aLo reads as negative but is
		// still the unsigned low word. aHi < 2^53 always: A < 2^53 * D and D < 2^63.
		final double alo = ((double) (aLo >>> 1) + ((aLo & 1L) != 0 ? 0.5 : 0.0)) * 2.0;
		final double qd = aHi == 0 ? alo / (double) D : (Math.scalb((double) aHi, 64) + alo) / (double) D;
		long q = (long) qd;
		if (q < 0) q = 0;
		if (q > (1L << 53)) q = 1L << 53;
		// The estimate carries ~2^-52 relative error, so q starts within a few of floor(A / D).
		int guard = 0;
		while (q > 0 && cmpMulWide(D, q, aHi, aLo) > 0) {
			if (++guard > 64) return -1;
			q--;
		}
		while (cmpMulWide(D, q + 1, aHi, aLo) <= 0) {
			if (++guard > 64) return -1;
			q++;
		}
		// R = A - D*q is below D, hence below 2^63, so its low word is the whole remainder
		final long dLo = D & 0xFFFFFFFFL;
		final long qLo = q & 0xFFFFFFFFL;
		final long ll = dLo * qLo;
		final long mid = (ll >>> 32) + (dLo * (q >>> 32) & 0xFFFFFFFFL) + ((D >>> 32) * qLo & 0xFFFFFFFFL);
		final long R = aLo - ((mid << 32) | (ll & 0xFFFFFFFFL));
		final long half = D >>> 1;
		if (R > half || (R == half && (D & 1) == 0 && (q & 1) == 1)) return q + 1;
		return q;
	}

	/** Compares D*q against the 128-bit (aHi, aLo). Both sides stay under 2^128, and the high words
	 *  stay under 2^53, so the signed compare on them and the unsigned one on the low word suffice. */
	private static int cmpMulWide(final long D, final long q, final long aHi, final long aLo) {
		final long dLo = D & 0xFFFFFFFFL;
		final long dHi = D >>> 32;
		final long qLo = q & 0xFFFFFFFFL;
		final long qHi = q >>> 32;
		final long ll = dLo * qLo;
		final long lh = dLo * qHi;
		final long hl = dHi * qLo;
		final long mid = (ll >>> 32) + (lh & 0xFFFFFFFFL) + (hl & 0xFFFFFFFFL);
		final long pHi = (dHi * qHi) + (lh >>> 32) + (hl >>> 32) + (mid >>> 32);
		final long pLo = (mid << 32) | (ll & 0xFFFFFFFFL);
		if (pHi != aHi) return pHi > aHi ? 1 : -1;
		return Long.compareUnsigned(pLo, aLo);
	}

	/**
	 * Multi-precision evaluation of R = M * 5^E * 2^T, rounded to nearest with ties to even.
	 * The quotient is known to be &lt; 2^maxBits (maxBits = 53/52 for double, 24/23 for float).
	 */
	private long slowDivide(final long[] s, final int nM, final int T, final int aExp, final int bExp, final int maxBits) {
		ensurePow5(Math.max(aExp, bExp));
		final Pow5Table tab = POW5_TABLE;
		// N = M * 5^aExp
		int offN, nN;
		if (aExp == 0) {
			offN = 0;
			nN = nM;
		} else {
			offN = nM + tab.words[aExp];
			ensureCapacity(s, offN + nM + tab.words[aExp]);
			nN = mul(s, 0, nM, tab.values[aExp], tab.words[aExp], offN);
		}
		// A = (T >= 0) ? N << T : N
		final int offA = offN + nN;
		final int nA;
		if (T >= 0) {
			ensureCapacity(s, offA + nN + 1);
			nA = shiftLeft(s, offN, nN, T, offA);
		} else {
			ensureCapacity(s, offA + nN);
			System.arraycopy(s, offN, s, offA, nN);
			nA = nN;
		}
		// D = 5^bExp << (-T if T < 0)
		final int shD = T < 0 ? -T : 0;
		final int offD = offA + nA;
		final int n5b = tab.words[bExp];
		ensureCapacity(s, offD + n5b + (shD >>> 6) + 2);
		final int nD = shiftLeft(tab.values[bExp], 0, n5b, shD, offD);

		// regions for remainder / temp / 2*rem
		final int nRmax = Math.max(nA, nD);
		final int offR = offD + nD;
		final int offT = offR + nRmax;
		final int off2R = offT + nD + 1;
		ensureCapacity(s, off2R + nA + 1);

		// q = floor(A / D); A/D < 2^maxBits. Seed from a double estimate (relative error < 2^-51,
		// so off by only a few ulp) and correct with exact bignum steps; binary search if the
		// estimate is unusable or fails to converge quickly.
		long q = -1;
		if (nA <= 16 && nD <= 16) {
			final double ratio = approx(s, offA, nA) / approx(s, offD, nD);
			if (ratio >= 0 && ratio < (double) (1L << maxBits) * 2.0) q = correctQuotient(s, offD, nD, offA, nA, (long) ratio, offT);
		}
		if (q < 0) {
			q = 0;
			for (int bit = maxBits - 1; bit >= 0; bit--) {
				final long mid = q | (1L << bit);
				final int nT = mulLong(s, offD, nD, mid, offT);
				if (cmp(s, offT, nT, s, offA, nA) <= 0) q = mid;
			}
		}
		// rem = A - q*D
		final int nT2 = mulLong(s, offD, nD, q, offT);
		sub(s, offA, nA, s, offT, nT2, offR);
		// round: 2*rem vs D (ties to even)
		final int n2R = shiftLeft(s, offR, nA, 1, off2R);
		final int c = cmp(s, off2R, n2R, s, offD, nD);
		if (c > 0 || (c == 0 && (q & 1) == 1)) q++;
		return q;
	}

	private long[] ensureCapacity(long[] cur, final int needed) {
		if (needed <= cur.length) return cur;
		final long[] next = new long[Math.max(needed, cur.length * 2)];
		System.arraycopy(cur, 0, next, 0, cur.length);
		scratch = next;
		return next;
	}

	/** Bit length of the big number s[off..off+n) (n >= 1, top word non-zero). */
	private static int bitLength(final long[] s, final int off, final int n) {
		return (n - 1) * 64 + 64 - Long.numberOfLeadingZeros(s[off + n - 1]);
	}

	/** Unsigned compare of two big numbers; regions may not overlap. */
	private static int cmp(final long[] a, final int offA, final int nA, final long[] b, final int offB, final int nB) {
		int la = nA, lb = nB;
		while (la > 1 && a[offA + la - 1] == 0) la--;
		while (lb > 1 && b[offB + lb - 1] == 0) lb--;
		if (la != lb) return la < lb ? -1 : 1;
		for (int i = la - 1; i >= 0; i--) {
			final int c = Long.compareUnsigned(a[offA + i], b[offB + i]);
			if (c != 0) return c;
		}
		return 0;
	}

	/** out = a * b at s[offOut..], returns word count. Regions must not overlap. */
	private int mul(final long[] a, final int offA, final int nA, final long[] b, final int nB, final int offOut) {
		final long[] s = scratch;
		for (int i = 0; i < nA + nB; i++) s[offOut + i] = 0;
		for (int i = 0; i < nA; i++) {
			final long ai = a[offA + i];
			if (ai == 0) continue;
			long carry = 0;
			for (int j = 0; j <= nB; j++) {
				final long bj = j < nB ? b[j] : 0;
				final long lo = ai * bj;
				final long hi = mulHi(ai, bj);
				final int k = offOut + i + j;
				final long sum1 = s[k] + lo;
				final long c1 = Long.compareUnsigned(sum1, lo) < 0 ? 1L : 0L;
				final long sum2 = sum1 + carry;
				final long c2 = Long.compareUnsigned(sum2, sum1) < 0 ? 1L : 0L;
				s[k] = sum2;
				carry = hi + c1 + c2; // proven < 2^64 by the schoolbook carry invariant
			}
		}
		int n = nA + nB;
		while (n > 1 && s[offOut + n - 1] == 0) n--;
		return n;
	}

	/** out = d * q at s[offOut..], returns word count. */
	private int mulLong(final long[] d, final int offD, final int nD, final long q, final int offOut) {
		final long[] s = scratch;
		if (q == 0) {
			s[offOut] = 0;
			return 1;
		}
		for (int i = 0; i <= nD; i++) s[offOut + i] = 0;
		long carry = 0;
		for (int j = 0; j <= nD; j++) {
			final long dj = j < nD ? d[offD + j] : 0;
			final long lo = dj * q;
			final long hi = mulHi(dj, q);
			final long sum1 = s[offOut + j] + lo;
			final long c1 = Long.compareUnsigned(sum1, lo) < 0 ? 1L : 0L;
			final long sum2 = sum1 + carry;
			final long c2 = Long.compareUnsigned(sum2, sum1) < 0 ? 1L : 0L;
			s[offOut + j] = sum2;
			carry = hi + c1 + c2; // proven < 2^64 by the schoolbook carry invariant
		}
		int n = nD + 1;
		while (n > 1 && s[offOut + n - 1] == 0) n--;
		return n;
	}

	/** out = a - b at s[offOut..] (a >= b), nA words written. */
	private void sub(final long[] a, final int offA, final int nA, final long[] b, final int offB, final int nB, final int offOut) {
		final long[] s = scratch;
		long borrow = 0;
		for (int i = 0; i < nA; i++) {
			final long ai = a[offA + i];
			final long bi = i < nB ? b[offB + i] : 0;
			final long t = ai - bi;
			// unsigned borrow from (ai - bi) happens iff the wrapped result exceeds ai
			final long nb = Long.compareUnsigned(t, ai) > 0 ? 1L : 0L;
			final long v = t - borrow;
			s[offOut + i] = v;
			// underflow of (t - borrow) happens iff the wrapped result exceeds t
			borrow = nb + (Long.compareUnsigned(v, t) > 0 ? 1L : 0L);
		}
	}

	/** out = a << bits at s[offOut..], returns word count. Regions must not overlap. */
	private int shiftLeft(final long[] a, final int offA, final int nA, final int bits, final int offOut) {
		final long[] s = scratch;
		if (bits == 0) {
			System.arraycopy(a, offA, s, offOut, nA);
			return nA;
		}
		final int wordShift = bits >>> 6;
		final int bitShift = bits & 63;
		for (int i = 0; i < nA + wordShift + 1; i++) s[offOut + i] = 0;
		for (int i = 0; i < nA; i++) {
			final long v = a[offA + i];
			if (v == 0) continue;
			final int k = offOut + i + wordShift;
			s[k] |= v << bitShift;
			if (bitShift != 0) s[k + 1] |= v >>> (64 - bitShift);
		}
		int n = nA + wordShift + 1;
		while (n > 1 && s[offOut + n - 1] == 0) n--;
		return n;
	}

	/** Unsigned high 64 bits of a * b. */
	private static long mulHi(final long a, final long b) {
		final long ah = a >>> 32;
		final long al = a & 0xFFFFFFFFL;
		final long bh = b >>> 32;
		final long bl = b & 0xFFFFFFFFL;
		final long p = al * bl;
		final long u = ah * bl;
		final long t = u + (p >>> 32);
		final long k1 = Long.compareUnsigned(t, u) < 0 ? 4294967296L : 0L;
		final long m = t + (al * bh);
		final long k2 = Long.compareUnsigned(m, t) < 0 ? 4294967296L : 0L;
		return ah * bh + (m >>> 32) + k1 + k2;
	}
}
