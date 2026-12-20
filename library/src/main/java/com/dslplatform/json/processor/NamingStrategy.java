package com.dslplatform.json.processor;

import com.dslplatform.json.Nullable;

import java.util.List;
import java.util.Map;

/**
 * Customizes JSON property names at compile time.
 * <p>
 * A strategy is referenced from {@code @CompiledJson(namingStrategy = ...)} on a class, or
 * configured for the whole compilation through the {@code dsljson.naming} processor option
 * (sbt: {@code dslJsonNaming}); the class level annotation overrides the build option.
 * <p>
 * Renaming happens while the converter is generated — the resulting names are baked into the
 * generated code as name literals and dispatch hashes, so a strategy is not needed at runtime
 * and costs nothing per call. Alternative names are never renamed, which keeps payloads written
 * with the old names readable.
 * <p>
 * Implementations must have a public no-argument constructor and should be stateless: a single
 * instance is reused for every class it is configured on.
 *
 * @see MinifiedNaming
 * @see PascalCaseNaming
 * @see SnakeCaseNaming
 * @see CamelCaseNaming
 */
public interface NamingStrategy {

	/**
	 * Returns the JSON names to use for the properties of a single class, keyed by the very
	 * {@link PropertyInfo} instances passed in. A property absent from the map — or mapped to
	 * {@code null} — keeps its own name, so partial renaming is the normal case; returning
	 * {@code null} from this method renames nothing. Properties arrive in declaration order,
	 * and explicitly named ones (see {@link PropertyInfo#alias()}) should be left alone.
	 *
	 * @param properties properties of the class being processed
	 * @return JSON name per property, or null to rename nothing
	 */
	@Nullable
	default Map<PropertyInfo, String> prepareNames(List<PropertyInfo> properties) {
		return null;
	}

	/**
	 * @param attributes properties of the class being processed, keyed by property id
	 * @return JSON name per property id, or null to rename nothing
	 * @deprecated use {@link #prepareNames(List)} — string keys have to be re-matched against
	 * the property id convention, and a key matching no property is silently dropped
	 */
	@Deprecated
	@Nullable
	default Map<String, String> prepareNames(Map<String, AttributeInfo> attributes) {
		return null;
	}
}
