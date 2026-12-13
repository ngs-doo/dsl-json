package com.dslplatform.json;

import com.dslplatform.json.runtime.Settings;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Security regressions for name-based dispatch: escaped keys hash and compare as the
 * DECODED string, colliding names verify exact matches (hashMatch=false on generated
 * converters; the runtime verifies collision duplicates regardless), enum constants
 * verify exact names, unicode escapes bind like standard parsers.
 */
public class SecurityTest {

	// SDYECSQ and TASJXOU collide under FNV-1a-32 (353666193)
	public enum Level { SDYECSQ, AMBER }

	@CompiledJson
	public static class Sec {
		public String sub;
		public String title;
		public boolean active;
	}

	@CompiledJson
	public static class SecEnum {
		public Level level;
	}

	// n3307663 and n519524 collide under FNV-1a-32 (-1167882741)
	@CompiledJson
	public static class CollisionMitigated {
		@JsonAttribute(hashMatch = false)
		public int n3307663;
	}

	@CompiledJson
	public static class StreamMitigated {
		@JsonAttribute(hashMatch = false)
		public String title;
	}

	@CompiledJson
	public static class EscapedName {
		@JsonAttribute(name = "a\"b")
		public String quoted;
	}

	@CompiledJson(onUnknown = CompiledJson.Behavior.FAIL)
	public static class SecFail {
		public String sub;
	}

	@CompiledJson
	public static class Uni {
		public String žlutý;
	}

	// unannotated — served by the runtime analyzers
	public static class RuntimeUni {
		public String žlutý;
	}

	private final DslJson<Object> gen = new DslJson<>();
	private final DslJson<Object> runtime = new DslJson<>(Settings.withRuntime());

	private static byte[] b(String s) {
		return s.getBytes(StandardCharsets.UTF_8);
	}

	private <T> T parse(DslJson<Object> dsl, Class<T> type, String json) throws IOException {
		byte[] in = b(json);
		return dsl.deserialize(type, in, in.length);
	}


	@Test
	public void foldedKeyDoesNotBindGenerated() throws IOException {
		// the key backslash-t + "itle" decodes to TAB + "itle", not to "title"
		Sec s = parse(gen, Sec.class, "{\"sub\":\"alice\",\"title\":\"user\",\"x\":1,\"\\title\":\"active\"}");
		Assert.assertEquals("user", s.title);
		Assert.assertFalse(s.active);
	}

	@Test
	public void foldedKeyDoesNotBindRuntime() throws IOException {
		Sec s = parse(runtime, Sec.class, "{\"sub\":\"alice\",\"title\":\"user\",\"x\":1,\"\\title\":\"active\"}");
		Assert.assertEquals("user", s.title);
	}

	@Test
	public void escapedNewlineKeyDoesNotBind() throws IOException {
		// backslash-t inside the key: decodes to ac + TAB + "ive", folds to "active"
		Sec s = parse(gen, Sec.class, "{\"ac\\tive\":true,\"title\":\"user\"}");
		Assert.assertFalse(s.active);
		Sec s2 = parse(runtime, Sec.class, "{\"ac\\tive\":true,\"title\":\"user\"}");
		Assert.assertFalse(s2.active);
	}

	@Test
	public void unicodeEscapeBindsConsistently() throws IOException {
		// backslash-u0074 + "itle" decodes to "title" — a standard parser binds it, so must dsl-json
		Sec s = parse(gen, Sec.class, "{\"\\u0074itle\":\"boss\"}");
		Assert.assertEquals("boss", s.title);
		Sec s2 = parse(runtime, Sec.class, "{\"\\u0074itle\":\"boss\"}");
		Assert.assertEquals("boss", s2.title);
	}

	@Test
	public void invalidEscapeInKeyThrows() throws IOException {
		byte[] in = b("{\"\\qole\":1}");
		try {
			gen.deserialize(Sec.class, in, in.length);
			Assert.fail("Expecting exception");
		} catch (ParsingException ex) {
			Assert.assertTrue(ex.getMessage().contains("Invalid escape"));
		}
	}

	@Test
	public void legitimateEscapedNameBinds() throws IOException {
		// the wire key "a\"b" decodes to a"b — the property's declared name
		EscapedName e = parse(gen, EscapedName.class, "{\"a\\\"b\":\"y\"}");
		Assert.assertEquals("y", e.quoted);
	}

		// regression: wasLastName/getLastName were stream-guarded — buffer mode rejected
		// (or crashed via getLastName) legitimately decoded escaped keys

	@Test
	public void escapedKeyBindsOnVerifiedShapeGenerated() throws IOException {
		// backslash-u006e + "3307663" decodes to the property name "n3307663"
		CollisionMitigated m = parse(gen, CollisionMitigated.class, "{\"\\u006e3307663\":7}");
		Assert.assertEquals(7, m.n3307663);
	}

	@Test
	public void escapedKeyBindsOnVerifiedShapeRuntime() throws IOException {
		CollisionMitigated m = parse(runtime, CollisionMitigated.class, "{\"\\u006e3307663\":7}");
		Assert.assertEquals(7, m.n3307663);
	}

