package com.dslplatform.json;

import com.dslplatform.json.processor.CamelCaseNaming;
import com.dslplatform.json.processor.MinifiedNaming;
import com.dslplatform.json.processor.PascalCaseNaming;
import com.dslplatform.json.processor.SnakeCaseNaming;
import com.dslplatform.json.runtime.Settings;
import com.dslplatform.json.test.KeyedNamingStrategyExternal;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * Property naming strategies: wire names produced at compile time must survive a round trip,
 * explicit names and alternative names must be left alone.
 * <p>
 * Property indexes are set so the expected wire order is deterministic — public field order
 * without an index is not part of the contract.
 */
public class NamingStrategyTest {

	@CompiledJson(namingStrategy = KeyedNamingStrategyExternal.class)
	public static class Custom {
		@JsonAttribute(index = 1)
		public int myValue;
		@JsonAttribute(index = 2, name = "fixed")
		public String kept;
		@JsonAttribute(index = 3, alternativeNames = {"legacyName"})
		public String aliased;
	}

	@CompiledJson(namingStrategy = PascalCaseNaming.class)
	public static class Pascal {
		@JsonAttribute(index = 1)
		public int myValue;
		@JsonAttribute(index = 2)
		public String otherName;
	}

	@CompiledJson(namingStrategy = SnakeCaseNaming.class)
	public static class Snake {
		@JsonAttribute(index = 1)
		public int myValue;
		@JsonAttribute(index = 2)
		public String httpURLValue;
	}

	@CompiledJson(namingStrategy = CamelCaseNaming.class)
	public static class Camel {
		public int MyValue;
	}

	@CompiledJson(namingStrategy = MinifiedNaming.class)
	public static class Minified {
		@JsonAttribute(index = 1)
		public int width;
		@JsonAttribute(index = 2)
		public int height;
		@JsonAttribute(index = 3)
		public String name;
		@JsonAttribute(index = 4, name = "n")
		public int customNumber;
	}

	@CompiledJson
	public static class Plain {
		public int myValue;
	}

	private final DslJson<Object> dslJson = new DslJson<>(Settings.withRuntime().includeServiceLoader());

	private String serialize(Object instance) throws IOException {
		ByteArrayOutputStream os = new ByteArrayOutputStream();
		dslJson.serialize(instance, os);
		return os.toString();
	}

	@Test
	public void customStrategyRenamesOnlyImplicitNames() throws IOException {
		Custom c = new Custom();
		c.myValue = 1;
		c.kept = "k";
		c.aliased = "a";
		// "fixed" carries an explicit name, so the strategy leaves it alone
		Assert.assertEquals("{\"k_myValue\":1,\"fixed\":\"k\",\"k_aliased\":\"a\"}", serialize(c));
	}

	@Test
	public void alternativeNamesStayReadable() throws IOException {
		String json = "{\"legacyName\":\"v\"}";
		Custom c = dslJson.deserialize(Custom.class, json.getBytes("UTF-8"), json.length());
		Assert.assertEquals("v", c.aliased);
	}

	@Test
	public void pascalCase() throws IOException {
		Pascal p = new Pascal();
		p.myValue = 1;
		p.otherName = "x";
		String json = serialize(p);
		Assert.assertEquals("{\"MyValue\":1,\"OtherName\":\"x\"}", json);
		byte[] bytes = json.getBytes("UTF-8");
		Pascal res = dslJson.deserialize(Pascal.class, bytes, bytes.length);
		Assert.assertEquals(1, res.myValue);
		Assert.assertEquals("x", res.otherName);
	}

	@Test
	public void snakeCaseKeepsAcronymsTogether() throws IOException {
		Snake s = new Snake();
		s.myValue = 1;
		s.httpURLValue = "u";
		Assert.assertEquals("{\"my_value\":1,\"http_url_value\":\"u\"}", serialize(s));
	}

	@Test
	public void camelCaseLowercasesLeadingUpper() throws IOException {
		Camel c = new Camel();
		c.MyValue = 2;
		Assert.assertEquals("{\"myValue\":2}", serialize(c));
	}

	@Test
	public void minifiedKeepsExplicitNames() throws IOException {
		Minified m = new Minified();
		m.width = 1;
		m.height = 2;
		m.name = "n";
		m.customNumber = 3;
		// the explicit "n" reserves its letter, so "name" minifies to "n0"
		Assert.assertEquals("{\"w\":1,\"h\":2,\"n0\":\"n\",\"n\":3}", serialize(m));
	}

	@Test
	public void noStrategyKeepsJavaNames() throws IOException {
		Plain p = new Plain();
		p.myValue = 1;
		Assert.assertEquals("{\"myValue\":1}", serialize(p));
	}
}
