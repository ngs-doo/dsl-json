package com.dslplatform.json.models;

import com.dslplatform.json.CompiledJson;
import com.dslplatform.json.JsonAttribute;
import com.dslplatform.json.processor.NamingStrategy;
import com.dslplatform.json.processor.PropertyInfo;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Naming strategy on the keyed API — the returned map is keyed by the PropertyInfo instances
 * the framework passed in.
 */
@CompiledJson(namingStrategy = KeyedNaming.Prefix.class)
public class KeyedNaming {
	public int myValue;
	@JsonAttribute(name = "fixed")
	public String kept;

	public static class Prefix implements NamingStrategy {
		@Override
		public Map<PropertyInfo, String> prepareNames(List<PropertyInfo> properties) {
			Map<PropertyInfo, String> result = new LinkedHashMap<PropertyInfo, String>();
			for (PropertyInfo p : properties) {
				if (p.alias() != null) continue;
				result.put(p, "p_" + p.id());
			}
			return result;
		}
	}
}
