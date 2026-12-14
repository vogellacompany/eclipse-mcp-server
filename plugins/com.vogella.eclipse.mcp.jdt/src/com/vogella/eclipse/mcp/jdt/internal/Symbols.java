package com.vogella.eclipse.mcp.jdt.internal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.search.IJavaSearchConstants;
import org.eclipse.jdt.core.search.SearchEngine;
import org.eclipse.jdt.core.search.SearchPattern;
import org.eclipse.jdt.core.search.TypeNameMatch;
import org.eclipse.jdt.core.search.TypeNameMatchRequestor;

import com.vogella.eclipse.mcp.core.McpToolException;

/**
 * Turns the {@code symbol} argument, such as {@code com.example.Foo#bar(String)} or {@code Foo/bar}, into the
 * {@code typeName}, {@code memberName} and {@code paramTypes} the Java tools take.
 */
final class Symbols {

	static final String ARGUMENT = "symbol"; //$NON-NLS-1$

	private static final int MAX_CANDIDATES = 10;

	private Symbols() {
	}

	/** A parsed symbol; {@code paramTypes} is {@code null} when no parentheses were given. */
	record Parsed(String type, String member, List<String> paramTypes) {
	}

	/** The arguments with {@code symbol} replaced by what it resolves to; unchanged without one. */
	static Map<String, Object> expand(Map<String, Object> arguments, boolean takesMember, IProgressMonitor monitor)
			throws ToolInputException, McpToolException {
		if (!(arguments.get(ARGUMENT) instanceof String symbol) || symbol.isBlank()) {
			return arguments;
		}
		for (String spelled : List.of("typeName", "memberName", "paramTypes", "typeNames", "queries")) { //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$
			if (arguments.get(spelled) != null) {
				throw new ToolInputException("Give either 'symbol' or '%s', not both.".formatted(spelled)); //$NON-NLS-1$
			}
		}
		Parsed parsed = parse(symbol);
		if (!takesMember && parsed.member() != null) {
			throw new ToolInputException("This tool takes a type, so '%s' names a member it cannot use.".formatted(symbol)); //$NON-NLS-1$
		}
		Object project = arguments.get("project"); //$NON-NLS-1$
		String projectName = project instanceof String name ? name : null;
		String typeName = resolveType(parsed.type(), projectName, monitor);
		if (typeName == null) {
			// the index may predate an edit made outside the IDE
			JavaModelSupport.refresh(projectName, monitor);
			typeName = resolveType(parsed.type(), projectName, monitor);
		}
		if (typeName == null) {
			throw new ToolInputException("No type named '%s'%s.".formatted(parsed.type(), //$NON-NLS-1$
					projectName == null ? " in the workspace" : " visible from project '%s'".formatted(projectName))); //$NON-NLS-1$ //$NON-NLS-2$
		}
		Map<String, Object> expanded = new HashMap<>(arguments);
		expanded.remove(ARGUMENT);
		expanded.put("typeName", typeName); //$NON-NLS-1$
		if (parsed.member() != null) {
			expanded.put("memberName", parsed.member()); //$NON-NLS-1$
		}
		if (parsed.paramTypes() != null) {
			expanded.put("paramTypes", parsed.paramTypes()); //$NON-NLS-1$
		}
		return expanded;
	}

	static Parsed parse(String symbol) throws ToolInputException {
		String text = symbol.strip();
		List<String> paramTypes = null;
		int open = text.indexOf('(');
		if (open >= 0) {
			if (!text.endsWith(")")) { //$NON-NLS-1$
				throw new ToolInputException("'%s' opens a parameter list it does not close.".formatted(symbol)); //$NON-NLS-1$
			}
			String inside = text.substring(open + 1, text.length() - 1).strip();
			paramTypes = inside.isEmpty() ? List.of() : splitParameters(inside);
			text = text.substring(0, open).strip();
		}
		int separator = -1;
		int width = 1;
		for (String candidate : List.of("::", "#", "/")) { //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			int at = text.lastIndexOf(candidate);
			if (at > separator) {
				separator = at;
				width = candidate.length();
			}
		}
		if (separator < 0 && paramTypes != null) {
			// Foo.bar(int): with parentheses the last dot ends the type
			separator = text.lastIndexOf('.');
			width = 1;
		}
		String type = separator < 0 ? text : text.substring(0, separator).strip();
		String member = separator < 0 ? null : text.substring(separator + width).strip();
		if (type.isEmpty() || (member != null && member.isEmpty())) {
			throw new ToolInputException(
					"'%s' is no symbol: give a type, optionally followed by #member, /member or ::member and (parameter types).".formatted(symbol)); //$NON-NLS-1$
		}
		if (member == null && paramTypes != null) {
			throw new ToolInputException("'%s' has parameter types but no member.".formatted(symbol)); //$NON-NLS-1$
		}
		return new Parsed(type, member, paramTypes);
	}

