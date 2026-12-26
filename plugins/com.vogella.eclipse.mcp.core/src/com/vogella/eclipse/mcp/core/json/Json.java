package com.vogella.eclipse.mcp.core.json;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads and writes JSON for the small value model of this package.
 */
public final class Json {

	private static final char[] HEX = "0123456789abcdef".toCharArray();

	private Json() {
	}

	/**
	 * Serializes {@link JsonObject}, {@link JsonArray}, {@link JsonRaw}, {@link String},
	 * {@link Number}, {@link Boolean}, {@code null}, maps and collections as compact JSON, since
	 * every character of an answer costs the client tokens. Anything else is written as its string.
	 */
	public static String write(Object value) {
		StringBuilder out = new StringBuilder();
		writeValue(value, out);
		return out.toString();
	}

	/**
	 * Parses a JSON document into {@link Map}, {@link List}, {@link String},
	 * {@link Long}, {@link Double}, {@link Boolean} and {@code null}.
	 *
	 * @throws IllegalArgumentException when the text is not JSON
	 */
	public static Object parse(String text) {
		Parser parser = new Parser(text);
		Object value = parser.value();
		parser.skipWhitespace();
		if (!parser.atEnd()) {
			throw parser.error("Unexpected trailing content");
		}
		return value;
	}

	private static final class Parser {

		private final String text;
		private int at;

		Parser(String text) {
			this.text = text;
		}

		Object value() {
			skipWhitespace();
			if (atEnd()) {
				throw error("Unexpected end of input");
			}
			char c = text.charAt(at);
			return switch (c) {
			case '{' -> object();
			case '[' -> array();
			case '"' -> string();
			case 't' -> literal("true", Boolean.TRUE);
			case 'f' -> literal("false", Boolean.FALSE);
			case 'n' -> literal("null", null);
			default -> number();
			};
		}

		private Map<String, Object> object() {
			Map<String, Object> members = new LinkedHashMap<>();
			at++;
			skipWhitespace();
			if (peek() == '}') {
				at++;
				return members;
			}
			while (true) {
				skipWhitespace();
				if (peek() != '"') {
					throw error("Expected a member name");
				}
				String name = string();
				skipWhitespace();
				expect(':');
				members.put(name, value());
				skipWhitespace();
				if (peek() == ',') {
					at++;
					continue;
				}
				expect('}');
				return members;
			}
		}

		private List<Object> array() {
			List<Object> elements = new ArrayList<>();
			at++;
			skipWhitespace();
			if (peek() == ']') {
				at++;
				return elements;
			}
			while (true) {
				elements.add(value());
				skipWhitespace();
				if (peek() == ',') {
					at++;
					continue;
				}
				expect(']');
				return elements;
			}
		}

		private String string() {
			int start = ++at;
			// most strings have no escape, and those are one substring with no builder at all
			StringBuilder out = null;
			while (true) {
				if (atEnd()) {
					throw error("Unterminated string");
				}
				char c = text.charAt(at);
				if (c == '"') {
					String value = out == null ? text.substring(start, at) : out.append(text, start, at).toString();
					at++;
					return value;
				}
				if (c != '\\') {
					at++;
					continue;
				}
				if (out == null) {
					out = new StringBuilder(at - start + 16);
				}
				out.append(text, start, at++);
				if (atEnd()) {
					throw error("Unterminated escape");
				}
				char escaped = text.charAt(at++);
				switch (escaped) {
				case '"', '\\', '/' -> out.append(escaped);
				case 'b' -> out.append('\b');
				case 'f' -> out.append('\f');
				case 'n' -> out.append('\n');
				case 'r' -> out.append('\r');
				case 't' -> out.append('\t');
				case 'u' -> {
					if (at + 4 > text.length()) {
						throw error("Truncated unicode escape");
					}
					int code = 0;
					for (int end = at + 4; at < end; at++) {
						int digit = Character.digit(text.charAt(at), 16);
						if (digit < 0) {
							throw error("Invalid unicode escape");
						}
						code = code << 4 | digit;
					}
					out.append((char) code);
				}
				default -> throw error("Invalid escape");
				}
				start = at;
			}
		}

