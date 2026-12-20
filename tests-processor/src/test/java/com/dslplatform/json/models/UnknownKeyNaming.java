package com.dslplatform.json.models;

import com.dslplatform.json.CompiledJson;
import com.dslplatform.json.processor.NamingStrategy;
import com.dslplatform.json.processor.PropertyInfo;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A strategy which returns a name for a property it was not given — the entry can't be
 * applied and must be reported instead of silently dropped.
 */
@CompiledJson(namingStrategy = UnknownKeyNaming.Fabricated.class)
public class UnknownKeyNaming {
	public int myValue;

	public static class Fabricated implements NamingStrategy {
		@Override
		public Map<PropertyInfo, String> prepareNames(List<PropertyInfo> properties) {
			Map<PropertyInfo, String> result = new LinkedHashMap<PropertyInfo, String>();
			result.put(new PropertyInfo("com.dslplatform.json.models.Other", "absent", "absent", null,
					java.util.Collections.<String>emptyList(), -1, false, "java.lang.String"), "x");
			return result;
		}
	}
}
