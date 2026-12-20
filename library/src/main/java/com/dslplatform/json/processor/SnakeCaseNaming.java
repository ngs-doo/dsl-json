package com.dslplatform.json.processor;

/**
 * Converts property names to snake_case, eg: {@code myProperty} becomes {@code my_property}.
 * <p>
 * Acronym runs are kept together and lowercased, so {@code URLValue} becomes {@code url_value}
 * and {@code myHTTP2Server} becomes {@code my_http2_server}.
 */
public class SnakeCaseNaming extends CaseNaming {

	@Override
	protected String convert(String name) {
		final StringBuilder sb = new StringBuilder(name.length() + 4);
		for (int i = 0; i < name.length(); i++) {
			final char c = name.charAt(i);
			if (!Character.isUpperCase(c)) {
				sb.append(c);
				continue;
			}
			if (i > 0) {
				final char prev = name.charAt(i - 1);
				final char next = i + 1 < name.length() ? name.charAt(i + 1) : 0;
				// split before an acronym's last letter ("urlValue") and between words ("myURL")
				if (Character.isLowerCase(prev) || Character.isDigit(prev)
						|| Character.isUpperCase(prev) && Character.isLowerCase(next)) {
					sb.append('_');
				}
			}
			sb.append(Character.toLowerCase(c));
		}
		return sb.toString();
	}
}