		private Number number() {
			int start = at;
			boolean integral = true;
			while (!atEnd()) {
				char c = text.charAt(at);
				if (c == '.' || c == 'e' || c == 'E') {
					integral = false;
				} else if ((c < '0' || c > '9') && c != '-' && c != '+') {
					break;
				}
				at++;
			}
			if (at == start) {
				throw error("Unexpected character");
			}
			String token = text.substring(start, at);
			try {
				// not a conditional expression, which would unbox both and widen the long to a double
				if (integral) {
					return Long.valueOf(token);
				}
				return Double.valueOf(token);
			} catch (NumberFormatException e) {
				throw error("Invalid number");
			}
		}

		private Object literal(String word, Object value) {
			if (!text.startsWith(word, at)) {
				throw error("Unexpected character");
			}
			at += word.length();
			return value;
		}

		private void expect(char c) {
			if (peek() != c) {
				throw error("Expected '" + c + "'");
			}
			at++;
		}

		private char peek() {
			return atEnd() ? 0 : text.charAt(at);
		}

		void skipWhitespace() {
			while (!atEnd() && Character.isWhitespace(text.charAt(at))) {
				at++;
			}
		}

		boolean atEnd() {
			return at >= text.length();
		}

		IllegalArgumentException error(String message) {
			return new IllegalArgumentException(message + " at offset " + at);
		}
	}

	private static void writeValue(Object value, StringBuilder out) {
		switch (value) {
		case null -> out.append("null");
		case String string -> writeString(string, out);
		case JsonObject object -> writeObject(object.values(), out);
		case JsonArray array -> writeArray(array.values(), out);
		case Boolean bool -> out.append(bool.booleanValue());
		case Number number -> writeNumber(number, out);
		case JsonRaw raw -> out.append(raw.json());
		// a Collection rather than an Iterable, which a java.nio.file.Path is too
		case Map<?, ?> map -> writeObject(map, out);
		case Collection<?> values -> writeArray(values, out);
		default -> writeString(String.valueOf(value), out);
		}
	}

	private static void writeObject(Map<?, ?> values, StringBuilder out) {
		out.append('{');
		boolean first = true;
		for (Map.Entry<?, ?> entry : values.entrySet()) {
			if (!first) {
				out.append(',');
			}
			first = false;
			writeString(String.valueOf(entry.getKey()), out);
			out.append(':');
			writeValue(entry.getValue(), out);
		}
		out.append('}');
	}

	private static void writeArray(Iterable<?> values, StringBuilder out) {
		out.append('[');
		boolean first = true;
		for (Object value : values) {
			if (!first) {
				out.append(',');
			}
			first = false;
			writeValue(value, out);
		}
		out.append(']');
	}

	/**
	 * JSON has no spelling for NaN or the infinities, so a ratio that divided by
	 * zero would otherwise produce a document the client cannot parse at all. Null
	 * loses that one value and keeps the rest of the answer readable.
	 */
	private static void writeNumber(Number number, StringBuilder out) {
		// only the floating point types, because a BigInteger too large for a double
		// is still an exact number JSON can spell
		boolean broken = (number instanceof Double || number instanceof Float)
				&& (Double.isNaN(number.doubleValue()) || Double.isInfinite(number.doubleValue()));
		out.append(broken ? "null" : number.toString());
	}

	private static void writeString(String value, StringBuilder out) {
		out.append('"');
		// copies the runs between characters that need escaping in one append each
		int start = 0;
		int length = value.length();
		for (int i = 0; i < length; i++) {
			char c = value.charAt(i);
			if (c >= 0x20 && c != '"' && c != '\\') {
				continue;
			}
			out.append(value, start, i);
			start = i + 1;
			switch (c) {
			case '"' -> out.append("\\\"");
			case '\\' -> out.append("\\\\");
			case '\b' -> out.append("\\b");
			case '\f' -> out.append("\\f");
			case '\n' -> out.append("\\n");
			case '\r' -> out.append("\\r");
			case '\t' -> out.append("\\t");
			default -> out.append("\\u00").append(HEX[c >> 4]).append(HEX[c & 0xf]);
			}
		}
		out.append(value, start, length).append('"');
	}
}
