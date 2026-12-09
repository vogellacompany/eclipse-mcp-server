package com.vogella.eclipse.mcp.server.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.json.Json;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Shortens what tools/list sends, for a client that pays for every token of every tool on each request. A tool
 * keeps its first two description sentences. At level 1 a property keeps its first sentence, at level 2 only
 * its sentences that warn in capitals. A sentence that carries such a warning always stays. The tools
 * themselves are not changed.
 */
public final class CompactTools {

	static final int DESCRIPTION_SENTENCES = 2;

	static final int PROPERTY_SENTENCES = 1;

	/** A word in capitals is a warning such as RUNS or DISCARDS, unless it is one of these acronyms. */
	private static final Pattern CAPITALS = Pattern.compile("\\b[A-Z]{4,}\\b"); //$NON-NLS-1$

	private static final Set<String> ACRONYMS = Set.of("JSON", "HTTP", "HTTPS", "HTML", "YAML", "JAVA", "UTF"); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$ //$NON-NLS-6$ //$NON-NLS-7$

	private static final Set<String> ABBREVIATIONS = Set.of("e.g.", "i.e.", "etc.", "vs.", "approx."); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$

	private CompactTools() {
	}

	/** The tool as a client sees it in compact mode. */
	public static IMcpTool of(IMcpTool tool, int level) {
		return level <= 0 ? tool : new Compact(tool, level);
	}

	public static String description(String text) {
		return shorten(text, DESCRIPTION_SENTENCES);
	}

	/** The input schema with every property description shortened; types, limits and defaults are kept. */
	public static String schema(String json, int level) {
		return Json.write(shortened(Json.parse(json), level));
	}

	private static Object shortened(Object node, int level) {
		if (node instanceof Map<?, ?> map) {
			JsonObject copy = new JsonObject();
			map.forEach((key, value) -> {
				if ("description".equals(key) && value instanceof String text) { //$NON-NLS-1$
					String kept = level >= 2 ? warnings(text) : shorten(text, PROPERTY_SENTENCES);
					if (!kept.isEmpty()) {
						copy.put("description", kept); //$NON-NLS-1$
					}
				} else {
					copy.put(String.valueOf(key), shortened(value, level));
				}
			});
			return copy;
		}
		if (node instanceof List<?> list) {
			JsonArray copy = new JsonArray();
			list.forEach(element -> copy.add(shortened(element, level)));
			return copy;
		}
		return node;
	}

	static String shorten(String text, int keep) {
		List<String> sentences = sentences(text);
		if (sentences.size() <= keep) {
			return text;
		}
		List<String> kept = new ArrayList<>();
		for (int i = 0; i < sentences.size(); i++) {
			if (i < keep || isWarning(sentences.get(i))) {
				kept.add(sentences.get(i));
			}
		}
		return String.join(" ", kept); //$NON-NLS-1$
	}

	/** Only the sentences that warn. */
	private static String warnings(String text) {
		return String.join(" ", sentences(text).stream().filter(CompactTools::isWarning).toList()); //$NON-NLS-1$
	}

	private static boolean isWarning(String sentence) {
		return CAPITALS.matcher(sentence).results().anyMatch(match -> !ACRONYMS.contains(match.group()));
	}

	/** Splits after . ! or ? and a space, except after an abbreviation or before a lower case word. */
	static List<String> sentences(String text) {
		List<String> sentences = new ArrayList<>();
		int start = 0;
		for (int i = 0; i < text.length() - 1; i++) {
			char c = text.charAt(i);
			if ((c == '.' || c == '!' || c == '?') && Character.isWhitespace(text.charAt(i + 1))) {
				int next = i + 1;
				while (next < text.length() && Character.isWhitespace(text.charAt(next))) {
					next++;
				}
				if (next >= text.length() || Character.isLowerCase(text.charAt(next))) {
					continue;
				}
				String before = text.substring(start, i + 1);
				String lastWord = before.substring(before.lastIndexOf(' ') + 1).toLowerCase(java.util.Locale.ROOT);
				if (ABBREVIATIONS.contains(lastWord)) {
					continue;
				}
				sentences.add(before.strip());
				start = next;
				i = next - 1;
			}
		}
		sentences.add(text.substring(start).strip());
		return sentences;
	}

	private record Compact(IMcpTool tool, int level) implements IMcpTool {

		@Override
		public String getName() {
			return tool.getName();
		}

		@Override
		public String getDescription() {
			return description(tool.getDescription());
		}

		@Override
		public String getInputSchema() {
			return schema(tool.getInputSchema(), level);
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
			return tool.call(arguments, monitor);
		}
	}
}
