package com.dslplatform.json.codegen.models;

import com.dslplatform.json.JsonReader;

import java.io.IOException;
import com.dslplatform.json.JsonWriter;
import com.dslplatform.json.StringConverter;

/**
 * A Java converter in the legacy declaration form — plain read/write methods instead of
 * the JSON_READER/JSON_WRITER members (the Java processor's legacyDeclaration support).
 * The generator must accept it and emit references through the read/write methods.
 * Pinned by GeneratorAttributesSpec (validation) and GeneratorE2ESpec (round-trip).
 */
public class TLegacyConv {
	public static String read(JsonReader reader) throws IOException {
		return StringConverter.READER.read(reader);
	}

	public static void write(JsonWriter writer, String value) {
		StringConverter.WRITER.write(writer, value);
	}
}
