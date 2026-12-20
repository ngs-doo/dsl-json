package com.dslplatform.json.test;

import com.dslplatform.json.processor.NamingStrategy;
import com.dslplatform.json.processor.PropertyInfo;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Naming strategy on the keyed API: keys the returned names by the very PropertyInfo
 * instances the framework passed in. Lives in a separate artifact so it is already compiled
 * when the annotation processor runs on the consuming module.
 */
public class KeyedNamingStrategyExternal implements NamingStrategy {

	@Override
	public Map<PropertyInfo, String> prepareNames(List<PropertyInfo> properties) {
		Map<PropertyInfo, String> result = new LinkedHashMap<PropertyInfo, String>();
		for (PropertyInfo p : properties) {
			if (p.alias() != null) continue;
			result.put(p, "k_" + p.id());
		}
		return result;
	}
}
