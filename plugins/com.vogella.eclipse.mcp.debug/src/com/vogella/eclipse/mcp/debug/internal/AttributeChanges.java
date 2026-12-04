package com.vogella.eclipse.mcp.debug.internal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/** The free-form attribute changes of a call, converted to the types a launch configuration stores. */
record AttributeChanges(Map<String, Object> values, Set<String> removals) {

	static AttributeChanges of(Map<String, Object> arguments, Map<String, Object> existing) throws McpToolException {
		Map<String, Object> values = new LinkedHashMap<>();
		for (Map.Entry<String, Object> entry : object(arguments, "attributes").entrySet()) { //$NON-NLS-1$
			values.put(entry.getKey(), convert(entry.getKey(), entry.getValue(), existing.get(entry.getKey())));
		}
		for (Map.Entry<String, Object> entry : object(arguments, "stringSets").entrySet()) { //$NON-NLS-1$
			if (!(entry.getValue() instanceof List<?> list)) {
				throw new McpToolException("stringSets '%s' must be an array of strings.".formatted(entry.getKey())); //$NON-NLS-1$
			}
			if (values.put(entry.getKey(), new LinkedHashSet<>(strings(entry.getKey(), list))) != null) {
				throw new McpToolException("'%s' is in both attributes and stringSets.".formatted(entry.getKey())); //$NON-NLS-1$
			}
		}
		Set<String> removals = new LinkedHashSet<>();
		Object remove = arguments.get("removeAttributes"); //$NON-NLS-1$
		if (remove instanceof List<?> list) {
			removals.addAll(strings("removeAttributes", list)); //$NON-NLS-1$
		} else if (remove != null) {
			throw new McpToolException("'removeAttributes' must be an array of strings."); //$NON-NLS-1$
		}
		for (String key : removals) {
			if (values.containsKey(key)) {
				throw new McpToolException("'%s' is both set and removed.".formatted(key)); //$NON-NLS-1$
			}
		}
		return new AttributeChanges(values, removals);
	}

	Set<String> keys() {
		Set<String> keys = new LinkedHashSet<>(values.keySet());
		keys.addAll(removals);
		return keys;
	}

	static Object json(Object value) {
		if (value instanceof Map<?, ?> map) {
			JsonObject object = new JsonObject();
			map.forEach((key, item) -> object.put(String.valueOf(key), item));
			return object;
		}
		if (value instanceof List<?> || value instanceof Set<?>) {
			JsonArray array = new JsonArray();
			(value instanceof Set<?> set ? new TreeSet<>(set) : (List<?>) value).forEach(array::add);
			return array;
		}
		return value;
	}

	private static Map<String, Object> object(Map<String, Object> arguments, String name) throws McpToolException {
		Object value = arguments.get(name);
		if (value == null) {
			return Map.of();
		}
		if (!(value instanceof Map<?, ?> map)) {
			throw new McpToolException("'%s' must be an object.".formatted(name)); //$NON-NLS-1$
		}
		Map<String, Object> result = new LinkedHashMap<>();
		map.forEach((key, item) -> result.put(String.valueOf(key), item));
		return result;
	}

	private static Object convert(String key, Object value, Object old) throws McpToolException {
		if (value instanceof String || value instanceof Boolean) {
			return value;
		}
		if ((value instanceof Long || value instanceof Integer)
				&& ((Number) value).longValue() == ((Number) value).intValue()) {
			return Integer.valueOf(((Number) value).intValue());
		}
		if (value instanceof List<?> list) {
			List<String> items = strings(key, list);
			return old instanceof Set<?> ? new LinkedHashSet<>(items) : items;
		}
		if (value instanceof Map<?, ?> map) {
			Map<String, String> result = new LinkedHashMap<>();
			for (Map.Entry<?, ?> entry : map.entrySet()) {
				if (!(entry.getValue() instanceof String text)) {
					throw new McpToolException("Attribute '%s' is a map, so its values must be strings.".formatted(key)); //$NON-NLS-1$
				}
				result.put(String.valueOf(entry.getKey()), text);
			}
			return result;
		}
		throw new McpToolException(
				"Attribute '%s' must be a string, boolean, 32-bit integer, array or object; use removeAttributes to remove it." //$NON-NLS-1$
						.formatted(key));
	}

	private static List<String> strings(String key, List<?> list) throws McpToolException {
		List<String> result = new ArrayList<>();
		for (Object item : list) {
			if (!(item instanceof String text)) {
				throw new McpToolException("'%s' takes strings only.".formatted(key)); //$NON-NLS-1$
			}
			result.add(text);
		}
		return result;
	}
}
