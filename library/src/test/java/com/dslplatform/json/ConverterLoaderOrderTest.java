package com.dslplatform.json;

import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;

/**
 * The external-converter probe walks the registered classloaders in registration order, so
 * with more than one loader the first one that can supply a converter wins. That order has to
 * be the insertion order: a hash set would order by ClassLoader identity hash, which is not
 * stable between JVM runs, making the winning converter — and therefore the wire format —
 * vary from run to run.
 */
public class ConverterLoaderOrderTest {

	public static class Marker {
		public int x;
	}

	static class FirstReader implements JsonReader.ReadObject<Marker> {
		@Override
		public Marker read(JsonReader reader) throws IOException {
			return new Marker();
		}
	}

	static class SecondReader implements JsonReader.ReadObject<Marker> {
		@Override
		public Marker read(JsonReader reader) throws IOException {
			return new Marker();
		}
	}

	/** Serves the given converter for any conventionally named converter class. */
	private static class StubLoader extends ClassLoader {
		private final Class<?> converter;

		StubLoader(final ClassLoader parent, final Class<?> converter) {
			super(parent);
			this.converter = converter;
		}

		@Override
		protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
			if (name.endsWith("_DslJsonConverter")) return converter;
			return super.loadClass(name, resolve);
		}
	}

	@SuppressWarnings("rawtypes")
	static class FirstConverter implements Configuration {
		@Override
		public void configure(DslJson json) {
			json.registerReader(Marker.class, new FirstReader());
		}
	}

	@SuppressWarnings("rawtypes")
	static class SecondConverter implements Configuration {
		@Override
		public void configure(DslJson json) {
			json.registerReader(Marker.class, new SecondReader());
		}
	}

	private DslJson<Object> jsonWith(final ClassLoader... loaders) {
		DslJson.Settings<Object> settings = new DslJson.Settings<Object>();
		for (ClassLoader loader : loaders) {
			settings.includeServiceLoader(loader);
		}
		return new DslJson<Object>(settings);
	}

	@Test
	public void firstRegisteredLoaderWins() {
		DslJson<Object> json = jsonWith(
				new StubLoader(getClass().getClassLoader(), FirstConverter.class),
				new StubLoader(getClass().getClassLoader(), SecondConverter.class));
		JsonReader.ReadObject<?> reader = json.tryFindReader(Marker.class);
		Assert.assertNotNull("no reader registered for Marker", reader);
		Assert.assertEquals(FirstReader.class, reader.getClass());
	}

	@Test
	public void orderFollowsRegistrationNotDeclaration() {
		// reversed registration order must reverse the winner — the probe walks the loaders
		// in the order they were added, so this is the observable contract
		DslJson<Object> json = jsonWith(
				new StubLoader(getClass().getClassLoader(), SecondConverter.class),
				new StubLoader(getClass().getClassLoader(), FirstConverter.class));
		JsonReader.ReadObject<?> reader = json.tryFindReader(Marker.class);
		Assert.assertNotNull("no reader registered for Marker", reader);
		Assert.assertEquals(SecondReader.class, reader.getClass());
	}

	@Test
	public void reRegisteringTheSameLoaderKeepsItsPosition() {
		StubLoader second = new StubLoader(getClass().getClassLoader(), SecondConverter.class);
		StubLoader first = new StubLoader(getClass().getClassLoader(), FirstConverter.class);
		DslJson<Object> json = jsonWith(second, first, second);
		JsonReader.ReadObject<?> reader = json.tryFindReader(Marker.class);
		Assert.assertNotNull("no reader registered for Marker", reader);
		Assert.assertEquals(SecondReader.class, reader.getClass());
	}
}
