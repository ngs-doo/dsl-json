package com.dslplatform.json.processor;

/**
 * Converts property names to lowerCamelCase, eg: {@code MyProperty} becomes {@code myProperty}.
 * <p>
 * Java property names are already lowerCamelCase, so for typical models this is a no-op; it
 * matters when the model was ported from a PascalCase environment or uses an uppercase first
 * letter. Only the first character is changed, so {@code myURLValue} stays as it is.
 */
public class CamelCaseNaming extends CaseNaming {

	@Override
	protected String convert(String name) {
		if (name.isEmpty() || Character.isLowerCase(name.charAt(0))) return name;
		return Character.toLowerCase(name.charAt(0)) + name.substring(1);
	}
}
