package com.vogella.eclipse.mcp.jdt.internal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.runtime.OperationCanceledException;
import org.eclipse.jdt.core.Flags;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IMember;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.search.IJavaSearchConstants;
import org.eclipse.jdt.core.search.IJavaSearchScope;
import org.eclipse.jdt.core.search.SearchEngine;
import org.eclipse.jdt.core.search.SearchMatch;
import org.eclipse.jdt.core.search.SearchParticipant;
import org.eclipse.jdt.core.search.SearchPattern;
import org.eclipse.jdt.core.search.SearchRequestor;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.Deadline;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Keeps the declarations no workspace source refers to, and stops before the call timeout at a position the next
 * call can continue from.
 */
final class Unreferenced {

	private Deadline deadline = Deadline.inMillis(CallBudget.leftMillis());

	private final List<IJavaProject> javaProjects = new ArrayList<>();

	private final IJavaSearchScope scope;

	private final List<String> closedProjects = new ArrayList<>();

	private final int offset;

	private final int maxResults;

	private final boolean severalKinds;

	private final Map<String, JsonArray> byFile = new LinkedHashMap<>();

	private final IProgressMonitor monitor;

	private int position;

	private int found;

	private int calledByFrameworks;

	private boolean stopped;

	/** @param offset how many candidates earlier calls examined */
	Unreferenced(int offset, int maxResults, boolean severalKinds, IProgressMonitor monitor) {
		this.offset = offset;
		this.maxResults = maxResults;
		this.severalKinds = severalKinds;
		this.monitor = monitor;
		List<IJavaElement> projects = new ArrayList<>();
		for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
			if (!project.isOpen()) {
				closedProjects.add(project.getName());
				continue;
			}
			IJavaProject javaProject = JavaCore.create(project);
			if (javaProject != null && javaProject.exists()) {
				projects.add(javaProject);
				javaProjects.add(javaProject);
			}
		}
		scope = SearchEngine.createJavaSearchScope(projects.toArray(IJavaElement[]::new), IJavaSearchScope.SOURCES);
	}

	/**
	 * Whether to report the candidate; false for every one after the call has stopped.
	 *
	 * @param inRegistry whether a plugin.xml, e4xmi or similar file names it
	 */
	boolean accepts(IMember member, boolean inRegistry) throws CoreException {
		if (stopped) {
			return false;
		}
		if (position < offset) {
			position++;
			return false;
		}
		if (position == offset) {
			// at least a moment, or a call that got here late would answer the offset it was given
			deadline = Deadline.inMillis(Math.max(1000, CallBudget.leftMillis()));
		}
		if (found >= maxResults || deadline.passed() || monitor.isCanceled()) {
			stopped = true;
			return false;
		}
		boolean referenced;
		try {
			referenced = calledFromOutside(member) || isReferenced(member);
		} catch (OperationCanceledException e) {
			stopped = true;
			return false;
		}
		position++;
		if (referenced) {
			return false;
		}
		if (inRegistry || !InjectionAnnotations.on(member).isEmpty()) {
			calledByFrameworks++;
			return false;
		}
		found++;
		return true;
	}

	/** Adds the entry under its file, without what the file or the request already says. */
	void report(IMember member, JsonObject entry) {
		String name = String.valueOf(entry.get("name"));
		String packageName = member.getTypeRoot().getParent().getElementName();
		entry.put("name", packageName.isEmpty() ? name : name.substring(packageName.length() + 1));
		String file = String.valueOf(entry.remove("file"));
		if (Boolean.TRUE.equals(entry.get("searchIsAuthoritative"))) {
			entry.remove("searchIsAuthoritative");
		}
		if (!severalKinds) {
			entry.remove("kind");
		}
		byFile.computeIfAbsent(file, key -> new JsonArray()).add(entry);
	}

	/** The reported declarations, one object per file. */
	JsonArray files() {
		JsonArray files = new JsonArray();
		byFile.forEach((file, entries) -> files.add(new JsonObject().put("file", file).put("declarations", entries)));
		return files;
	}

	/** Whether the call ended early, so that no later candidate is examined. */
	boolean hasStopped() {
		return stopped;
	}

	/** Whether an earlier answer already carried what does not change between pages. */
	boolean continues() {
		return offset > 0;
	}

	/** Where the next call continues, or -1 when every candidate was examined. */
	int nextOffset() {
		return stopped ? position : -1;
	}

	/** How many unreferenced declarations this call left out because a framework reaches them. */
	int calledByFrameworks() {
		return calledByFrameworks;
	}

	/** The projects whose sources were not searched. */
	List<String> closedProjects() {
		return closedProjects;
	}

	/** Members the runtime or a supertype's callers reach without naming them. */
	private boolean calledFromOutside(IMember member) throws JavaModelException {
		if (!(member instanceof IMethod method)) {
			return "serialVersionUID".equals(member.getElementName());
		}
		if (method.isConstructor()) {
			// a private one without parameters only keeps a utility class from being instantiated
			return Flags.isPrivate(method.getFlags()) && method.getNumberOfParameters() == 0;
		}
		if (method.isMainMethod() || method.getAnnotation("Override").exists()) {
			return true;
		}
		return !Flags.isPrivate(method.getFlags()) && !Flags.isStatic(method.getFlags())
				&& !ChangedElements.overridden(method, stopAtDeadline(new boolean[1])).isEmpty();
	}

	private boolean isReferenced(IMember member) throws CoreException {
		SearchPattern pattern = null;
		// a search bound to one copy of a type declared in several projects misses the callers of the others
		Set<IMember> copies = copies(member);
		for (IMember copy : copies) {
			SearchPattern one = SearchPattern.createPattern(copy, IJavaSearchConstants.REFERENCES);
			if (one == null) {
				return true;
			}
			pattern = pattern == null ? one : SearchPattern.createOrPattern(pattern, one);
		}
		boolean[] hit = new boolean[1];
		try {
			new SearchEngine().search(pattern, new SearchParticipant[] { SearchEngine.getDefaultSearchParticipant() },
					scope, new SearchRequestor() {
						@Override
						public void acceptSearchMatch(SearchMatch match) {
							// an import counts too, since deleting what it names breaks it
							hit[0] |= !match.isInsideDocComment() && match.getElement() instanceof IJavaElement from
									&& copies.stream().noneMatch(copy -> isInside(from, copy));
						}
					}, stopAtDeadline(hit));
		} catch (OperationCanceledException e) {
			// one reference settles it, so the search is cancelled at the first
			if (!hit[0]) {
				throw e;
			}
		}
		return hit[0];
	}

	/** The member and its counterparts in other source copies of its type. */
	private Set<IMember> copies(IMember member) throws JavaModelException {
		Set<IMember> copies = new LinkedHashSet<>(List.of(member));
		IType type = member instanceof IType self ? self : member.getDeclaringType();
		for (IJavaProject project : javaProjects) {
			IType copy = project.findType(type.getFullyQualifiedName('.'));
			if (copy == null || copy.isBinary() || copy.equals(type)) {
				continue;
			}
			if (member instanceof IType) {
				copies.add(copy);
			} else if (member instanceof IMethod method) {
				IMethod[] same = copy.findMethods(method);
				if (same != null) {
					copies.addAll(List.of(same));
				}
			} else if (copy.getField(member.getElementName()).exists()) {
				copies.add(copy.getField(member.getElementName()));
			}
		}
		return copies;
	}

	private static boolean isInside(IJavaElement element, IMember member) {
		for (IJavaElement current = element; current != null; current = current.getParent()) {
			if (current.equals(member)) {
				return true;
			}
		}
		return false;
	}

	private IProgressMonitor stopAtDeadline(boolean[] hit) {
		return new NullProgressMonitor() {
			@Override
			public boolean isCanceled() {
				return hit[0] || deadline.passed() || monitor.isCanceled();
			}
		};
	}
}
