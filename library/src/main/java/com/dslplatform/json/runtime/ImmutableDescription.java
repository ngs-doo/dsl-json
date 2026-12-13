package com.dslplatform.json.runtime;

import com.dslplatform.json.JsonReader;
import com.dslplatform.json.JsonWriter;
import com.dslplatform.json.Nullable;

import java.io.IOException;
import java.lang.reflect.Type;
import java.util.BitSet;

public final class ImmutableDescription<T> extends WriteDescription<T> implements JsonReader.ReadObject<T> {

	private final Type manifest;
	private final Object[] defArgs;
	private final Settings.Function<Object[], T> newInstance;
	private final DecodePropertyInfo<JsonReader.ReadObject>[] decoders;
	private final NameIndex<JsonReader.ReadObject> dispatch;
	private final boolean skipOnUnknown;
	private final boolean hasMandatory;
	private final long mandatoryFlag;
	private final BitSet mandatoryBits;
	private final String startError;
	private final String endError;

	public ImmutableDescription(
			final Class<T> manifest,
			final Object[] defArgs,
			final Settings.Function<Object[], T> newInstance,
			final JsonWriter.WriteObject[] encoders,
			final DecodePropertyInfo<JsonReader.ReadObject>[] decoders,
			final boolean alwaysSerialize,
			final boolean skipOnUnknown) {
		this((Type) manifest, defArgs, newInstance, encoders, decoders, alwaysSerialize, skipOnUnknown);
	}

	ImmutableDescription(
			final Type manifest,
			final Object[] defArgs,
			final Settings.Function<Object[], T> newInstance,
			final JsonWriter.WriteObject[] encoders,
			final DecodePropertyInfo<JsonReader.ReadObject>[] decoders,
			final boolean alwaysSerialize,
			final boolean skipOnUnknown) {
		super(encoders, alwaysSerialize);
		if (manifest == null) throw new IllegalArgumentException("manifest can't be null");
		if (defArgs == null) throw new IllegalArgumentException("defArgs can't be null");
		if (newInstance == null) throw new IllegalArgumentException("create can't be null");
		if (decoders == null) throw new IllegalArgumentException("decoders can't be null");
		this.manifest = manifest;
		this.defArgs = defArgs;
		this.newInstance = newInstance;
		this.decoders = DecodePropertyInfo.prepare(decoders, defArgs.length);
		this.dispatch = new NameIndex<>(this.decoders);
		this.skipOnUnknown = skipOnUnknown;
		int mandatoryCount = 0;
		for (DecodePropertyInfo<JsonReader.ReadObject> ri : this.decoders) {
			if (ri.mandatory) mandatoryCount++;
		}
		if (mandatoryCount > 64) {
			this.mandatoryFlag = 0L;
			this.mandatoryBits = DecodePropertyInfo.calculateMandatoryBits(this.decoders);
		} else {
			this.mandatoryFlag = DecodePropertyInfo.calculateMandatory(this.decoders);
			this.mandatoryBits = null;
		}
		hasMandatory = mandatoryFlag != 0 || (mandatoryBits != null && !mandatoryBits.isEmpty());
		this.startError = String.format("Expecting '{' to start decoding %s", Reflection.typeDescription(manifest));
		this.endError = String.format("Expecting '}' or ',' while decoding %s", Reflection.typeDescription(manifest));
	}

	@Nullable
	public T read(final JsonReader reader) throws IOException {
		if (reader.wasNull()) return null;
		else if (reader.last() != '{') {
			throw reader.newParseError(startError);
		}
		if (reader.getNextToken() == '}') {
			if (hasMandatory) {
				DecodePropertyInfo.showMandatoryError(reader, mandatoryFlag, mandatoryBits, decoders);
			}
			return newInstance.apply(defArgs);
		}
		final Object[] args = defArgs.clone();
		long currentMandatory = mandatoryFlag;
		final BitSet currentBits = mandatoryBits != null ? (BitSet) mandatoryBits.clone() : null;
		final DecodePropertyInfo<JsonReader.ReadObject>[] entries = dispatch.entries;
		final int shift = dispatch.shift;
		final int mask = entries.length - 1;
		while (true) {
			final int hash = reader.fillName();
			int slot = (hash * NameIndex.GOLDEN) >>> shift;
			DecodePropertyInfo<JsonReader.ReadObject> ri = entries[slot];
			while (ri != null && (ri.hash != hash || (ri.exactName && !reader.wasLastName(ri.nameBytes)))) {
				slot = (slot + 1) & mask;
				ri = entries[slot];
			}
			if (ri == null) {
				skip(reader);
			} else {
				reader.getNextToken();
				if (ri.nonNull && reader.wasNull()) {
					throw reader.newParseErrorWith("Null value found for non-null attribute", ri.name);
				}
				args[ri.index] = ri.value.read(reader);
				currentMandatory = currentMandatory & ri.mandatoryValue;
				clearMandatory(ri, currentBits);
				reader.getNextToken();
			}
			if (reader.last() != ',') break;
			reader.getNextToken();
		}
		if (reader.last() != '}') throw reader.newParseError(endError);
		if (hasMandatory && (currentBits != null ? !currentBits.isEmpty() : currentMandatory != 0)) {
			DecodePropertyInfo.showMandatoryError(reader, currentMandatory, currentBits, decoders);
		}
		return newInstance.apply(args);
	}

	private static void clearMandatory(DecodePropertyInfo<?> ri, @Nullable BitSet currentBits) {
		if (currentBits != null && ri.mandatoryIndex >= 0) currentBits.clear(ri.mandatoryIndex);
	}

	private void skip(final JsonReader reader) throws IOException {
		if (!skipOnUnknown) {
			final String name = reader.getLastName();
			throw reader.newParseErrorFormat("Unknown property detected", name.length() + 3, "Unknown property detected: '%s' while reading %s", name, Reflection.typeDescription(manifest));
		}
		reader.getNextToken();
		reader.skip();
	}
}