	@Test
	public void escapedKeyBindsOnVerifiedShapeStream() throws IOException {
		// stream mode already compared decoded names; the fix must not change it
		byte[] in = b("{\"\\u006e3307663\":7}");
		CollisionMitigated m = gen.deserialize(CollisionMitigated.class, new ByteArrayInputStream(in), new byte[64]);
		Assert.assertEquals(7, m.n3307663);
	}

	@Test
	public void escapedEnumValueBindsGenerated() throws IOException {
		// backslash-u0053 + "DYECSQ" decodes to the constant SDYECSQ (AMBER collides on hash)
		SecEnum s = parse(gen, SecEnum.class, "{\"level\":\"\\u0053DYECSQ\"}");
		Assert.assertEquals(Level.SDYECSQ, s.level);
	}

	@Test
	public void escapedEnumValueBindsRuntime() throws IOException {
		SecEnum s = parse(runtime, SecEnum.class, "{\"level\":\"\\u0053DYECSQ\"}");
		Assert.assertEquals(Level.SDYECSQ, s.level);
	}

	@Test
	public void escapedUnknownKeyOnFailModelThrowsParsingException() throws IOException {
		// FAIL must report the decoded name cleanly — getLastName used to crash on the -1 buffer state
		try {
			parse(gen, SecFail.class, "{\"\\u0000evil\":1}");
			Assert.fail("Expecting exception");
		} catch (ParsingException ex) {
			Assert.assertTrue(ex.getMessage().contains("Unknown property detected"));
		}
	}


	@Test
	public void collidingEnumValueIsRejected() throws IOException {
		byte[] in = b("{\"level\":\"TASJXOU\"}");
		try {
			gen.deserialize(SecEnum.class, in, in.length);
			Assert.fail("Expecting exception");
		} catch (IllegalArgumentException expected) {
		}
		try {
			runtime.deserialize(SecEnum.class, in, in.length);
			Assert.fail("Expecting exception");
		} catch (IllegalArgumentException expected) {
		}
	}

	@Test
	public void validEnumValueStillBinds() throws IOException {
		Assert.assertEquals(Level.SDYECSQ, parse(gen, SecEnum.class, "{\"level\":\"SDYECSQ\"}").level);
		Assert.assertEquals(Level.AMBER, parse(runtime, SecEnum.class, "{\"level\":\"AMBER\"}").level);
	}


	@Test
	public void runtimeIgnoresHashMatchOptInByDesign() throws IOException {
		// @JsonAttribute is CLASS-retained: the runtime analyzers cannot see it, so the
		// "always verify" opt-in applies to generated converters only. n519524 collides
		// with the hash of n3307663 and DOES bind on the reflection path — the
		// pre-existing upstream behavior, deliberately preserved.
		CollisionMitigated c = parse(runtime, CollisionMitigated.class, "{\"n519524\":5}");
		Assert.assertEquals(5, c.n3307663);
		CollisionMitigated c2 = parse(runtime, CollisionMitigated.class, "{\"n3307663\":5}");
		Assert.assertEquals(5, c2.n3307663);
	}

	@Test
	public void generatedHashMatchHonoredForCollidingKey() throws IOException {
		CollisionMitigated c = parse(gen, CollisionMitigated.class, "{\"n519524\":5}");
		Assert.assertEquals(0, c.n3307663);
	}

	@Test
	public void streamStraddleKeepsExactNameSemantics() throws IOException {
		// the folded key's backslash straddles readLimit-1: the name is scanned in chars[] mode
		String json = "{\"pad\":\"" + repeat('A', 14) + "\",\"\\title\":\"active\"}";
		byte[] in = b(json);
		int backslash = -1;
		for (int i = 0; i < in.length; i++) {
			if (in[i] == '\\') {
				backslash = i;
				break;
			}
		}
		Assert.assertEquals("alignment of the straddle probe", 25, backslash);
		StreamMitigated m = gen.deserialize(StreamMitigated.class, new ByteArrayInputStream(in), new byte[64]);
		Assert.assertNull(m.title);
	}


	@Test
	public void unicodePropertyNameRoundTrip() throws IOException {
		Uni u = new Uni();
		u.žlutý = "čevapž";
		ByteArrayOutputStream os = new ByteArrayOutputStream();
		gen.serialize(u, os);
		Uni back = parse(gen, Uni.class, os.toString("UTF-8"));
		Assert.assertEquals("čevapž", back.žlutý);
		Uni ext = parse(gen, Uni.class, "{\"žlutý\":\"z\"}");
		Assert.assertEquals("z", ext.žlutý);
	}

	@Test
	public void unicodePropertyNameRuntime() throws IOException {
		RuntimeUni r = new RuntimeUni();
		r.žlutý = "v";
		ByteArrayOutputStream os = new ByteArrayOutputStream();
		runtime.serialize(r, os);
		RuntimeUni back = runtime.deserialize(RuntimeUni.class, os.toByteArray(), os.size());
		Assert.assertEquals("v", back.žlutý);
	}

	private static String repeat(char c, int n) {
		StringBuilder sb = new StringBuilder(n);
		for (int i = 0; i < n; i++) sb.append(c);
		return sb.toString();
	}
}
