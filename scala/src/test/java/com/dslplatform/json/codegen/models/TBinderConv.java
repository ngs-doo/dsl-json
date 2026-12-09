package com.dslplatform.json.codegen.models;

import com.dslplatform.json.JsonReader;

import java.io.IOException;
import com.dslplatform.json.JsonWriter;
import com.dslplatform.json.StringConverter;

/**
 * A Java converter with a well-formed JSON_BINDER member — the instance-reuse binder
 * (JsonReader.BindObject) the Java processor validates and uses for binding. The
 * generator accepts the converter; field-level bind delegation is not emitted (yet),
 * so the binder member only proves the validation accepts it. Pinned by
 * GeneratorAttributesSpec.
 */
public class TBinderConv {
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
	public static final JsonReader.BindObject<String> JSON_BINDER = new JsonReader.BindObject<String>() {
		@Override
		public String bind(JsonReader reader, String instance) throws IOException {
			return StringConverter.READER.read(reader);
		}
	};
}
