package com.vogella.eclipse.mcp.jdt.internal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IMember;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.ISourceRange;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.ITypeHierarchy;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.search.IJavaSearchConstants;
import org.eclipse.jdt.core.search.IJavaSearchScope;
import org.eclipse.jdt.core.search.SearchEngine;
import org.eclipse.jdt.core.search.SearchMatch;
import org.eclipse.jdt.core.search.SearchParticipant;
import org.eclipse.jdt.core.search.SearchPattern;
import org.eclipse.jdt.core.search.SearchRequestor;

import com.vogella.eclipse.mcp.core.McpToolException;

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
			"""; //$NON-NLS-1$

	private ChangedElements() {
	}

	/** The members the files and symbols name, keyed by handle so each appears once. */
	static List<IMember> resolve(List<String> files, List<String> symbols, String projectName, IProgressMonitor monitor)
			throws ToolInputException, McpToolException {
		Map<String, IMember> members = new LinkedHashMap<>();
		for (String file : files) {
			int colon = file.lastIndexOf(':');
			boolean ranged = colon > 0 && file.substring(colon + 1).matches("[0-9,\\- ]+"); //$NON-NLS-1$
			String path = ranged ? file.substring(0, colon) : file;
			ICompilationUnit unit = JavaModelSupport.compilationUnit(path, monitor);
			List<int[]> lines = ranged ? lines(file.substring(colon + 1)) : List.of();
			try {
				for (IMember member : membersOf(unit, lines)) {
					members.putIfAbsent(member.getHandleIdentifier(), member);
				}
			} catch (JavaModelException e) {
				throw new McpToolException("Could not read " + path, e); //$NON-NLS-1$
			}
		}
		for (String symbol : symbols) {
			Map<String, Object> arguments = new HashMap<>();
			arguments.put(Symbols.ARGUMENT, symbol);
			if (projectName != null) {
				arguments.put("project", projectName); //$NON-NLS-1$
			}
			Map<String, Object> expanded = Symbols.expand(arguments, true, monitor);
			IType type = JavaModelSupport.resolveType((String) expanded.get("typeName"), //$NON-NLS-1$
					JavaModelSupport.javaProjects(projectName), monitor);
			String memberName = (String) expanded.get("memberName"); //$NON-NLS-1$
			List<String> paramTypes = JavaModelSupport.paramTypes(expanded);
			if (memberName == null) {
				members.putIfAbsent(type.getHandleIdentifier(), type);
				continue;
			}
			for (IMember member : JavaModelSupport.findMembers(type, memberName)) {
				if (paramTypes == null || !(member instanceof IMethod method)
						|| JavaModelSupport.takesParameters(method, paramTypes)) {
					members.putIfAbsent(member.getHandleIdentifier(), member);
				}
			}
		}
		if (members.isEmpty()) {
			throw new ToolInputException("Give 'files' or 'symbols' that name at least one Java element."); //$NON-NLS-1$
		}
		return List.copyOf(members.values());
	}

	private static List<int[]> lines(String spec) throws ToolInputException {
		List<int[]> ranges = new ArrayList<>();
		for (String part : spec.split(",")) { //$NON-NLS-1$
			String[] bounds = part.strip().split("-"); //$NON-NLS-1$
			try {
				int start = Integer.parseInt(bounds[0].strip());
				int end = bounds.length > 1 ? Integer.parseInt(bounds[1].strip()) : start;
				ranges.add(new int[] { start, Math.max(start, end) });
			} catch (NumberFormatException e) {
				throw new ToolInputException("'%s' is no line range; write 12-30,41.".formatted(spec)); //$NON-NLS-1$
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
		ITypeHierarchy hierarchy = method.getDeclaringType().newSupertypeHierarchy(monitor);
		for (IType supertype : hierarchy.getAllSupertypes(method.getDeclaringType())) {
			IMethod[] found = supertype.findMethods(method);
			if (found != null) {
				result.addAll(List.of(found));
			}
		}
		return result;
	}

	/** The methods that override the method in subtypes. */
	static List<IMethod> overriders(IMethod method, IProgressMonitor monitor) throws JavaModelException {
		List<IMethod> result = new ArrayList<>();
		ITypeHierarchy hierarchy = method.getDeclaringType().newTypeHierarchy(monitor);
		for (IType subtype : hierarchy.getAllSubtypes(method.getDeclaringType())) {
			IMethod[] found = subtype.findMethods(method);
			if (found != null) {
				result.addAll(List.of(found));
			}
		}
		return result;
	}

	static IJavaSearchScope scope(String projectName) throws ToolInputException, McpToolException {
		if (projectName == null) {
			return SearchEngine.createWorkspaceScope();
		}
		List<IJavaProject> projects = JavaModelSupport.javaProjects(projectName);
		return SearchEngine.createJavaSearchScope(projects.toArray(IJavaElement[]::new), true);
	}

	/** References to any of the members, in source only. */
	static List<SearchMatch> references(List<? extends IMember> targets, IJavaSearchScope scope,
			IProgressMonitor monitor) throws McpToolException {
		SearchPattern combined = null;
		for (IMember target : targets) {
			SearchPattern pattern = SearchPattern.createPattern(target, IJavaSearchConstants.REFERENCES);
			if (pattern != null) {
				combined = combined == null ? pattern : SearchPattern.createOrPattern(combined, pattern);
			}
		}
		if (combined == null) {
			return List.of();
		}
		List<SearchMatch> matches = new ArrayList<>();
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
			throw new McpToolException("The JDT reference search failed", e); //$NON-NLS-1$
		}
		return matches;
	}

	/** The method, field or type a match lies in, the innermost member that contains it. */
	static IMember enclosing(SearchMatch match) {
		IJavaElement element = (IJavaElement) match.getElement();
		IJavaElement method = element.getAncestor(IJavaElement.METHOD);
		return method instanceof IMember member ? member : (IMember) element;
	}
}
