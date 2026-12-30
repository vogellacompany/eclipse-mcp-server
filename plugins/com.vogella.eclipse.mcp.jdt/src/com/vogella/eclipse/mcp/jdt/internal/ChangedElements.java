package com.vogella.eclipse.mcp.jdt.internal;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IMember;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.ISourceRange;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.ITypeHierarchy;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.search.IJavaSearchConstants;
import org.eclipse.jdt.core.search.IJavaSearchScope;
import org.eclipse.jdt.core.search.SearchEngine;
import org.eclipse.jdt.core.search.SearchMatch;
import org.eclipse.jdt.core.search.SearchParticipant;
import org.eclipse.jdt.core.search.SearchPattern;
import org.eclipse.jdt.core.search.SearchRequestor;
import org.eclipse.jdt.internal.corext.util.MethodOverrideTester;

import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * The Java elements a change touches, from changed files with optional line ranges and from symbols, and the
 * searches the change-impact tools run over them.
 */
final class ChangedElements {

	/** The schema properties both change-impact tools take. */
	static final String PROPERTIES = """
			"files":    {"type":"array","items":{"type":"string"},"description":"Changed Java files as workspace paths (/project/src/...), e.g. from git diff --name-only; append :12-30,41 to limit to lines."},
			"symbols":  {"type":"array","items":{"type":"string"},"description":"Changed elements, e.g. com.x.Foo#bar(String) or Foo/bar."},
			"project":  {"type":"string","description":"Resolves symbols and scopes the search; default workspace."},
			""";

	private ChangedElements() {
	}

	/**
	 * The members the files and symbols name, keyed by handle so each appears once. Files that do not exist, as a deleted
	 * one in a diff, go to {@code missing}, unless nothing else was named.
	 */
	static List<IMember> resolve(List<String> files, List<String> symbols, String projectName, JsonArray missing,
			IProgressMonitor monitor) throws ToolInputException, McpToolException {
		Map<String, IMember> members = new LinkedHashMap<>();
		for (String file : files) {
			int colon = file.lastIndexOf(':');
			boolean ranged = colon > 0 && file.substring(colon + 1).matches("[0-9,\\- ]+");
			String path = ranged ? file.substring(0, colon) : file;
			if (!path.endsWith(".java")) {
				continue;
			}
			ICompilationUnit unit;
			try {
				unit = JavaModelSupport.compilationUnit(path, monitor);
			} catch (ToolInputException e) {
				if (files.size() + symbols.size() == 1
						|| ResourcesPlugin.getWorkspace().getRoot().findMember(IPath.fromPortableString(path)) != null) {
					throw e;
				}
				missing.add(path);
				continue;
			}
			List<int[]> lines = ranged ? lines(file.substring(colon + 1)) : List.of();
			try {
				for (IMember member : membersOf(unit, lines)) {
					members.putIfAbsent(member.getHandleIdentifier(), member);
				}
			} catch (JavaModelException e) {
				throw new McpToolException("Could not read " + path, e);
			}
		}
		for (String symbol : symbols) {
			Map<String, Object> arguments = new HashMap<>();
			arguments.put(Symbols.ARGUMENT, symbol);
			if (projectName != null) {
				arguments.put("project", projectName);
			}
			Map<String, Object> expanded = Symbols.expand(arguments, true, monitor);
			IType type = JavaModelSupport.resolveType((String) expanded.get("typeName"),
					JavaModelSupport.javaProjects(projectName), monitor);
			String memberName = (String) expanded.get("memberName");
			List<String> paramTypes = JavaModelSupport.paramTypes(expanded);
			if (memberName == null) {
				members.putIfAbsent(type.getHandleIdentifier(), type);
				continue;
			}
			boolean matched = false;
			for (IMember member : JavaModelSupport.findMembers(type, memberName)) {
				if (paramTypes == null
						|| member instanceof IMethod method && JavaModelSupport.takesParameters(method, paramTypes)) {
					members.putIfAbsent(member.getHandleIdentifier(), member);
					matched = true;
				}
			}
			if (!matched) {
				throw new ToolInputException("'%s' selects no member of %s.".formatted(symbol,
						type.getFullyQualifiedName()));
			}
		}
		if (members.isEmpty()) {
			throw new ToolInputException("Give 'files' (Java sources) or 'symbols' that name at least one Java element.");
		}
		return List.copyOf(members.values());
	}

	private static List<int[]> lines(String spec) throws ToolInputException {
		List<int[]> ranges = new ArrayList<>();
		for (String part : spec.split(",")) {
			String[] bounds = part.strip().split("-");
			try {
				int start = Integer.parseInt(bounds[0].strip());
				int end = bounds.length > 1 ? Integer.parseInt(bounds[1].strip()) : start;
				ranges.add(new int[] { start, Math.max(start, end) });
			} catch (NumberFormatException e) {
				throw new ToolInputException("'%s' is no line range; write 12-30,41.".formatted(spec));
			}
		}
		return ranges;
	}

