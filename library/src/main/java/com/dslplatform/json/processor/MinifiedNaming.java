package com.dslplatform.json.processor;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Shortens property names to the first letter, appending a counter on collision, eg:
 * {@code width}/{@code height}/{@code name} become {@code w}/{@code h}/{@code n}.
 * <p>
 * Smaller JSON and faster processing, which is useful when JSON is used for persistence
 * instead of a public API or JavaScript interoperability. Explicitly named properties keep
 * their name and still reserve their first letter against the short names.
 */
public class MinifiedNaming implements NamingStrategy {

	private static String buildShortName(String name, Set<String> names, Map<Character, Integer> counters) {
		String shortName = name.substring(0, 1);
		Character first = name.charAt(0);
		if (!names.contains(shortName)) {
			names.add(shortName);
			counters.put(first, 0);
			return shortName;
		}
		Integer next = counters.get(first);
		if (next == null) {
			next = 0;
		}
		do {
			shortName = first.toString() + next;
			next++;
		} while (names.contains(shortName));
		counters.put(first, next);
		names.add(shortName);
		return shortName;
	}

	@Override
	public Map<PropertyInfo, String> prepareNames(List<PropertyInfo> properties) {
		Map<PropertyInfo, String> result = new LinkedHashMap<PropertyInfo, String>();
		Map<Character, Integer> counters = new HashMap<Character, Integer>();
		Set<String> names = new HashSet<String>();
		for (PropertyInfo p : properties) {
			if (p.alias() != null) {
				names.add(p.alias());
			}
		}
		for (PropertyInfo p : properties) {
			if (p.alias() != null) continue;
			result.put(p, buildShortName(p.id(), names, counters));
		}
		return result;
	}
}
