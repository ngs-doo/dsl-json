package com.dslplatform.json.codegen.models;

import com.dslplatform.json.JsonReader;
import com.dslplatform.json.JsonWriter;
import com.dslplatform.json.StringConverter;

/**
 * A Java converter declaring its members through getJSON_READER/getJSON_WRITER accessors
 * (a form the Java processor's Analysis accepts). The generator must accept it and emit
 * references through the accessors. Pinned by GeneratorAttributesSpec and GeneratorE2ESpec.
 */
public class TGetterConv {
	public static JsonReader.ReadObject<String> getJSON_READER() {
		return StringConverter.READER;
	}

	public static JsonWriter.WriteObject<String> getJSON_WRITER() {
		return StringConverter.WRITER;
	}
}
