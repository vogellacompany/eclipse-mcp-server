package com.vogella.eclipse.mcp.jdt.internal;

import java.util.Collection;
import java.util.function.Consumer;

import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.IMember;
import org.eclipse.jdt.core.search.IJavaSearchScope;
import org.eclipse.jdt.core.search.SearchEngine;
import org.eclipse.jdt.core.search.SearchMatch;
import org.eclipse.jdt.core.search.SearchParticipant;
import org.eclipse.jdt.core.search.SearchPattern;
import org.eclipse.jdt.core.search.SearchRequestor;

/** Runs JDT searches. */
final class JavaSearch {

	private JavaSearch() {
	}

	/** One pattern for any of the members, or {@code null} when JDT has none for them; {@code limitTo} as in {@link SearchPattern}. */
	static SearchPattern pattern(Collection<? extends IMember> members, int limitTo) {
		SearchPattern combined = null;
		for (IMember member : members) {
			SearchPattern pattern = SearchPattern.createPattern(member, limitTo);
			if (pattern != null) {
				combined = combined == null ? pattern : SearchPattern.createOrPattern(combined, pattern);
			}
		}
		return combined;
	}

	/** Hands each match over as it is found; does nothing without a pattern. */
	static void run(SearchPattern pattern, IJavaSearchScope scope, Consumer<SearchMatch> found, IProgressMonitor monitor)
			throws CoreException {
		if (pattern == null) {
			return;
		}
		new SearchEngine().search(pattern, new SearchParticipant[] { SearchEngine.getDefaultSearchParticipant() }, scope,
				new SearchRequestor() {
					@Override
					public void acceptSearchMatch(SearchMatch match) {
						found.accept(match);
					}
				}, monitor);
	}
}
