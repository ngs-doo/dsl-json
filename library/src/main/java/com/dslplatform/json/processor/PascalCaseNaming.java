package com.dslplatform.json.processor;

/**
 * Converts property names to PascalCase, eg: {@code myProperty} becomes {@code MyProperty}.
 * <p>
 * Only the first character is changed, so acronyms inside the name survive as they are:
 * {@code myURLValue} becomes {@code MyURLValue}. Useful when the JSON is consumed by a
 * PascalCase environment, eg: .NET.
 */
public class PascalCaseNaming extends CaseNaming {

	@Override
	protected String convert(String name) {
		if (name.isEmpty() || Character.isUpperCase(name.charAt(0))) return name;
		return Character.toUpperCase(name.charAt(0)) + name.substring(1);
	}
}
