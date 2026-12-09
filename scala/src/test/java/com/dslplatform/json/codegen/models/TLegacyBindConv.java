package com.dslplatform.json.codegen.models;

import com.dslplatform.json.JsonReader;
import com.dslplatform.json.JsonWriter;
import com.dslplatform.json.StringConverter;

import java.io.IOException;

/**
 * A Java converter in the legacy declaration form with a legacy bind method — the
 * instance-reuse binder the Java processor's generated bind path delegates to.
 * The generator must detect the bind method and emit
 * TLegacyBindConv.bind(reader, field) for the field. Pinned by
 * GeneratorAttributesSpec (form detection + emitted source).
 */
public class TLegacyBindConv {
	public static String read(JsonReader reader) throws IOException {
		return StringConverter.READER.read(reader);
	}

	public static void write(JsonWriter writer, String value) {
		StringConverter.WRITER.write(writer, value);
	}

	public static String bind(JsonReader reader, String instance) throws IOException {
		return StringConverter.READER.read(reader);
	}
}
