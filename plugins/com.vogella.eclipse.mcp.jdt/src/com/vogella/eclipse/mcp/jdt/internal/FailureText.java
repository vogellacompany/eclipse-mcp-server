package com.vogella.eclipse.mcp.jdt.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Cuts the texts of a failed test to what a client needs to find the cause. */
public final class FailureText {

	private static final int MAX_TEXT = 500;

	/** Kept before the first difference of two long values. */
	private static final int CONTEXT = 100;

	private static final int MAX_FRAMES = 20;

	/** A frame, optionally with a class loader and module prefix, and the class it names. */
	private static final Pattern FRAME = Pattern.compile("^\\s+at (?:[^(]*/)?([\\w.$]+)\\.[\\w$<>]+\\(.*");

	private FailureText() {
	}

	/** The part of {@code value} around where it starts to differ from {@code other}, marked with its position. */
	public static String cut(String value, String other) {
		if (value == null || value.length() <= MAX_TEXT) {
			return value;
		}
		int same = 0;
		if (other != null) {
			while (same < Math.min(value.length(), other.length()) && value.charAt(same) == other.charAt(same)) {
				same++;
			}
		}
		int start = Math.max(0, Math.min(same - CONTEXT, value.length() - MAX_TEXT));
		return "%s... [characters %d to %d of %d]".formatted(value.substring(start, start + MAX_TEXT), start,
				start + MAX_TEXT, value.length());
	}

	/** The message of each exception and, below it, the frame that threw it and those in classes {@code own} accepts. */
	public static String trace(String trace, Predicate<String> own) {
		if (trace == null) {
			return null;
		}
		List<String> kept = new ArrayList<>();
		StringBuilder message = new StringBuilder();
		boolean first = true;
		int frames = 0;
		int omitted = 0;
		for (String line : trace.split("\\R")) {
			Matcher frame = FRAME.matcher(line);
			if (!frame.matches()) {
				if (line.matches("\\s+\\.\\.\\. \\d+ (more|common frames omitted)")) {
					continue;
				}
				message.append(message.isEmpty() ? "" : "\n").append(line);
				first = true;
				continue;
			}
			if (!message.isEmpty()) {
				kept.add(cut(message.toString(), null));
				message.setLength(0);
			}
			if (first || frames < MAX_FRAMES && own.test(frame.group(1))) {
				kept.add(line);
				frames++;
			} else {
				omitted++;
			}
			first = false;
		}
		if (!message.isEmpty()) {
			kept.add(cut(message.toString(), null));
		}
		if (omitted > 0) {
			kept.add("... %d other frames".formatted(omitted));
		}
		return String.join("\n", kept);
	}
}