	/** Every method, field and initializer of the unit, or only the innermost ones the lines touch. */
	private static List<IMember> membersOf(ICompilationUnit unit, List<int[]> lines) throws JavaModelException {
		List<IMember> all = new ArrayList<>();
		for (IType type : unit.getAllTypes()) {
			for (IJavaElement child : type.getChildren()) {
				if (child instanceof IMember member && !(child instanceof IType)) {
					all.add(member);
				}
			}
		}
		if (lines.isEmpty()) {
			return all.isEmpty() ? List.of(unit.getAllTypes()) : all;
		}
		SourceText text = SourceText.of(unit.getSource());
		List<IMember> touched = new ArrayList<>();
		for (IMember member : all) {
			ISourceRange range = member.getSourceRange();
			int first = text.lineOf(range.getOffset());
			int last = text.lineOf(range.getOffset() + Math.max(0, range.getLength() - 1));
			if (lines.stream().anyMatch(r -> r[0] <= last && r[1] >= first)) {
				touched.add(member);
			}
		}
		if (touched.isEmpty()) {
			// a change between members, such as an import or a declaration line, touches the types
			for (IType type : unit.getAllTypes()) {
				touched.add(type);
			}
		}
		return touched;
	}

	/** The methods the method overrides or implements, since a call through them reaches it too. */
	static List<IMethod> overridden(IMethod method, IProgressMonitor monitor) throws JavaModelException {
		List<IMethod> result = new ArrayList<>();
		IType declaring = method.getDeclaringType();
		ITypeHierarchy hierarchy = declaring.newSupertypeHierarchy(monitor);
		MethodOverrideTester tester = new MethodOverrideTester(declaring, hierarchy);
		for (IType supertype : hierarchy.getAllSupertypes(declaring)) {
			IMethod found = tester.findOverriddenMethodInType(supertype, method);
			if (found != null) {
				result.add(found);
			}
		}
		return result;
	}

	/** The methods that override the method in subtypes. */
	static List<IMethod> overriders(IMethod method, IProgressMonitor monitor) throws JavaModelException {
		List<IMethod> result = new ArrayList<>();
		IType declaring = method.getDeclaringType();
		ITypeHierarchy hierarchy = declaring.newTypeHierarchy(monitor);
		for (IType subtype : hierarchy.getAllSubtypes(declaring)) {
			IMethod found = new MethodOverrideTester(subtype, hierarchy).findOverridingMethodInType(subtype, method);
			if (found != null) {
				result.add(found);
			}
		}
		return result;
	}

	static IJavaSearchScope scope(String projectName) throws ToolInputException, McpToolException {
		if (projectName == null) {
			return SearchEngine.createWorkspaceScope();
		}
		Set<IJavaProject> projects = new LinkedHashSet<>(JavaModelSupport.javaProjects(projectName));
		// a change reaches the projects that depend on its project, which the search scope would not include
		Deque<IProject> pending = new ArrayDeque<>();
		projects.forEach(project -> pending.add(project.getProject()));
		while (!pending.isEmpty()) {
			for (IProject referencing : pending.poll().getReferencingProjects()) {
				if (referencing.isOpen() && JavaCore.create(referencing) instanceof IJavaProject java
						&& java.exists() && projects.add(java)) {
					pending.add(referencing);
				}
			}
		}
		return SearchEngine.createJavaSearchScope(projects.toArray(IJavaElement[]::new), true);
	}

	/** References to any of the members, in source only. */
	static List<SearchMatch> references(List<? extends IMember> targets, IJavaSearchScope scope,
			IProgressMonitor monitor) throws McpToolException {
		List<SearchMatch> matches = new ArrayList<>();
		references(targets, scope, matches, monitor);
		return matches;
	}

	/** Adds the references as they are found, so a cancelled search leaves those it had. */
	static void references(List<? extends IMember> targets, IJavaSearchScope scope, List<SearchMatch> matches,
			IProgressMonitor monitor) throws McpToolException {
		SearchPattern combined = null;
		for (IMember target : targets) {
			SearchPattern pattern = SearchPattern.createPattern(target, IJavaSearchConstants.REFERENCES);
			if (pattern != null) {
				combined = combined == null ? pattern : SearchPattern.createOrPattern(combined, pattern);
			}
		}
		if (combined == null) {
			return;
		}
		try {
			new SearchEngine().search(combined, new SearchParticipant[] { SearchEngine.getDefaultSearchParticipant() },
					scope, new SearchRequestor() {
						@Override
						public void acceptSearchMatch(SearchMatch match) {
							if (match.getElement() instanceof IMember member && !member.isBinary()) {
								matches.add(match);
							}
						}
					}, monitor);
		} catch (org.eclipse.core.runtime.CoreException e) {
			throw new McpToolException("The JDT reference search failed", e);
		}
	}

	/** The method, field or type a match lies in, the innermost member that contains it. */
	static IMember enclosing(SearchMatch match) {
		IJavaElement element = (IJavaElement) match.getElement();
		IJavaElement method = element.getAncestor(IJavaElement.METHOD);
		return method instanceof IMember member ? member : (IMember) element;
	}

	/** Names the files that could not be looked at, since what used them is not part of the answer. */
	static void reportMissing(JsonObject result, JsonArray missing) {
		if (!missing.isEmpty()) {
			result.put("filesNotFound", missing).put("filesNotFoundNote",
					"These files are not in the workspace, as after a deletion, so what used them is not covered; eclipse_get_problems shows references that broke.");
		}
	}
}
