package com.vogella.eclipse.mcp.web.internal;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Real input events sent through the DevTools protocol, so the page sees trusted events as from a user.
 */
final class UserInput {

	private UserInput() {
	}

	/** Moves to the point and presses and releases the left button {@code clicks} times. */
	static void click(WebBrowser browser, double x, double y, int clicks) throws IOException {
		browser.send("Input.dispatchMouseEvent", event("mouseMoved", x, y, 0)); //$NON-NLS-1$ //$NON-NLS-2$
		for (int count = 1; count <= clicks; count++) {
			browser.send("Input.dispatchMouseEvent", event("mousePressed", x, y, count)); //$NON-NLS-1$ //$NON-NLS-2$
			browser.send("Input.dispatchMouseEvent", event("mouseReleased", x, y, count)); //$NON-NLS-1$ //$NON-NLS-2$
		}
	}

	private static JsonObject event(String type, double x, double y, int clickCount) {
		JsonObject event = new JsonObject().put("type", type).put("x", Double.valueOf(x)).put("y", Double.valueOf(y)); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
		if (clickCount > 0) {
			// the button is held while pressed and no longer once released, as a page reading event.buttons expects
			event.put("button", "left").put("buttons", Integer.valueOf("mousePressed".equals(type) ? 1 : 0)) //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$
					.put("clickCount", Integer.valueOf(clickCount)); //$NON-NLS-1$
		}
		return event;
	}

	/** Presses and releases a key without text, such as Enter or Backspace. */
	static void press(WebBrowser browser, String key, int keyCode, String text) throws IOException {
		JsonObject down = new JsonObject().put("type", text == null ? "rawKeyDown" : "keyDown").put("key", key) //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$
				.put("code", key).put("windowsVirtualKeyCode", Integer.valueOf(keyCode)) //$NON-NLS-1$ //$NON-NLS-2$
				.put("nativeVirtualKeyCode", Integer.valueOf(keyCode)); //$NON-NLS-1$
		if (text != null) {
			down.put("text", text).put("unmodifiedText", text); //$NON-NLS-1$ //$NON-NLS-2$
		}
		browser.send("Input.dispatchKeyEvent", down); //$NON-NLS-1$
		browser.send("Input.dispatchKeyEvent", new JsonObject().put("type", "keyUp").put("key", key).put("code", key) //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$
				.put("windowsVirtualKeyCode", Integer.valueOf(keyCode)) //$NON-NLS-1$
				.put("nativeVirtualKeyCode", Integer.valueOf(keyCode))); //$NON-NLS-1$
	}

	/** Types text into the focused element as one input, the way an input method commits it. */
	static void insertText(WebBrowser browser, String text) throws IOException {
		browser.send("Input.insertText", new JsonObject().put("text", text)); //$NON-NLS-1$ //$NON-NLS-2$
	}

	/** A key as the DevTools protocol describes it: its key value, its physical code and its Windows key code. */
	record Key(String key, String code, int keyCode, String text) {
	}

	/** Modifier names and their bit in {@code Input.dispatchKeyEvent}'s modifiers: Alt 1, Control 2, Meta 4, Shift 8. */
	private static final Map<String, Integer> MODIFIER_BITS = Map.of("alt", 1, "option", 1, "control", 2, "ctrl", 2, //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$
			"meta", 4, "cmd", 4, "command", 4, "shift", 8); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$

	private static final Map<Integer, Key> MODIFIER_KEYS = Map.of(1, new Key("Alt", "AltLeft", 18, null), //$NON-NLS-1$ //$NON-NLS-2$
			2, new Key("Control", "ControlLeft", 17, null), 4, new Key("Meta", "MetaLeft", 91, null), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$
			8, new Key("Shift", "ShiftLeft", 16, null)); //$NON-NLS-1$ //$NON-NLS-2$

