package com.vogella.eclipse.mcp.jdt.internal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IMember;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.search.IJavaSearchConstants;
import org.eclipse.jdt.core.search.IJavaSearchScope;
import org.eclipse.jdt.core.search.SearchEngine;
import org.eclipse.jdt.core.search.SearchMatch;
import org.eclipse.jdt.core.search.SearchParticipant;
import org.eclipse.jdt.core.search.SearchPattern;
import org.eclipse.jdt.core.search.SearchRequestor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Walks the callers or callees of a method, so that reachability can be judged rather than
 * only whether something is referenced at all, and what a method depends on without reading it.
 */
public final class GetCallHierarchyTool implements IMcpTool {

	private static final Set<String> DIRECTIONS = Set.of("callers", "callees", "both");

	@Override
	public String getName() {
		return "eclipse_get_call_hierarchy";
	}

	@Override
	public String getDescription() {
		return "Returns callers or callees of a Java method to a given depth, resolved by JDT. Callees name the declared target, not runtime implementations.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "typeName":   {"type":"string","description":"Fully qualified declaring type."},
				    "symbol":         {"type":"string","description":"Instead of typeName, memberName and paramTypes: Foo, com.x.Foo#bar(String), Foo/bar or Foo::bar; an ambiguous name answers candidates."},
				    "memberName": {"type":"string","description":"Method name."},
				    "methodName": {"type":"string","description":"Deprecated alias for memberName."},
				    "project":    {"type":"string","description":"Resolves and scopes; default workspace."},
				    "direction":  {"type":"string","enum":["callers","callees","both"],"default":"callers"},
				    "paramTypes": {"type":"array","items":{"type":"string"},"description":"Selects one overload; default all."},
				    "includeJdk": {"type":"boolean","default":false,"description":"Callees only: include JDK calls."},
				    "depth":      {"type":"integer","default":2,"minimum":1,"maximum":5},
				    "maxResults": {"type":"integer","default":200,"minimum":1,"maximum":2000,"description":"Max nodes in total."},
				    """ + JavaModelSupport.REFRESH_PROPERTY + """
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		try {
			arguments = Symbols.expand(arguments, true, monitor);
		} catch (ToolInputException e) {
			return McpToolResult.error(e.getMessage());
		}
		ToolArguments args = ToolArguments.of(arguments);
		String typeName = args.getString("typeName");
		// memberName matches eclipse_find_references; methodName stays accepted
		String methodName = args.getString("memberName", args.getString("methodName"));
		if (typeName == null || methodName == null) {
			return McpToolResult.error("The arguments 'typeName' and 'memberName' are both required.");
		}
		String direction = args.getString("direction", "callers");
		if (!DIRECTIONS.contains(direction)) {
			return McpToolResult
					.error("Unknown direction '%s', expected one of callers, callees, both.".formatted(direction));
		}
		List<String> paramTypes;
		try {
			paramTypes = JavaModelSupport.paramTypes(arguments);
		} catch (ToolInputException e) {
			return McpToolResult.error(e.getMessage());
		}
		int depth = args.getInt("depth", 2, 1, 5);
		int maxResults = args.getInt("maxResults", 200, 1, 2000);

		List<IJavaProject> projects;
		IType type;
		List<IMember> methods;
		JavaModelSupport.Refreshed refreshed;
		try {
			projects = JavaModelSupport.javaProjects(args.getString("project"));
			if (projects.isEmpty()) {
				return McpToolResult.error("The workspace contains no open Java project.");
			}
			refreshed = JavaModelSupport.refreshUnlessSkipped(args, args.getString("project"), monitor);
			type = JavaModelSupport.findType(typeName, projects, monitor);
			methods = JavaModelSupport.findMembers(type, methodName).stream().filter(IMethod.class::isInstance)
					.filter(m -> paramTypes == null || JavaModelSupport.takesParameters((IMethod) m, paramTypes))
					.toList();
		} catch (ToolInputException e) {
			return McpToolResult.error(e.getMessage());
		}
		if (methods.isEmpty()) {
			return McpToolResult.error((paramTypes == null ? "'%s' has no method named '%s'."
					: "'%s' has no overload of '%s' taking the given paramTypes.").formatted(typeName, methodName));
		}

		IJavaSearchScope scope = args.getString("project") == null ? SearchEngine.createWorkspaceScope()
				: SearchEngine.createJavaSearchScope(new IJavaElement[] { projects.get(0) }, true);
		Counter counter = new Counter(maxResults);
		JsonObject result = new JsonObject().put("resolved", type.getFullyQualifiedName() + '#'
				+ (methods.size() == 1 ? JavaModelSupport.signatureOf(methods.get(0)) : methodName))
				.put("direction", direction)
				.put("depth", depth);
		if (!"callees".equals(direction)) {
			result.put("callers", callersOf(methods, scope, depth, counter, monitor));
		}
		if (!"callers".equals(direction)) {
			Callees callees = new Callees(args.getBoolean("includeJdk", false), counter, monitor);
			result.put("callees", callees.of(methods, depth));
			result.put("jdkCallsHidden", callees.jdkCallsHidden());
			if (!callees.withoutBody().isEmpty()) {
				result.put("withoutBody", callees.withoutBody());
			}
		}
		result.put("total", counter.used())
				.put("truncated", counter.exhausted());
		return McpToolResult.of(refreshed.report(result).toString());
	}

