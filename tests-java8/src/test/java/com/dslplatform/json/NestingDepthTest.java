package com.dslplatform.json;

import com.dslplatform.json.runtime.Settings;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.List;

public class NestingDepthTest {

	private static String nestedArrays(int depth) {
		StringBuilder sb = new StringBuilder(depth * 2);
		for (int i = 0; i < depth; i++) sb.append('[');
		for (int i = 0; i < depth; i++) sb.append(']');
		return sb.toString();
	}

	private static String nestedObjects(int depth) {
		StringBuilder sb = new StringBuilder(depth * 6 + 4);
		for (int i = 0; i < depth; i++) sb.append("{\"a\":");
		sb.append('1');
		for (int i = 0; i < depth; i++) sb.append('}');
		return sb.toString();
	}

	private static String nestedMixed(int depth) {
		StringBuilder sb = new StringBuilder(depth * 6 + 4);
		for (int i = 0; i < depth; i++) sb.append(i % 2 == 0 ? "[" : "{\"a\":");
		sb.append('1');
		for (int i = depth - 1; i >= 0; i--) sb.append(i % 2 == 0 ? "]" : "}");
		return sb.toString();
	}

	private static byte[] bytes(String s) {
		return s.getBytes(StandardCharsets.UTF_8);
	}

	private final DslJson<Object> runtime = new DslJson<>(Settings.withRuntime());

	private <T> T parse(DslJson<Object> dsl, Class<T> type, String json) throws IOException {
		byte[] in = bytes(json);
		return dsl.deserialize(type, in, in.length);
	}

	private void assertNestingRejected(DslJson<Object> dsl, Class<?> type, String json) throws IOException {
		byte[] in = bytes(json);
		try {
			dsl.deserialize(type, in, in.length);
			Assert.fail("Expected ParsingException for excessive nesting depth");
		} catch (ParsingException ex) {
			Assert.assertTrue("Unexpected message: " + ex.getMessage(),
					ex.getMessage().contains("Maximum nesting depth limit exceeded"));
		}
	}

	@Test
	public void deeplyNestedArraysIntoObjectAreRejected() throws IOException {
		assertNestingRejected(runtime, Object.class, nestedArrays(5000));
	}

	@Test
	public void deeplyNestedObjectsIntoObjectAreRejected() throws IOException {
		assertNestingRejected(runtime, Object.class, nestedObjects(5000));
	}

	@Test
	public void deeplyNestedMixedStructuresIntoObjectAreRejected() throws IOException {
		assertNestingRejected(runtime, Object.class, nestedMixed(5000));
	}

	@Test
	public void deeplyNestedArraysIntoGenericListAreRejected() throws IOException {
		assertNestingRejected(runtime, List.class, nestedArrays(5000));
	}

	@Test
	public void deeplyNestedObjectsIntoGenericMapAreRejected() throws IOException {
		assertNestingRejected(runtime, Map.class, nestedObjects(5000));
	}

	@Test
	public void deeplyNestedArraysIntoObjectArrayAreRejected() throws IOException {
		assertNestingRejected(runtime, Object[].class, nestedArrays(5000));
	}

	@Test
	public void defaultLimitAllowsReasonableNesting() throws IOException {
		Object res = parse(runtime, Object.class, nestedArrays(1000));
		Assert.assertTrue(res instanceof List);
		assertNestingRejected(runtime, Object.class, nestedArrays(1001));
	}

	@Test
	public void nestingDepthLimitIsConfigurable() throws IOException {
		DslJson<Object> dsl = new DslJson<>(Settings.withRuntime().limitNestingDepth(4));
		Assert.assertTrue(parse(dsl, Object.class, nestedArrays(4)) instanceof List);
		assertNestingRejected(dsl, Object.class, nestedArrays(5));
		Assert.assertTrue(parse(dsl, Object.class, nestedObjects(4)) instanceof Map);
		assertNestingRejected(dsl, Object.class, nestedObjects(5));
		assertNestingRejected(dsl, Object.class, nestedMixed(5));
	}

	@Test(expected = IllegalArgumentException.class)
	public void nestingDepthLimitMustBePositive() {
		Settings.withRuntime().limitNestingDepth(0);
	}

	@Test
	public void readerIsReusableAfterDepthFailure() throws IOException {
		assertNestingRejected(runtime, Object.class, nestedArrays(5000));
		Assert.assertTrue(parse(runtime, Object.class, "[[1]]") instanceof List);
		assertNestingRejected(runtime, Object.class, nestedArrays(5000));
		Assert.assertTrue(parse(runtime, Object.class, "{\"a\":[1,2]}") instanceof Map);
	}
}
