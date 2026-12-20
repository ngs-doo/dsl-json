package com.dslplatform.json;

import java.util.*;

class ExternalConverterAnalyzer {
	private final Set<String> lookedUpClasses = new HashSet<String>();
	private final Set<String> appliedClasses = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private final ClassLoader[] classLoaders;

	ExternalConverterAnalyzer(Collection<ClassLoader> classLoaders) {
		this.classLoaders = classLoaders.toArray(new ClassLoader[0]);
	}

	boolean isApplied(Class<?> manifest) {
		return manifest != null && appliedClasses.contains(manifest.getName());
	}

	synchronized boolean tryFindConverter(Class<?> manifest, DslJson<?> dslJson) {
		if (!lookedUpClasses.add(manifest.getName())) return false;
		return apply(manifest, dslJson);
	}

	/**
	 * Lookup without the one-shot latch. {@link #tryFindConverter} records a miss permanently so
	 * converter-less types are not re-scanned on every lookup; a query must not spend that
	 * budget, or one miss would disable the converter for good.
	 */
	synchronized boolean canApply(Class<?> manifest, DslJson<?> dslJson) {
		return apply(manifest, dslJson);
	}

	private boolean apply(Class<?> manifest, DslJson<?> dslJson) {
		final String className = manifest.getName();
		if (appliedClasses.contains(className)) return true;
		String[] converterClassNames = resolveExternalConverterClassNames(className);
		for (ClassLoader cl : classLoaders) {
			for (String ccn : converterClassNames) {
				try {
					Class<?> converterClass = cl.loadClass(ccn);
					if (!Configuration.class.isAssignableFrom(converterClass)) continue;
					Configuration converter = (Configuration) converterClass.newInstance();
					converter.configure(dslJson);
					appliedClasses.add(className);
					return true;
				} catch (ClassNotFoundException ignored) {
				} catch (IllegalAccessException ignored) {
				} catch (InstantiationException ignored) {
				}
			}
		}
		return false;
	}

	private String[] resolveExternalConverterClassNames(final String fullClassName) {
		int dotIndex = fullClassName.lastIndexOf('.');
		if (dotIndex == -1) {
			return new String[]{String.format("_%s_DslJsonConverter", fullClassName)};
		}
		String packageName = fullClassName.substring(0, dotIndex);
		String className = fullClassName.substring(dotIndex + 1);
		return new String[]{
				String.format("%s._%s_DslJsonConverter", packageName, className),
				String.format("dsl_json.%s._%s_DslJsonConverter", packageName, className),
				String.format("dsl_json.%s.%sDslJsonConverter", packageName, className)};
	}
}