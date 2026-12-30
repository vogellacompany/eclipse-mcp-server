package com.vogella.eclipse.mcp.ui.internal;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/** Finds registered things, such as views or commands, by what a client calls them. */
final class NameMatch {

	private NameMatch() {
	}

	/**
	 * By exact id, then exact label, then a part of either, stopping at the first step that finds anything, since an
	 * exact id can also be a part of other ids. The label may be {@code null}.
	 */
	static <T> List<T> find(Collection<T> all, String wanted, Function<T, String> id, Function<T, String> label) {
		List<T> byId = all.stream().filter(each -> wanted.equals(id.apply(each))).limit(1).toList();
		if (!byId.isEmpty()) {
			return byId;
		}
		List<T> byLabel = all.stream().filter(each -> wanted.equalsIgnoreCase(label.apply(each))).toList();
		if (!byLabel.isEmpty()) {
			return byLabel;
		}
		String part = wanted.toLowerCase(Locale.ROOT);
		return all.stream().filter(each -> contains(id.apply(each), part) || contains(label.apply(each), part)).toList();
	}

	private static boolean contains(String text, String part) {
		return text != null && text.toLowerCase(Locale.ROOT).contains(part);
	}
}