	/** Splits at top-level commas, so {@code Map<String, Integer>} stays one parameter. */
	private static List<String> splitParameters(String inside) {
		List<String> parts = new ArrayList<>();
		int depth = 0;
		int start = 0;
		for (int i = 0; i < inside.length(); i++) {
			char c = inside.charAt(i);
			if (c == '<') {
				depth++;
			} else if (c == '>') {
				depth--;
			} else if (c == ',' && depth == 0) {
				parts.add(inside.substring(start, i).strip());
				start = i + 1;
			}
		}
		parts.add(inside.substring(start).strip());
		return parts;
	}

	/**
	 * The one type the name means: a match of name and container first, then of the simple name, then of the
	 * simple name in any case, source before binary; several in the best tier are refused with the candidates.
	 * A qualified name that matches no container is refused with the types of that simple name, since renaming or
	 * deleting {@code com.old.Foo} must not land on {@code com.new.Foo}. Returns {@code null} when nothing matches.
	 */
	private static String resolveType(String name, String projectName, IProgressMonitor monitor)
			throws ToolInputException, McpToolException {
		String dotted = name.replace('$', '.');
		String simple = dotted.substring(dotted.lastIndexOf('.') + 1);
		List<TypeNameMatch> matches = search(simple, projectName, monitor);
		List<Set<String>> tiers = List.of(new LinkedHashSet<>(), new LinkedHashSet<>(), new LinkedHashSet<>());
		List<Set<String>> sourceTiers = List.of(new LinkedHashSet<>(), new LinkedHashSet<>(), new LinkedHashSet<>());
		boolean qualified = dotted.contains("."); //$NON-NLS-1$
		for (TypeNameMatch match : matches) {
			String fullName = match.getFullyQualifiedName().replace('$', '.');
			int tier;
			if (qualified && (fullName.equals(dotted) || fullName.endsWith("." + dotted))) { //$NON-NLS-1$
				tier = 0;
			} else if (match.getSimpleTypeName().equals(simple)) {
				tier = 1;
			} else if (match.getSimpleTypeName().equalsIgnoreCase(simple)) {
				tier = 2;
			} else {
				continue;
			}
			tiers.get(tier).add(fullName);
			if (!match.getType().isBinary()) {
				sourceTiers.get(tier).add(fullName);
			}
		}
		if (qualified && tiers.get(0).isEmpty() && !tiers.get(1).isEmpty()) {
			throw new ToolInputException("No type named '%s'; types called '%s': %s.".formatted(name, simple, //$NON-NLS-1$
					String.join(", ", tiers.get(1).stream().sorted().limit(MAX_CANDIDATES).toList()))); //$NON-NLS-1$
		}
		for (int tier = 0; tier < tiers.size(); tier++) {
			Set<String> found = sourceTiers.get(tier).isEmpty() ? tiers.get(tier) : sourceTiers.get(tier);
			if (found.size() == 1) {
				return found.iterator().next();
			}
			if (found.size() > 1) {
				List<String> candidates = found.stream().sorted().limit(MAX_CANDIDATES).toList();
				throw new ToolInputException("'%s' is ambiguous%s: %s. Give one of them as symbol or typeName." //$NON-NLS-1$
						.formatted(name, found.size() > MAX_CANDIDATES ? " (%d types)".formatted(found.size()) : "", //$NON-NLS-1$ //$NON-NLS-2$
								String.join(", ", candidates))); //$NON-NLS-1$
			}
		}
		return null;
	}

	private static List<TypeNameMatch> search(String simple, String projectName, IProgressMonitor monitor)
			throws ToolInputException, McpToolException {
		List<IJavaProject> projects = JavaModelSupport.javaProjects(projectName);
		List<TypeNameMatch> matches = new ArrayList<>();
		try {
			new SearchEngine().searchAllTypeNames(null, SearchPattern.R_EXACT_MATCH, simple.toCharArray(),
					SearchPattern.R_EXACT_MATCH, IJavaSearchConstants.TYPE,
					SearchEngine.createJavaSearchScope(projects.toArray(IJavaElement[]::new)),
					new TypeNameMatchRequestor() {
						@Override
						public void acceptTypeNameMatch(TypeNameMatch match) {
							matches.add(match);
						}
					}, IJavaSearchConstants.WAIT_UNTIL_READY_TO_SEARCH, monitor);
		} catch (JavaModelException e) {
			throw new McpToolException("Could not search the type names of the workspace", e); //$NON-NLS-1$
		}
		return matches;
	}
}