	private static final Map<String, Key> NAMED_KEYS = Map.ofEntries(Map.entry("enter", new Key("Enter", "Enter", 13, "\r")), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$
			Map.entry("return", new Key("Enter", "Enter", 13, "\r")), Map.entry("tab", new Key("Tab", "Tab", 9, null)), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$ //$NON-NLS-6$ //$NON-NLS-7$
			Map.entry("escape", new Key("Escape", "Escape", 27, null)), Map.entry("esc", new Key("Escape", "Escape", 27, null)), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$ //$NON-NLS-6$
			Map.entry("backspace", new Key("Backspace", "Backspace", 8, null)), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			Map.entry("delete", new Key("Delete", "Delete", 46, null)), Map.entry("insert", new Key("Insert", "Insert", 45, null)), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$ //$NON-NLS-6$
			Map.entry("space", new Key(" ", "Space", 32, " ")), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$
			Map.entry("arrowup", new Key("ArrowUp", "ArrowUp", 38, null)), Map.entry("up", new Key("ArrowUp", "ArrowUp", 38, null)), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$ //$NON-NLS-6$
			Map.entry("arrowdown", new Key("ArrowDown", "ArrowDown", 40, null)), Map.entry("down", new Key("ArrowDown", "ArrowDown", 40, null)), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$ //$NON-NLS-6$
			Map.entry("arrowleft", new Key("ArrowLeft", "ArrowLeft", 37, null)), Map.entry("left", new Key("ArrowLeft", "ArrowLeft", 37, null)), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$ //$NON-NLS-6$
			Map.entry("arrowright", new Key("ArrowRight", "ArrowRight", 39, null)), Map.entry("right", new Key("ArrowRight", "ArrowRight", 39, null)), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$ //$NON-NLS-6$
			Map.entry("home", new Key("Home", "Home", 36, null)), Map.entry("end", new Key("End", "End", 35, null)), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$ //$NON-NLS-6$
			Map.entry("pageup", new Key("PageUp", "PageUp", 33, null)), Map.entry("pagedown", new Key("PageDown", "PageDown", 34, null))); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$ //$NON-NLS-6$

	/** Punctuation on a US layout: the character, its code and its Windows key code. */
	private static final String PUNCTUATION = ",Comma,188 .Period,190 /Slash,191 ;Semicolon,186 'Quote,222 [BracketLeft,219 ]BracketRight,221 \\Backslash,220 -Minus,189 =Equal,187 `Backquote,192"; //$NON-NLS-1$

	/** A key combination such as {@code Control+Shift+P}, with the modifier bits it holds down. */
	record Chord(int modifiers, Key key) {
	}

	/**
	 * Reads {@code Control+Shift+P}: modifiers (Control, Shift, Alt, Meta, or Mod for Meta on a Mac and Control
	 * elsewhere) joined by + with one key, a named key such as Enter, F5 or ArrowDown, or one character.
	 *
	 * @throws IllegalArgumentException when a part is no key
	 */
	static Chord chord(String spelled, boolean mac) {
		List<String> parts = new ArrayList<>(List.of(spelled.split("\\+", -1))); //$NON-NLS-1$
		// "Control++" holds the plus key itself
		if (spelled.endsWith("++")) { //$NON-NLS-1$
			parts.subList(parts.size() - 2, parts.size()).clear();
			parts.add("+"); //$NON-NLS-1$
		}
		int modifiers = 0;
		for (String part : parts.subList(0, parts.size() - 1)) {
			String name = part.trim().toLowerCase(Locale.ROOT);
			Integer bit = "mod".equals(name) ? Integer.valueOf(mac ? 4 : 2) : MODIFIER_BITS.get(name); //$NON-NLS-1$
			if (bit == null) {
				throw new IllegalArgumentException("'" + part + "' in " + spelled + " is not a modifier; use Control, Shift, Alt, Meta or Mod."); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			}
			modifiers |= bit.intValue();
		}
		String last = parts.get(parts.size() - 1);
		String name = last.length() == 1 ? last : last.trim();
		Key key = key(name, (modifiers & 8) != 0);
		if (key == null) {
			throw new IllegalArgumentException("'" + last + "' in " + spelled //$NON-NLS-1$ //$NON-NLS-2$
					+ " is not a key; use one character or a name such as Enter, Escape, Tab, Backspace, Delete, Space, ArrowDown, Home, PageUp or F5."); //$NON-NLS-1$
		}
		return new Chord(modifiers, key);
	}

