package com.vogella.eclipse.mcp.server.internal;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Which tools an endpoint publishes and how they are described. The query of the URL a client was given
 * can override what the preferences say: {@code compact}, {@code toolsets} and {@code exclude}.
 */
public record ViewSelection(int compact, Set<String> toolSets, Set<String> excluded) {

	public ViewSelection {
		toolSets = Collections.unmodifiableSet(new TreeSet<>(toolSets));
		excluded = Collections.unmodifiableSet(new TreeSet<>(excluded));
	}

	/** The selection of {@code request}: its query on top of {@code defaults}. */
	public static ViewSelection of(HttpServletRequest request, ViewSelection defaults) {
		String query = request.getQueryString();
		if (query == null || query.isBlank()) {
			return defaults;
		}
		int compact = defaults.compact();
		Set<String> toolSets = defaults.toolSets();
		SortedSet<String> excluded = new TreeSet<>(defaults.excluded());
		for (String pair : query.split("&")) {
			int equals = pair.indexOf('=');
			String key = decode(equals < 0 ? pair : pair.substring(0, equals));
			String value = equals < 0 ? "" : decode(pair.substring(equals + 1));
			switch (key) {
			case "compact" -> compact = level(value, 1);
			case "toolsets" -> {
				toolSets = names(value);
				if (toolSets.contains("all")) {
					toolSets = new TreeSet<>();
				}
			}
			case "exclude" -> excluded.addAll(names(value));
			default -> {
				// other parameters are the client's own
			}
			}
		}
		return new ViewSelection(compact, toolSets, excluded);
	}

	/** 0 for no, false or off; 2 for 2 or minimal; 1 for anything else, such as 1, true or an empty value. */
	public static int level(String value, int otherwise) {
		return switch (value.strip().toLowerCase(Locale.ROOT)) {
		case "0", "false", "no", "off" -> 0;
		case "2", "minimal" -> 2;
		case "", "1", "true", "yes", "on" -> 1;
		default -> otherwise;
		};
	}

	/** The decoded text, or the text itself when a stray percent sign makes it undecodable. */
	private static String decode(String text) {
		try {
			return URLDecoder.decode(text, StandardCharsets.UTF_8);
		} catch (IllegalArgumentException e) {
			return text;
		}
	}

	private static SortedSet<String> names(String commaSeparated) {
		SortedSet<String> names = new TreeSet<>();
		for (String name : commaSeparated.split(",")) {
			String normalized = name.strip().toLowerCase(Locale.ROOT);
			if (!normalized.isEmpty()) {
				names.add(normalized);
			}
		}
		return names;
	}
}
