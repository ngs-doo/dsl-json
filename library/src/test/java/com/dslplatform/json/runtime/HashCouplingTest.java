package com.dslplatform.json.runtime;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import com.dslplatform.json.processor.StructInfo;

import java.nio.charset.StandardCharsets;

public class HashCouplingTest {

	private static int reference(String s) {
		byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
		long hash = 0x811c9dc5L;
		for (byte b : bytes) {
			hash ^= b;
			hash *= 0x1000193L;
		}
		return (int) hash;
	}

	private static int referenceWeak(String s) {
		byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
		int hash = 0;
		for (byte b : bytes) {
			hash += b;
		}
		return hash;
	}

	private static final String[] NAMES = {
		"sub", "title", "active", "n3307663", "n519524",
		"SDYECSQ", "AMBER", "žlutý", "a\"b", "", "\u0000evil", "\uD83D\uDE00emoji",
		"aVeryLongPropertyNameWithoutAnyCollisions1234567890"
	};

	@Test
	public void runtimeAndProcessorAgreeWithReference() {
		for (String s : NAMES) {
			assertEquals("runtime calcHash drift for '" + s + "'", reference(s), DecodePropertyInfo.calcHash(s));
			assertEquals("processor calcHash drift for '" + s + "'", reference(s), StructInfo.calcHash(s));
		}
	}

	@Test
	@SuppressWarnings("deprecation") // the weak-hash coupling test outlives the API it guards
	public void weakHashesAgreeWithReference() {
		for (String s : NAMES) {
			assertEquals("runtime calcWeakHash drift for '" + s + "'", referenceWeak(s), DecodePropertyInfo.calcWeakHash(s));
			assertEquals("processor calcWeakHash drift for '" + s + "'", referenceWeak(s), StructInfo.calcWeakHash(s));
		}
	}
}
