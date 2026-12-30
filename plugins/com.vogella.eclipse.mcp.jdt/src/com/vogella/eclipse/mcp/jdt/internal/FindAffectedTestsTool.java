package com.vogella.eclipse.mcp.jdt.internal;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.runtime.OperationCanceledException;
import org.eclipse.jdt.core.IAnnotation;
import org.eclipse.jdt.core.IMember;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.search.IJavaSearchScope;
import org.eclipse.jdt.core.search.SearchMatch;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.Deadline;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Finds the tests that reach changed code through its callers, so only those need to run.
 */
public final class FindAffectedTestsTool implements IMcpTool {

	/** Test methods named per class; running the class covers the rest. */
	private static final int MAX_METHODS = 5;

	private static final Set<String> TEST_ANNOTATIONS = Set.of("Test", "ParameterizedTest", "RepeatedTest",
			"TestFactory", "TestTemplate", "Theory");

	@Override
	public String getName() {
		return "eclipse_find_affected_tests";
	}

	@Override
	public String getDescription() {
		return "Finds the JUnit tests that reach changed Java code through callers, overridden methods and references, using the IDE's search index; pass the files of git diff --name-only. Answers testClasses ready for eclipse_run_tests. Static reachability: reflection, dependency injection and extension registries are not followed.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				""" + ChangedElements.PROPERTIES + """
				    "depth":      {"type":"integer","default":4,"minimum":1,"maximum":10,"description":"Caller levels to follow."},
				    "maxNodes":   {"type":"integer","default":2000,"minimum":10,"maximum":20000,"description":"Callers to visit before stopping."},
				    "maxResults": {"type":"integer","default":200,"minimum":1,"maximum":2000,"description":"Test classes reported."},
				""" + JavaModelSupport.REFRESH_PROPERTY + """
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String projectName = args.getString("project");
		int depth = args.getInt("depth", 4, 1, 10);
		int maxNodes = args.getInt("maxNodes", 2000, 10, 20000);
		int maxResults = args.getInt("maxResults", 200, 1, 2000);
		JavaModelSupport.Refreshed refreshed = JavaModelSupport.refreshUnlessSkipped(args, projectName, monitor);
		List<IMember> changed;
		IJavaSearchScope scope;
		JsonArray missing = new JsonArray();
		try {
			changed = ChangedElements.resolve(strings(arguments.get("files")), strings(arguments.get("symbols")),
					projectName, missing, monitor);
			scope = ChangedElements.scope(projectName);
		} catch (ToolInputException e) {
			return McpToolResult.error(e.getMessage());
		}

		// test type name -> test methods reached, and the changed element each was first reached from
		Map<String, Set<String>> tests = new LinkedHashMap<>();
		Map<String, String> reachedFrom = new LinkedHashMap<>();
		Map<String, String> projects = new LinkedHashMap<>();
		Set<String> seen = new HashSet<>();
		Deque<Visit> queue = new ArrayDeque<>();
		Deadline deadline = Deadline.inMillis(CallBudget.leftMillis());
		// what a search found before it stopped is still recorded, within the margin the call keeps for its answer
		Deadline answerBy = Deadline.inMillis(CallBudget.leftMillis() + 1500);
		IProgressMonitor stop = new NullProgressMonitor() {
			@Override
			public boolean isCanceled() {
				return monitor.isCanceled() || deadline.passed();
			}
		};
		int visited = 0;
		boolean truncated = false;
		boolean interrupted = false;
		int deepest = 0;
		try {
			for (IMember member : changed) {
				String origin = JavaModelSupport.describe(member);
				queue.add(new Visit(member, origin, 0));
				seen.add(member.getHandleIdentifier());
				record(member, origin, tests, reachedFrom, projects);
			}
			while (!queue.isEmpty() && !truncated && !interrupted && !stop.isCanceled()) {
				Visit visit = queue.poll();
				if (visit.level() >= depth) {
					continue;
				}
				List<SearchMatch> matches = new ArrayList<>();
				try {
					List<IMember> targets = new ArrayList<>(List.of(visit.member()));
					if (visit.member() instanceof IMethod method && !method.isConstructor()) {
						targets.addAll(ChangedElements.overridden(method, stop));
					}
					ChangedElements.references(targets, scope, matches, stop);
				} catch (OperationCanceledException e) {
					interrupted = true;
				}
				for (SearchMatch match : matches) {
					if (answerBy.passed()) {
						interrupted = true;
						break;
					}
					IMember caller = ChangedElements.enclosing(match);
					if (!seen.add(caller.getHandleIdentifier())) {
						continue;
					}
					// recorded when found rather than when visited, so a walk that stops early reports it
					record(caller, visit.origin(), tests, reachedFrom, projects);
					deepest = Math.max(deepest, visit.level() + 1);
					if (++visited > maxNodes) {
						truncated = true;
					} else {
						queue.add(new Visit(caller, visit.origin(), visit.level() + 1));
					}
				}
			}
		} catch (JavaModelException e) {
			throw new McpToolException("Could not read the type hierarchy", e);
		}

		boolean stopped = !truncated && (interrupted || !queue.isEmpty());
		JsonArray testClasses = new JsonArray();
		JsonArray details = new JsonArray();
		Set<String> listed = new HashSet<>();
		boolean oneProject = new HashSet<>(projects.values()).size() == 1;
		tests.forEach((key, methods) -> {
			if (details.size() < maxResults) {
				String type = key.substring(key.indexOf('/') + 1);
				if (listed.add(type)) {
					testClasses.add(type);
				}
				JsonObject test = new JsonObject().put("testClass", type)
						.put("methods", JsonArray.of(methods.stream().limit(MAX_METHODS).toList()));
				if (methods.size() > MAX_METHODS) {
					test.put("methodTotal", Integer.valueOf(methods.size()));
				}
				if (!oneProject) {
					test.put("project", projects.get(key));
				}
				if (changed.size() > 1) {
					test.put("reachedFrom", reachedFrom.get(key));
				}
				details.add(test);
			}
		});
		JsonArray changedNames = new JsonArray();
		changed.forEach(member -> changedNames.add(JavaModelSupport.describe(member)));
		JsonObject result = new JsonObject().put("changed", changedNames)
				.put("testClasses", testClasses)
				.put("tests", details)
				.put("total", Integer.valueOf(tests.size()))
				.put("truncated", Boolean.valueOf(truncated || stopped || tests.size() > maxResults))
				.put("callersVisited", Integer.valueOf(Math.min(visited, maxNodes)))
				.put("depthReached", Integer.valueOf(deepest));
		if (oneProject) {
			result.put("project", projects.values().iterator().next());
		}
		ChangedElements.reportMissing(result, missing);
		if (truncated) {
			result.put("note", "Stopped after maxNodes callers, so tests further out may be missing; raise maxNodes or lower depth.");
		}
		if (stopped) {
			result.put("note", monitor.isCanceled() ? "Cancelled before every caller was visited, so tests may be missing."
					: "Stopped before the call timeout, so tests further out may be missing; lower depth or name fewer elements.");
		}
		return McpToolResult.of(refreshed.report(result).toString());
	}

	private record Visit(IMember member, String origin, int level) {
	}

	/** Notes the member's test class when the member is a test method or lies in a test class. */
	private static void record(IMember member, String origin, Map<String, Set<String>> tests,
			Map<String, String> reachedFrom, Map<String, String> projects) throws JavaModelException {
		IType type = member instanceof IType self ? self : member.getDeclaringType();
		if (type == null) {
			return;
		}
		boolean testMethod = member instanceof IMethod method && isTest(method);
		if (!testMethod && !isTestClass(type)) {
			return;
		}
		String name = type.getFullyQualifiedName();
		String key = type.getJavaProject().getElementName() + "/" + name;
		Set<String> methods = tests.computeIfAbsent(key, k -> new LinkedHashSet<>());
		reachedFrom.putIfAbsent(key, origin);
		projects.putIfAbsent(key, type.getJavaProject().getElementName());
		if (testMethod) {
			methods.add(member.getElementName());
		}
	}

	private static boolean isTest(IMethod method) throws JavaModelException {
		for (IAnnotation annotation : method.getAnnotations()) {
			String name = annotation.getElementName();
			if (TEST_ANNOTATIONS.contains(name.substring(name.lastIndexOf('.') + 1))) {
				return true;
			}
		}
		// JUnit 3
		return method.getElementName().startsWith("test") && "TestCase".equals(simple(method.getDeclaringType().getSuperclassName()));
	}

	private static boolean isTestClass(IType type) throws JavaModelException {
		for (IMethod method : type.getMethods()) {
			if (isTest(method)) {
				return true;
			}
		}
		return false;
	}

	private static String simple(String name) {
		return name == null ? null : name.substring(name.lastIndexOf('.') + 1);
	}

	static List<String> strings(Object value) throws McpToolException {
		if (value == null) {
			return List.of();
		}
		if (!(value instanceof List<?> list) || list.stream().anyMatch(item -> !(item instanceof String))) {
			throw new McpToolException("Expected a list of strings.");
		}
		return list.stream().map(String.class::cast).toList();
	}
}
