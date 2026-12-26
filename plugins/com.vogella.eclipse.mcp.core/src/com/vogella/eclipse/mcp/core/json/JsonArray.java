package com.vogella.eclipse.mcp.core.json;

import java.util.ArrayList;
import java.util.List;

/**
 * A JSON array.
 */
public final class JsonArray {

	private final List<Object> values = new ArrayList<>();

	/**
	 * Appends an element. Accepted values are {@link JsonObject}, {@link JsonArray},
	 * {@link String}, {@link Number}, {@link Boolean}, {@code null}, maps and collections.
	 */
	public JsonArray add(Object value) {
		values.add(value);
		return this;
	}

	/** Appends every element of {@code values}, in their order. */
	public JsonArray addAll(Iterable<?> values) {
		values.forEach(this.values::add);
		return this;
	}

	/** An array of {@code values}, in their order. */
	public static JsonArray of(Iterable<?> values) {
		return new JsonArray().addAll(values);
	}

	public int size() {
		return values.size();
	}

	public boolean isEmpty() {
		return values.isEmpty();
	}

	List<Object> values() {
		return values;
	}

	@Override
	public String toString() {
		return Json.write(this);
	}
}
