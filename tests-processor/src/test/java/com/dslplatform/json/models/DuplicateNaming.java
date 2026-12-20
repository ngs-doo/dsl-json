package com.dslplatform.json.models;

import com.dslplatform.json.CompiledJson;
import com.dslplatform.json.processor.NamingStrategy;
import com.dslplatform.json.processor.PropertyInfo;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A strategy which maps two properties onto the same wire name — the generated converter
 * would write both keys and read into only one of them, so generation must fail.
 */
@CompiledJson(namingStrategy = DuplicateNaming.Same.class)
public class DuplicateNaming {
	public int first;
	public int second;

	public static class Same implements NamingStrategy {
		@Override
		public Map<PropertyInfo, String> prepareNames(List<PropertyInfo> properties) {
			Map<PropertyInfo, String> result = new LinkedHashMap<PropertyInfo, String>();
			for (PropertyInfo p : properties) {
				result.put(p, "same");
			}
			return result;
		}
	}
}
