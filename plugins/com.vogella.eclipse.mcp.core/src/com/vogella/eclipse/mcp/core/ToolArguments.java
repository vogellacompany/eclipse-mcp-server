package com.vogella.eclipse.mcp.core;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Type-safe access to the loosely typed argument map an MCP client sends.
 */
public final class ToolArguments {

	private final Map<String, Object> arguments;

	private ToolArguments(Map<String, Object> arguments) {
		this.arguments = arguments == null ? Map.of() : arguments;
	}

	public static ToolArguments of(Map<String, Object> arguments) {
		return new ToolArguments(arguments);
	}

	/** Whether the client sent the argument at all. */
	public boolean has(String name) {
		return arguments.get(name) != null;
	}

	/** Returns the trimmed value, or {@code null} when absent or blank. */
	public String getString(String name) {
		Object value = arguments.get(name);
		if (value == null) {
			return null;
		}
		String text = String.valueOf(value).trim();
		return text.isEmpty() ? null : text;
	}

	/** Returns the value exactly as sent, whitespace included, or {@code null} when absent. */
	public String getText(String name) {
		Object value = arguments.get(name);
		return value == null ? null : String.valueOf(value);
	}

	public String getString(String name, String fallback) {
		String value = getString(name);
		return value == null ? fallback : value;
	}

	/** Returns the trimmed entries of a list, blank ones left out; empty when absent or no list. */
	public List<String> getStrings(String name) {
		if (!(arguments.get(name) instanceof List<?> list)) {
			return List.of();
		}
		return list.stream().filter(Objects::nonNull).map(entry -> String.valueOf(entry).trim())
				.filter(entry -> !entry.isEmpty()).toList();
	}

	public boolean getBoolean(String name, boolean fallback) {
		Object value = arguments.get(name);
		if (value instanceof Boolean bool) {
			return bool.booleanValue();
		}
		if (value == null) {
			return fallback;
		}
		String text = String.valueOf(value).trim();
		return "true".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text) ? Boolean.parseBoolean(text) : fallback;
	}

	/** Returns the value clamped into {@code [min, max]}, or {@code fallback} when absent or unparsable. */
	public int getInt(String name, int fallback, int min, int max) {
		Object value = arguments.get(name);
		int result = fallback;
		if (value instanceof Number number) {
			result = number.intValue();
		} else if (value != null) {
			try {
				result = Integer.parseInt(String.valueOf(value).trim());
			} catch (NumberFormatException e) {
				result = fallback;
			}
		}
		return Math.clamp(result, min, max);
	}
}
