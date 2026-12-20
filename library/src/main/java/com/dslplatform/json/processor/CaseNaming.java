package com.dslplatform.json.processor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared skeleton for the case conversion strategies: walk the properties, skip the ones with
 * an explicit name and convert the rest.
 */
abstract class CaseNaming implements NamingStrategy {

	/**
	 * Converts a single property name.
	 *
	 * @param name current JSON name of the property
	 * @return converted name
	 */
	protected abstract String convert(String name);

	@Override
	public Map<PropertyInfo, String> prepareNames(List<PropertyInfo> properties) {
		Map<PropertyInfo, String> result = new LinkedHashMap<PropertyInfo, String>();
		for (PropertyInfo p : properties) {
			if (p.alias() != null) continue;
			String converted = convert(p.id());
			if (!converted.equals(p.id())) result.put(p, converted);
		}
		return result;
	}
}
