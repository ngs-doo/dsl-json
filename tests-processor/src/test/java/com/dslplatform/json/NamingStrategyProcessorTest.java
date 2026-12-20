package com.dslplatform.json;

import com.dslplatform.json.models.DuplicateNaming;
import com.dslplatform.json.models.GloballyNamed;
import com.dslplatform.json.models.KeyedNaming;
import com.dslplatform.json.models.UnknownKeyNaming;
import com.dslplatform.json.processor.CompiledJsonAnnotationProcessor;
import com.dslplatform.json.processor.PascalCaseNaming;
import com.dslplatform.json.processor.SnakeCaseNaming;
import com.dslplatform.json.processor.StructInfo;
import org.junit.Assert;
import org.junit.Test;

import javax.annotation.processing.Processor;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Naming strategy support at the annotation processor level: the keyed API, the diagnostics
 * for a bad strategy result, and the build wide dsljson.naming option.
 */
public class NamingStrategyProcessorTest extends AbstractAnnotationProcessorTest {

	@Override
	protected Collection<Processor> getProcessors() {
		return Collections.<Processor>singletonList(new CompiledJsonAnnotationProcessor());
	}

	@Override
	protected List<String> getDefaultArguments() {
		return Collections.emptyList();
	}

	private static void assertDiagnostic(
			Diagnostic.Kind kind,
			String messagePart,
			List<Diagnostic<? extends JavaFileObject>> diagnostics) {
		for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics) {
			if (diagnostic.getKind() == kind
					&& diagnostic.getMessage(Locale.ENGLISH).contains(messagePart)) {
				return;
			}
		}
		List<String> all = new ArrayList<String>();
		for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics) {
			all.add(diagnostic.getKind() + ": " + diagnostic.getMessage(Locale.ENGLISH));
		}
		Assert.fail("Expected " + kind + " containing '" + messagePart + "', got: " + all);
	}

	/** The generated reader dispatches on the FNV-1a hash of the wire name. */
	private static String dispatchOf(String wireName) {
		return "case " + StructInfo.calcHash(wireName) + ":";
	}

	private static void assertNoErrors(List<Diagnostic<? extends JavaFileObject>> diagnostics) {
		for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics) {
			Assert.assertFalse(
					diagnostic.getKind() + ": " + diagnostic.getMessage(Locale.ENGLISH),
					diagnostic.getKind() == Diagnostic.Kind.ERROR);
		}
	}

	private static String readGenerated(File dir, String name) throws IOException {
		File found = find(dir, name);
		Assert.assertNotNull("generated source " + name + " not found under " + dir, found);
		return new String(Files.readAllBytes(found.toPath()), StandardCharsets.UTF_8);
	}

	private static File find(File dir, String name) {
		File[] children = dir.listFiles();
		if (children == null) return null;
		for (File child : children) {
			if (child.isDirectory()) {
				File found = find(child, name);
				if (found != null) return found;
			} else if (child.getName().equals(name)) {
				return child;
			}
		}
		return null;
	}

	@Test
	public void keyedNamingStrategyIsAccepted() {
		checkValidCompilation(KeyedNaming.class);
	}

	@Test
	public void duplicateWireNamesAreRejected() {
		List<Diagnostic<? extends JavaFileObject>> diagnostics = compileTestCase(DuplicateNaming.class);
		assertDiagnostic(
				Diagnostic.Kind.ERROR,
				"Naming strategy produced duplicate JSON property name 'same'",
				diagnostics);
	}

	@Test
	public void unknownPropertyKeyIsReported() {
		List<Diagnostic<? extends JavaFileObject>> diagnostics = compileTestCase(UnknownKeyNaming.class);
		assertDiagnostic(
				Diagnostic.Kind.WARNING,
				"Naming strategy returned a name for an unknown property",
				diagnostics);
	}

	@Test
	public void globalOptionRenamesProperties() throws IOException {
		File out = Files.createTempDirectory("dsljson-naming").toFile();
		List<Diagnostic<? extends JavaFileObject>> diagnostics = compileTestCase(
				Arrays.asList(
						"-Adsljson.naming=" + PascalCaseNaming.class.getName(),
						"-s", out.getAbsolutePath()),
				GloballyNamed.class);
		assertNoErrors(diagnostics);

		String generated = readGenerated(out, "_GloballyNamed_DslJsonConverter.java");
		Assert.assertTrue("expected the PascalCase wire name in the generated converter",
				generated.contains(dispatchOf("MyValue")));
		Assert.assertTrue("expected the PascalCase wire name in the generated converter",
				generated.contains(dispatchOf("OtherName")));
	}

	@Test
	public void classAnnotationOverridesGlobalOption() throws IOException {
		File out = Files.createTempDirectory("dsljson-naming").toFile();
		List<Diagnostic<? extends JavaFileObject>> diagnostics = compileTestCase(
				Arrays.asList(
						"-Adsljson.naming=" + PascalCaseNaming.class.getName(),
						"-s", out.getAbsolutePath()),
				KeyedNaming.class);
		assertNoErrors(diagnostics);

		// the class level strategy wins, so its prefix shows up instead of PascalCase
		String generated = readGenerated(out, "_KeyedNaming_DslJsonConverter.java");
		Assert.assertTrue("expected the strategy prefix in the generated converter",
				generated.contains(dispatchOf("p_myValue")));
	}

	@Test
	public void globalOptionAcceptsAnyBuiltinStrategy() throws IOException {
		File out = Files.createTempDirectory("dsljson-naming").toFile();
		List<Diagnostic<? extends JavaFileObject>> diagnostics = compileTestCase(
				Arrays.asList(
						"-Adsljson.naming=" + SnakeCaseNaming.class.getName(),
						"-s", out.getAbsolutePath()),
				GloballyNamed.class);
		assertNoErrors(diagnostics);
		String generated = readGenerated(out, "_GloballyNamed_DslJsonConverter.java");
		Assert.assertTrue("expected the snake_case wire name in the generated converter",
				generated.contains(dispatchOf("my_value")));
	}
}