	private static Key key(String name, boolean shift) {
		if (name.isEmpty()) {
			return null;
		}
		Key named = NAMED_KEYS.get(name.toLowerCase(Locale.ROOT));
		if (named != null) {
			return named;
		}
		if (name.matches("(?i)f([1-9]|1[0-2])")) { //$NON-NLS-1$
			int number = Integer.parseInt(name.substring(1));
			String upper = "F" + number; //$NON-NLS-1$
			return new Key(upper, upper, 111 + number, null);
		}
		if (name.length() != 1) {
			return null;
		}
		char c = name.charAt(0);
		if (Character.isLetter(c) && c < 128) {
			char upper = Character.toUpperCase(c);
			String typed = String.valueOf(shift || Character.isUpperCase(c) ? upper : Character.toLowerCase(c));
			return new Key(typed, "Key" + upper, upper, typed); //$NON-NLS-1$
		}
		if (Character.isDigit(c) && c < 128) {
			return new Key(name, "Digit" + c, c, name); //$NON-NLS-1$
		}
		for (String entry : PUNCTUATION.split(" ")) { //$NON-NLS-1$
			if (entry.charAt(0) == c) {
				String[] fields = entry.substring(1).split(","); //$NON-NLS-1$
				return new Key(name, fields[0], Integer.parseInt(fields[1]), name);
			}
		}
		if (c == '+') {
			return new Key("+", "Equal", 187, "+"); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
		}
		return null;
	}

	/** Holds the chord's modifiers, presses and releases its key, and releases the modifiers again, as a person does. */
	static void press(WebBrowser browser, Chord chord) throws IOException {
		int held = 0;
		List<Integer> pressed = new ArrayList<>();
		for (int bit : new int[] { 2, 1, 4, 8 }) {
			if ((chord.modifiers() & bit) != 0) {
				held |= bit;
				pressed.add(0, Integer.valueOf(bit));
				browser.send("Input.dispatchKeyEvent", keyEvent("rawKeyDown", MODIFIER_KEYS.get(Integer.valueOf(bit)), held, null)); //$NON-NLS-1$ //$NON-NLS-2$
			}
		}
		Key key = chord.key();
		// a shortcut with Control, Alt or Meta types nothing; Shift alone still types its character
		String text = (held & 7) == 0 ? key.text() : null;
		browser.send("Input.dispatchKeyEvent", keyEvent(text == null ? "rawKeyDown" : "keyDown", key, held, text)); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
		browser.send("Input.dispatchKeyEvent", keyEvent("keyUp", key, held, null)); //$NON-NLS-1$ //$NON-NLS-2$
		for (Integer bit : pressed) {
			held &= ~bit.intValue();
			browser.send("Input.dispatchKeyEvent", keyEvent("keyUp", MODIFIER_KEYS.get(bit), held, null)); //$NON-NLS-1$ //$NON-NLS-2$
		}
	}

	private static JsonObject keyEvent(String type, Key key, int modifiers, String text) {
		JsonObject event = new JsonObject().put("type", type).put("key", key.key()).put("code", key.code()) //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				.put("windowsVirtualKeyCode", Integer.valueOf(key.keyCode())) //$NON-NLS-1$
				.put("nativeVirtualKeyCode", Integer.valueOf(key.keyCode())) //$NON-NLS-1$
				.put("modifiers", Integer.valueOf(modifiers)); //$NON-NLS-1$
		if (text != null) {
			event.put("text", text).put("unmodifiedText", text); //$NON-NLS-1$ //$NON-NLS-2$
		}
		return event;
	}
}
