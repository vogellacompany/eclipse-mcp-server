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

	/** Moves the pointer to the point. */
	static void move(WebBrowser browser, double x, double y) throws IOException {
		browser.send("Input.dispatchMouseEvent", event("mouseMoved", x, y, null, 0));
	}

	/** Presses and releases the button, left or right, {@code clicks} times at the point the pointer is at. */
	static void click(WebBrowser browser, double x, double y, String button, int clicks) throws IOException {
		for (int count = 1; count <= clicks; count++) {
			browser.send("Input.dispatchMouseEvent", event("mousePressed", x, y, button, count));
			browser.send("Input.dispatchMouseEvent", event("mouseReleased", x, y, button, count));
		}
	}

	private static JsonObject event(String type, double x, double y, String button, int clickCount) {
		JsonObject event = new JsonObject().put("type", type).put("x", Double.valueOf(x)).put("y", Double.valueOf(y));
		if (clickCount > 0) {
			// the button is held while pressed and no longer once released, as a page reading event.buttons expects
			int held = "right".equals(button) ? 2 : 1;
			event.put("button", button).put("buttons", Integer.valueOf("mousePressed".equals(type) ? held : 0))
					.put("clickCount", Integer.valueOf(clickCount));
		}
		return event;
	}

	/** Types text into the focused element as one input, the way an input method commits it. */
	static void insertText(WebBrowser browser, String text) throws IOException {
		// a shortcut that moved the focus had its key released elsewhere, and a terminal such as xterm.js ignores text
		// while it believes a key is down
		browser.send("Input.dispatchKeyEvent", keyEvent("keyUp", MODIFIER_KEYS.get(Integer.valueOf(8)), 0, null));
		browser.send("Input.insertText", new JsonObject().put("text", text));
	}

	/** A key as the DevTools protocol describes it: its key value, its physical code and its Windows key code. */
	record Key(String key, String code, int keyCode, String text) {
	}

	/** Modifier names and their bit in {@code Input.dispatchKeyEvent}'s modifiers: Alt 1, Control 2, Meta 4, Shift 8. */
	private static final Map<String, Integer> MODIFIER_BITS = Map.of("alt", 1, "option", 1, "control", 2, "ctrl", 2,
			"meta", 4, "cmd", 4, "command", 4, "shift", 8);

	private static final Map<Integer, Key> MODIFIER_KEYS = Map.of(1, new Key("Alt", "AltLeft", 18, null),
			2, new Key("Control", "ControlLeft", 17, null), 4, new Key("Meta", "MetaLeft", 91, null),
			8, new Key("Shift", "ShiftLeft", 16, null));

	private static final Map<String, Key> NAMED_KEYS = Map.ofEntries(Map.entry("enter", new Key("Enter", "Enter", 13, "\r")),
			Map.entry("return", new Key("Enter", "Enter", 13, "\r")), Map.entry("tab", new Key("Tab", "Tab", 9, null)),
			Map.entry("escape", new Key("Escape", "Escape", 27, null)), Map.entry("esc", new Key("Escape", "Escape", 27, null)),
			Map.entry("backspace", new Key("Backspace", "Backspace", 8, null)),
			Map.entry("delete", new Key("Delete", "Delete", 46, null)), Map.entry("insert", new Key("Insert", "Insert", 45, null)),
			Map.entry("space", new Key(" ", "Space", 32, " ")),
			Map.entry("arrowup", new Key("ArrowUp", "ArrowUp", 38, null)), Map.entry("up", new Key("ArrowUp", "ArrowUp", 38, null)),
			Map.entry("arrowdown", new Key("ArrowDown", "ArrowDown", 40, null)), Map.entry("down", new Key("ArrowDown", "ArrowDown", 40, null)),
			Map.entry("arrowleft", new Key("ArrowLeft", "ArrowLeft", 37, null)), Map.entry("left", new Key("ArrowLeft", "ArrowLeft", 37, null)),
			Map.entry("arrowright", new Key("ArrowRight", "ArrowRight", 39, null)), Map.entry("right", new Key("ArrowRight", "ArrowRight", 39, null)),
			Map.entry("home", new Key("Home", "Home", 36, null)), Map.entry("end", new Key("End", "End", 35, null)),
			Map.entry("pageup", new Key("PageUp", "PageUp", 33, null)), Map.entry("pagedown", new Key("PageDown", "PageDown", 34, null)));

	/** Punctuation on a US layout: the character, its code and its Windows key code. */
	private static final String PUNCTUATION = ",Comma,188 .Period,190 /Slash,191 ;Semicolon,186 'Quote,222 [BracketLeft,219 ]BracketRight,221 \\Backslash,220 -Minus,189 =Equal,187 `Backquote,192";

	/** What Command does with a letter in a text field on a Mac, where Chromium leaves that to the key event's sender. */
	private static final Map<String, String> MAC_COMMANDS = Map.of("a", "selectAll", "c", "copy", "x", "cut", "v", "paste",
			"z", "undo");

	/**
	 * A key combination such as {@code Control+Shift+P}, with the modifier bits it holds down and the editing command it
	 * stands for, or {@code null}.
	 */
	record Chord(int modifiers, Key key, String command) {
	}

	/**
	 * Reads {@code Control+Shift+P}: modifiers (Control, Shift, Alt, Meta, or Mod for Meta on a Mac and Control
	 * elsewhere) joined by + with one key, a named key such as Enter, F5 or ArrowDown, or one character.
	 *
	 * @throws IllegalArgumentException when a part is no key
	 */
	static Chord chord(String spelled, boolean mac) {
		List<String> parts = new ArrayList<>(List.of(spelled.split("\\+", -1)));
		// "Control++" holds the plus key itself
		if (spelled.endsWith("++")) {
			parts.subList(parts.size() - 2, parts.size()).clear();
			parts.add("+");
		}
		int modifiers = 0;
		for (String part : parts.subList(0, parts.size() - 1)) {
			String name = part.trim().toLowerCase(Locale.ROOT);
			Integer bit = "mod".equals(name) ? Integer.valueOf(mac ? 4 : 2) : MODIFIER_BITS.get(name);
			if (bit == null) {
				throw new IllegalArgumentException("'" + part + "' in " + spelled + " is not a modifier; use Control, Shift, Alt, Meta or Mod.");
			}
			modifiers |= bit.intValue();
		}
		String last = parts.get(parts.size() - 1);
		String name = last.length() == 1 ? last : last.trim();
		Key key = key(name, (modifiers & 8) != 0);
		if (key == null) {
			throw new IllegalArgumentException("'" + last + "' in " + spelled
					+ " is not a key; use one character or a name such as Enter, Escape, Tab, Backspace, Delete, Space, ArrowDown, Home, PageUp or F5.");
		}
		return new Chord(modifiers, key, mac ? macCommand(modifiers, name.toLowerCase(Locale.ROOT)) : null);
	}

	private static String macCommand(int modifiers, String letter) {
		if (modifiers == (4 | 8) && "z".equals(letter)) {
			return "redo";
		}
		return modifiers == 4 ? MAC_COMMANDS.get(letter) : null;
	}

	private static Key key(String name, boolean shift) {
		if (name.isEmpty()) {
			return null;
		}
		Key named = NAMED_KEYS.get(name.toLowerCase(Locale.ROOT));
		if (named != null) {
			return named;
		}
		if (name.matches("(?i)f([1-9]|1[0-2])")) {
			int number = Integer.parseInt(name.substring(1));
			String upper = "F" + number;
			return new Key(upper, upper, 111 + number, null);
		}
		if (name.length() != 1) {
			return null;
		}
		char c = name.charAt(0);
		if (Character.isLetter(c) && c < 128) {
			char upper = Character.toUpperCase(c);
			String typed = String.valueOf(shift || Character.isUpperCase(c) ? upper : Character.toLowerCase(c));
			return new Key(typed, "Key" + upper, upper, typed);
		}
		if (Character.isDigit(c) && c < 128) {
			return new Key(name, "Digit" + c, c, name);
		}
		for (String entry : PUNCTUATION.split(" ")) {
			if (entry.charAt(0) == c) {
				String[] fields = entry.substring(1).split(",");
				return new Key(name, fields[0], Integer.parseInt(fields[1]), name);
			}
		}
		if (c == '+') {
			return new Key("+", "Equal", 187, "+");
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
				browser.send("Input.dispatchKeyEvent", keyEvent("rawKeyDown", MODIFIER_KEYS.get(Integer.valueOf(bit)), held, null));
			}
		}
		Key key = chord.key();
		// a shortcut with Control, Alt or Meta types nothing; Shift alone still types its character
		String text = (held & 7) == 0 ? key.text() : null;
		JsonObject down = keyEvent(text == null ? "rawKeyDown" : "keyDown", key, held, text);
		if (chord.command() != null) {
			down.put("commands", List.of(chord.command()));
		}
		browser.send("Input.dispatchKeyEvent", down);
		browser.send("Input.dispatchKeyEvent", keyEvent("keyUp", key, held, null));
		for (Integer bit : pressed) {
			held &= ~bit.intValue();
			browser.send("Input.dispatchKeyEvent", keyEvent("keyUp", MODIFIER_KEYS.get(bit), held, null));
		}
	}

	private static JsonObject keyEvent(String type, Key key, int modifiers, String text) {
		JsonObject event = new JsonObject().put("type", type).put("key", key.key()).put("code", key.code())
				.put("windowsVirtualKeyCode", Integer.valueOf(key.keyCode()))
				.put("nativeVirtualKeyCode", Integer.valueOf(key.keyCode()))
				.put("modifiers", Integer.valueOf(modifiers));
		if (text != null) {
			event.put("text", text).put("unmodifiedText", text);
		}
		return event;
	}
}
