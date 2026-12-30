package com.vogella.eclipse.mcp.jdt.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.IMember;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.search.IJavaSearchScope;
import org.eclipse.jdt.core.search.SearchMatch;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reports who depends on changed Java elements: callers, overriding methods, subtypes and the projects involved.
 */
public final class AnalyzeChangeImpactTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_analyze_change_impact";
	}

	@Override
	public String getDescription() {
		return "Reports per changed Java element its direct callers, overriding methods, subtypes and the projects that use it, from the IDE's search index; pass the files of git diff --name-only. Prefer over grep to judge what a change can break. For the tests to run use eclipse_find_affected_tests.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				""" + ChangedElements.PROPERTIES + """
				    "maxResults": {"type":"integer","default":20,"minimum":1,"maximum":500,"description":"Callers, overriders and subtypes listed per element."},
				""" + JavaModelSupport.REFRESH_PROPERTY + """
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String projectName = args.getString("project");
		int maxResults = args.getInt("maxResults", 20, 1, 500);
		JavaModelSupport.Refreshed refreshed = JavaModelSupport.refreshUnlessSkipped(args, projectName, monitor);
		List<IMember> changed;
		IJavaSearchScope scope;
		JsonArray missing = new JsonArray();
		try {
			changed = ChangedElements.resolve(FindAffectedTestsTool.strings(arguments.get("files")),
					FindAffectedTestsTool.strings(arguments.get("symbols")), projectName, missing, monitor);
			scope = ChangedElements.scope(projectName);
		} catch (ToolInputException e) {
			return McpToolResult.error(e.getMessage());
		}
		JsonArray elements = new JsonArray();
		Set<String> affectedProjects = new TreeSet<>();
		try {
			for (IMember member : changed) {
				if (monitor.isCanceled() || CallBudget.leftMillis() <= 0) {
					break;
				}
				elements.add(analyze(member, scope, maxResults, affectedProjects, monitor));
			}
		} catch (JavaModelException e) {
			throw new McpToolException("Could not read the type hierarchy", e);
		}
		JsonArray projects = JsonArray.of(affectedProjects);
		// once per project rather than in every element, where the same list would repeat
		JsonObject dependents = new JsonObject();
		changed.stream().map(member -> member.getJavaProject().getProject()).distinct()
				.forEach(project -> dependents.put(project.getName(), JsonArray
						.of(Stream.of(project.getReferencingProjects()).map(IProject::getName).toList())));
		JsonObject result = new JsonObject().put("elements", elements).put("affectedProjects", projects)
				.put("dependentProjects", dependents);
		ChangedElements.reportMissing(result, missing);
		if (elements.size() < changed.size()) {
			result.put("notAnalyzed", JsonArray.of(changed.subList(elements.size(), changed.size()).stream()
					.map(JavaModelSupport::describe).toList()))
					.put("notAnalyzedNote", "The call's time ran out; pass these as symbols in another call.");
		}
		return McpToolResult.of(refreshed.report(result).toString());
	}

	private static JsonObject analyze(IMember member, IJavaSearchScope scope, int maxResults,
			Set<String> affectedProjects, IProgressMonitor monitor) throws McpToolException, JavaModelException {
		String home = member.getJavaProject().getElementName();
		affectedProjects.add(home);
		List<IMember> targets = new ArrayList<>(List.of(member));
		boolean truncated = false;
		JsonObject entry = new JsonObject().put("element", JavaModelSupport.describe(member)).put("project", home);
		if (member instanceof IMethod method && !method.isConstructor()) {
			List<IMethod> overridden = ChangedElements.overridden(method, monitor);
			targets.addAll(overridden);
			List<IMethod> overriders = ChangedElements.overriders(method, monitor);
			putNames(entry, "overrides", overridden, maxResults);
			putNames(entry, "overriddenBy", overriders, maxResults);
			truncated = overridden.size() > maxResults || overriders.size() > maxResults;
		} else if (member instanceof IType type) {
			IType[] subtypes = type.newTypeHierarchy(monitor).getAllSubtypes(type);
			truncated = subtypes.length > maxResults;
			putNames(entry, "subtypes", List.of(subtypes), maxResults);
			if (truncated) {
				entry.put("subtypeTotal", Integer.valueOf(subtypes.length));
			}
		}
		List<SearchMatch> matches = ChangedElements.references(targets, scope, monitor);
		Set<String> callers = new TreeSet<>();
		Set<String> usingProjects = new TreeSet<>();
		for (SearchMatch match : matches) {
			IMember caller = ChangedElements.enclosing(match);
			callers.add(JavaModelSupport.describe(caller));
			usingProjects.add(caller.getJavaProject().getElementName());
		}
		affectedProjects.addAll(usingProjects);
		JsonArray callerNames = JsonArray.of(callers.stream().limit(maxResults).toList());
		JsonArray projectNames = JsonArray.of(usingProjects);
		entry.put("references", Integer.valueOf(matches.size())).put("callers", callerNames);
		if (callers.size() > maxResults) {
			entry.put("callerTotal", Integer.valueOf(callers.size()));
		}
		if (truncated || callers.size() > maxResults) {
			entry.put("truncated", Boolean.TRUE);
		}
		if (!usingProjects.isEmpty() && !usingProjects.equals(Set.of(home))) {
			entry.put("usedInProjects", projectNames);
		}
		return entry;
	}

	private static void putNames(JsonObject entry, String key, List<? extends IMember> members, int maxResults) {
		if (!members.isEmpty()) {
			entry.put(key, JsonArray.of(members.stream().limit(maxResults).map(JavaModelSupport::describe).toList()));
		}
	}
}
