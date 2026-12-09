package com.dslplatform.json.codegen.models;

import com.dslplatform.json.JsonReader;

import java.io.IOException;
import com.dslplatform.json.JsonWriter;
import com.dslplatform.json.StringConverter;

/**
 * A Java converter whose declared JSON_BINDER member is not a JsonReader.BindObject —
 * the Java processor errors on an invalid binder type; the generator must reject the
 * converter (warn + runtime fallback). Pinned by GeneratorAttributesSpec.
 */
public class TBadBinderConv {
	public static final JsonReader.ReadObject<String> JSON_READER = new JsonReader.ReadObject<String>() {
		@Override
		public String read(JsonReader reader) throws IOException {
			return StringConverter.READER.read(reader);
		}
	};
	public static final JsonWriter.WriteObject<String> JSON_WRITER = new JsonWriter.WriteObject<String>() {
		@Override
		public void write(JsonWriter writer, String value) {
			StringConverter.WRITER.write(writer, value);
		}
	};
	public static final String JSON_BINDER = "not a binder";
}
