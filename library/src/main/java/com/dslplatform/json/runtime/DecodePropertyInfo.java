package com.dslplatform.json.runtime;

import com.dslplatform.json.JsonReader;
import com.dslplatform.json.Nullable;
import com.dslplatform.json.ParsingException;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;

final class NameIndex<T> {
	static final int GOLDEN = 0x9E3779B1;

	final int shift;
	final DecodePropertyInfo<T>[] entries;

	@SuppressWarnings("unchecked")
	NameIndex(final DecodePropertyInfo<T>[] decoders) {
		int size = 4;
		while (size < decoders.length * 2) {
			size <<= 1;
		}
		this.shift = 32 - Integer.numberOfTrailingZeros(size);
		this.entries = (DecodePropertyInfo<T>[]) new DecodePropertyInfo<?>[size];
		final int mask = size - 1;
		for (int i = 0; i < decoders.length; i++) {
			final DecodePropertyInfo<T> ri = decoders[i];
			int slot = (ri.hash * GOLDEN) >>> this.shift;
			while (this.entries[slot] != null) {
				slot = (slot + 1) & mask;
			}
			this.entries[slot] = ri;
		}
	}
}

public class DecodePropertyInfo<T> {

	public final String name;
	public final int hash;
	/** Deprecated: unused. */
	@Deprecated
	public final int weakHash;
	public final boolean exactName;
	public final boolean mandatory;
	public final int mandatoryIndex;
	public final int index;
	public final boolean nonNull;
	public final T value;
	final long mandatoryValue;
	final byte[] nameBytes;

	public DecodePropertyInfo(String name, boolean exactName, boolean mandatory, int index, boolean nonNull, T value) {
		this(name, exactName, mandatory, ~0L, -1, index, nonNull, calcHash(name), calcWeakHash(name), value, name.getBytes(StandardCharsets.UTF_8));
	}

	static int calcHash(String name) {
		final byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
		long hash = 0x811c9dc5;
		for (int i = 0; i < bytes.length; i++) {
			byte b = bytes[i];
			hash ^= b;
			hash *= 0x1000193;
		}
		return (int) hash;
	}

	/** Deprecated: unused. Must stay identical to {@code JsonReader.calcWeakHash} and {@code StructInfo.calcWeakHash}. */
	@Deprecated
	static int calcWeakHash(String name) {
		final byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
		int hash = 0;
		for (int i = 0; i < bytes.length; i++) {
			byte b = bytes[i];
			hash += b;
		}
		return hash;
	}

	private DecodePropertyInfo(String name, boolean exactName, boolean mandatory, long mandatoryValue, int mandatoryIndex, int index, boolean nonNull, int hash, int weakHash, T value, byte[] nameBytes) {
		this.name = name;
		this.exactName = exactName;
		this.mandatory = mandatory;
		this.mandatoryValue = mandatoryValue;
		this.mandatoryIndex = mandatoryIndex;
		this.index = index;
		this.nonNull = nonNull;
		this.hash = hash;
		this.weakHash = weakHash;
		this.value = value;
		this.nameBytes = nameBytes;
	}

	static <T> DecodePropertyInfo<T>[] prepare(DecodePropertyInfo<T>[] initial, int argumentCount) {
		final DecodePropertyInfo<T>[] decoders = initial.clone();
		final HashSet<Integer> hashes = new HashSet<Integer>();
		int mandatoryCount = 0;
		for (DecodePropertyInfo<T> decoder : decoders) {
			if (decoder.mandatory) mandatoryCount++;
		}
		final boolean bitSetMandatory = mandatoryCount > 64;
		int mandatoryIndex = 0;
		boolean needsSorting = false;
		for (int i = 0; i < decoders.length; i++) {
			DecodePropertyInfo<T> ri = decoders[i];
			if (!hashes.add(ri.hash)) {
				for (int j = 0; j < decoders.length; j++) {
					final DecodePropertyInfo<T> si = decoders[j];
					if (si.hash == ri.hash && !si.exactName) {
						decoders[j] = new DecodePropertyInfo<>(si.name, true, si.mandatory, ~0L, -1, si.index, si.nonNull, si.hash, si.weakHash, si.value, si.nameBytes);
					}
				}
			}
			if (ri.mandatory) {
				ri = decoders[i];
				decoders[i] = new DecodePropertyInfo<>(ri.name, ri.exactName, true, bitSetMandatory ? ~0L : ~(1L << mandatoryIndex), mandatoryIndex, ri.index, ri.nonNull, ri.hash, ri.weakHash, ri.value, ri.nameBytes);
				mandatoryIndex++;
			}
			needsSorting = needsSorting || ri.index >= 0;
		}
		if (argumentCount != initial.length) return decoders;
		if (needsSorting) {
			Arrays.sort(decoders, new Comparator<DecodePropertyInfo<T>>() {
				@Override
				public int compare(DecodePropertyInfo<T> a, DecodePropertyInfo<T> b) {
					if (b.index == -1) return -1;
					else if (a.index == -1) return 1;
					return a.index - b.index;
				}
			});
		}
		final HashMap<String, Integer> nameOrder = new HashMap<>();
		for (int i = 0; i < decoders.length; i++) {
			final DecodePropertyInfo<T> ri = decoders[i];
			Integer index = nameOrder.get(ri.name);
			if (index == null) {
				index = nameOrder.size();
				nameOrder.put(ri.name, index);
			}
			decoders[i] = new DecodePropertyInfo<>(ri.name, ri.exactName, ri.mandatory, ri.mandatoryValue, ri.mandatoryIndex, index, ri.nonNull, ri.hash, ri.weakHash, ri.value, ri.nameBytes);
		}
		return decoders;
	}

	static long calculateMandatory(DecodePropertyInfo[] decoders) {
		long flag = 0;
		for (DecodePropertyInfo dp : decoders) {
			if (dp.mandatory) {
				flag = flag | ~dp.mandatoryValue;
			}
		}
		return flag;
	}

	@Nullable
	static BitSet calculateMandatoryBits(DecodePropertyInfo[] decoders) {
		BitSet bits = null;
		for (DecodePropertyInfo dp : decoders) {
			if (dp.mandatory && dp.mandatoryIndex >= 0) {
				if (bits == null) bits = new BitSet();
				bits.set(dp.mandatoryIndex);
			}
		}
		return bits;
	}

	static void showMandatoryError(
			final JsonReader reader,
			final long mandatoryFlag,
			@Nullable final BitSet mandatoryBits,
			final DecodePropertyInfo[] decoders) throws ParsingException {
		final StringBuilder sb = new StringBuilder("Mandatory ");
		final int missingCount = mandatoryBits != null ? mandatoryBits.cardinality() : Long.bitCount(mandatoryFlag);
		sb.append(missingCount == 1 ? "property" : "properties");
		sb.append(" (");
		for (final DecodePropertyInfo ri : decoders) {
			if (!ri.mandatory) continue;
			final boolean missing = mandatoryBits != null
					? ri.mandatoryIndex >= 0 && mandatoryBits.get(ri.mandatoryIndex)
					: (mandatoryFlag & ~ri.mandatoryValue) != 0;
			if (missing) {
				sb.append(ri.name).append(", ");
			}
		}
		sb.setLength(sb.length() - 2);
		sb.append(") not found");
		throw reader.newParseErrorAt(sb.toString(), 1);
	}
}