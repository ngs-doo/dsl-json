package com.dslplatform.json;

import com.dslplatform.json.runtime.Settings;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Colliding FNV-1a-32 names must compile (shared case label + exact-name verification)
 * and dispatch correctly on both codegen and runtime paths.
 */
public class HashCollisionTest {

	// n3307663 and n519524 hash to the same FNV-1a-32 value (-1167882741)

	@CompiledJson
	public static class Pair {
		public int n3307663;
		public String n519524;
	}

	@CompiledJson
	public static class PairMandatory {
		@JsonAttribute(mandatory = true)
		public int n3307663;
		public String n519524;
	}

	@CompiledJson
	public static class AliasCollision {
		public int n3307663;
		@JsonAttribute(alternativeNames = {"n519524"})
		public int p2;
	}

	@CompiledJson
	public static class SelfAliasCollision {
		@JsonAttribute(alternativeNames = {"n519524"})
		public int n3307663;
	}

	@CompiledJson(onUnknown = CompiledJson.Behavior.FAIL)
	public static class PairFail {
		public int n3307663;
		public String n519524;
	}

	// public fields: wire names are the field names verbatim — getter-derived bean
	// names would be capitalized and no longer collide
	public static class RuntimePair {
		public int n3307663;
		public String n519524;
	}

	private final DslJson<Object> dslJson = new DslJson<>();
	private final DslJson<Object> runtimeJson = new DslJson<>(Settings.withRuntime());

	private static byte[] bytes(String s) {
		return s.getBytes(StandardCharsets.UTF_8);
	}

	private static <T> T parse(DslJson<Object> dsl, Class<T> type, String json) throws IOException {
		byte[] input = bytes(json);
		return dsl.deserialize(type, input, input.length);
	}

	@Test
	public void pairDispatchesByExactName() throws IOException {
		Pair p = parse(dslJson, Pair.class, "{\"n3307663\":7,\"n519524\":\"x\"}");
		Assert.assertEquals(7, p.n3307663);
		Assert.assertEquals("x", p.n519524);
		p = parse(dslJson, Pair.class, "{\"n519524\":\"y\",\"n3307663\":9}");
		Assert.assertEquals(9, p.n3307663);
		Assert.assertEquals("y", p.n519524);
	}

	@Test
	public void pairRoundTrip() throws IOException {
		Pair p = new Pair();
		p.n3307663 = 11;
		p.n519524 = "v";
		ByteArrayOutputStream os = new ByteArrayOutputStream();
		dslJson.serialize(p, os);
		Pair back = parse(dslJson, Pair.class, os.toString("UTF-8"));
		Assert.assertEquals(11, back.n3307663);
		Assert.assertEquals("v", back.n519524);
	}

	@Test
	public void pairMandatoryStillEnforced() throws IOException {
		PairMandatory p = parse(dslJson, PairMandatory.class, "{\"n3307663\":1,\"n519524\":\"x\"}");
		Assert.assertEquals(1, p.n3307663);
		Assert.assertEquals("x", p.n519524);
		try {
			parse(dslJson, PairMandatory.class, "{\"n519524\":\"x\"}");
			Assert.fail("Expecting exception");
		} catch (Exception ex) {
			Assert.assertTrue(ex.getMessage().contains("mandatory"));
		}
	}

	@Test
	public void aliasCollisionDispatchesByExactName() throws IOException {
		AliasCollision a = parse(dslJson, AliasCollision.class, "{\"n3307663\":1,\"n519524\":2}");
		Assert.assertEquals(1, a.n3307663);
		Assert.assertEquals(2, a.p2);
		a = parse(dslJson, AliasCollision.class, "{\"p2\":4}");
		Assert.assertEquals(0, a.n3307663);
		Assert.assertEquals(4, a.p2);
	}

	@Test
	public void selfAliasCollisionDispatchesByExactName() throws IOException {
		SelfAliasCollision s = parse(dslJson, SelfAliasCollision.class, "{\"n3307663\":5}");
		Assert.assertEquals(5, s.n3307663);
		s = parse(dslJson, SelfAliasCollision.class, "{\"n519524\":6}");
		Assert.assertEquals(6, s.n3307663);
	}

	@Test
	public void failModeAcceptsCollidingNames() throws IOException {
		PairFail p = parse(dslJson, PairFail.class, "{\"n3307663\":7,\"n519524\":\"x\"}");
		Assert.assertEquals(7, p.n3307663);
		Assert.assertEquals("x", p.n519524);
	}

	@Test
	public void runtimePairDispatchesByExactName() throws IOException {
		RuntimePair p = parse(runtimeJson, RuntimePair.class, "{\"n3307663\":7,\"n519524\":\"x\"}");
		Assert.assertEquals(7, p.n3307663);
		Assert.assertEquals("x", p.n519524);
		p = parse(runtimeJson, RuntimePair.class, "{\"n519524\":\"y\",\"n3307663\":9}");
		Assert.assertEquals(9, p.n3307663);
		Assert.assertEquals("y", p.n519524);
	}
}
