package com.vogella.eclipse.mcp.server.internal;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Which tools a server restricted to some tool sets publishes, and what its instructions may still say. */
public final class ToolSelection {

	private static final Pattern SENTENCE_END = Pattern.compile("(?<=[.!?]) +"); //$NON-NLS-1$

	private ToolSelection() {
	}

	/** Whether a tool in {@code toolSets} is published; no enabled sets means no restriction. */
	public static boolean publishes(Collection<String> enabled, Collection<String> toolSets) {
		return enabled.isEmpty() || toolSets.isEmpty() || !Collections.disjoint(enabled, toolSets);
	}

	/** The text without the sentences that name one of the {@code hidden} tools. */
	public static String withoutSentencesNaming(String text, Collection<String> hidden) {
		if (hidden.isEmpty()) {
			return text;
		}
		return text.lines().map(line -> {
			String kept = Arrays.stream(SENTENCE_END.split(line))
					.filter(sentence -> Collections.disjoint(ToolReferences.named(sentence), hidden))
					.collect(Collectors.joining(" ")); //$NON-NLS-1$
			return kept.isBlank() && !line.isBlank() ? null : kept;
		}).filter(line -> line != null).collect(Collectors.joining("\n")) //$NON-NLS-1$
				.replaceAll("\n{3,}", "\n\n").strip(); //$NON-NLS-1$ //$NON-NLS-2$
	}
}
