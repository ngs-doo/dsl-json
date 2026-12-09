package com.dslplatform.json.codegen.models;

import com.dslplatform.json.CompiledJson;

/**
 * A Java enum carrying {@code @CompiledJson}. The Scala converter generator skips such
 * enums — they are not extractable case-class shapes; Java enums are served by the
 * runtime EnumAnalyzer baseline (composed Java settings) or by the Java annotation
 * processor, which does emit enum converters. Pinned by GeneratorE2ESpec.
 */
@CompiledJson
public enum TJavaAnnotatedEnum {
	ACTIVE, INACTIVE
}