	/** Bounds the whole tree rather than each level, so a wide first level cannot explode. */
	static final class Counter {
		private final int max;
		private int used;
		private boolean truncated;

		Counter(int max) {
			this.max = max;
		}

		boolean take() {
			if (used >= max) {
				truncated = true;
				return false;
			}
			used++;
			return true;
		}

		int used() {
			return used;
		}

		boolean exhausted() {
			return truncated;
		}
	}

	/** A caller whose own callers are still to be found. */
	private record Pending(List<IMember> targets, JsonObject node) {
	}

	/**
	 * The callers, level by level, so that a member listed once appears where it is nearest to the target and a
	 * direct caller is never missing because it also calls deeper in the tree.
	 */
	private JsonArray callersOf(List<IMember> targets, IJavaSearchScope scope, int depth, Counter counter,
			IProgressMonitor monitor) throws McpToolException {
		JsonArray direct = new JsonArray();
		Set<String> seen = new HashSet<>();
		Map<String, SourceText> texts = new HashMap<>();
		List<Pending> level = List.of(new Pending(targets, null));
		for (int current = 0; current < depth && !level.isEmpty(); current++) {
			List<Pending> next = new ArrayList<>();
			for (Pending pending : level) {
				JsonArray nodes = pending.node() == null ? direct : new JsonArray();
				for (SearchMatch match : search(pending.targets(), scope, monitor)) {
					if (monitor.isCanceled() || counter.exhausted()) {
						break;
					}
					if (!(match.getElement() instanceof IJavaElement element)) {
						continue;
					}
					IMethod enclosing = (IMethod) element.getAncestor(IJavaElement.METHOD);
					String key = enclosing == null ? JavaModelSupport.describe(element) : enclosing.getHandleIdentifier();
					if (!seen.add(key) || !counter.take()) {
						continue;
					}
					JsonObject node = new JsonObject()
							.put("caller", JavaModelSupport.describe(enclosing == null ? element : enclosing));
					describeLocation(match, element, texts, node);
					nodes.add(node);
					if (enclosing != null) {
						next.add(new Pending(List.of(enclosing), node));
					}
				}
				if (pending.node() != null && !nodes.isEmpty()) {
					pending.node().put("callers", nodes);
				}
				if (monitor.isCanceled() || counter.exhausted()) {
					return direct;
				}
			}
			level = next;
		}
		return direct;
	}

	/** The path, which names the project, and the line; a caller in a library has the library instead. */
	private static void describeLocation(SearchMatch match, IJavaElement element, Map<String, SourceText> texts,
			JsonObject node) {
		if (element.getAncestor(IJavaElement.CLASS_FILE) != null) {
			IJavaElement root = element.getAncestor(IJavaElement.PACKAGE_FRAGMENT_ROOT);
			node.put("library", root == null ? null : root.getPath().toString());
			return;
		}
		if (match.getResource() != null) {
			node.put("path", match.getResource().getFullPath().toString());
		}
		int line = lineOf(element, match.getOffset(), texts);
		if (line > 0) {
			node.put("line", line);
		}
	}

	/** The line of {@code offset}, indexing each file once however many callers it holds. */
	private static int lineOf(IJavaElement element, int offset, Map<String, SourceText> texts) {
		if (!(element instanceof IMember member) || member.isBinary()) {
			return -1;
		}
		String key = member.getTypeRoot().getHandleIdentifier();
		SourceText text = texts.get(key);
		if (text == null) {
			try {
				String source = member.getTypeRoot().getSource();
				if (source == null) {
					return -1;
				}
				text = SourceText.of(source);
				texts.put(key, text);
			} catch (JavaModelException e) {
				return -1;
			}
		}
		return text.lineOf(offset);
	}

	private List<SearchMatch> search(List<IMember> targets, IJavaSearchScope scope, IProgressMonitor monitor)
			throws McpToolException {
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
		SearchRequestor requestor = new SearchRequestor() {
			@Override
			public void acceptSearchMatch(SearchMatch match) {
				matches.add(match);
			}
		};
		try {
			new SearchEngine().search(combined, new SearchParticipant[] { SearchEngine.getDefaultSearchParticipant() },
					scope, requestor, monitor);
		} catch (CoreException e) {
			throw new McpToolException("The JDT search for callers failed", e);
		}
		return matches;
	}
}
