package com.vogella.eclipse.mcp.core.json;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A JSON object that keeps its members in insertion order.
 */
public final class JsonObject {

	private final Map<String, Object> values = new LinkedHashMap<>();

	/**
	 * Adds a member. Accepted values are {@link JsonObject}, {@link JsonArray},
	 * {@link String}, {@link Number}, {@link Boolean}, {@code null}, maps and collections.
	 */
	public JsonObject put(String name, Object value) {
		values.put(name, value);
		return this;
	}

	/** The member's value as it was put, or {@code null}. */
	public Object get(String name) {
		return values.get(name);
	}

	/** Removes a member and returns its value, for flags that must not reach the client. */
	public Object remove(String name) {
		return values.remove(name);
	}

	public boolean isEmpty() {
		return values.isEmpty();
	}

	Map<String, Object> values() {
		return values;
	}

	@Override
	public String toString() {
		return Json.write(this);
	}
}
