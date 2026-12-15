package com.vogella.eclipse.mcp.jdt.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.IMember;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.search.IJavaSearchScope;
import org.eclipse.jdt.core.search.SearchMatch;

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
		return "eclipse_analyze_change_impact"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Reports per changed Java element its direct callers, overriding methods, subtypes and the projects that use it, from the IDE's search index; pass the files of git diff --name-only. Prefer over grep to judge what a change can break. For the tests to run use eclipse_find_affected_tests."; //$NON-NLS-1$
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
				}"""; //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String projectName = args.getString("project"); //$NON-NLS-1$
		int maxResults = args.getInt("maxResults", 20, 1, 500); //$NON-NLS-1$
		JavaModelSupport.Refreshed refreshed = JavaModelSupport.refreshUnlessSkipped(args, projectName, monitor);
		List<IMember> changed;
		IJavaSearchScope scope;
		try {
			changed = ChangedElements.resolve(FindAffectedTestsTool.strings(arguments.get("files")), //$NON-NLS-1$
					FindAffectedTestsTool.strings(arguments.get("symbols")), projectName, monitor); //$NON-NLS-1$
			scope = ChangedElements.scope(projectName);
		} catch (ToolInputException e) {
			return McpToolResult.error(e.getMessage());
		}
		JsonArray elements = new JsonArray();
		Set<String> affectedProjects = new TreeSet<>();
		try {
			for (IMember member : changed) {
				if (monitor.isCanceled()) {
					break;
				}
				elements.add(analyze(member, scope, maxResults, affectedProjects, monitor));
			}
		} catch (JavaModelException e) {
			throw new McpToolException("Could not read the type hierarchy", e); //$NON-NLS-1$
		}
		JsonArray projects = new JsonArray();
		affectedProjects.forEach(projects::add);
		JsonObject result = new JsonObject().put("elements", elements).put("affectedProjects", projects); //$NON-NLS-1$ //$NON-NLS-2$
		return McpToolResult.of(refreshed.report(result).toString());
	}

	private static JsonObject analyze(IMember member, IJavaSearchScope scope, int maxResults,
			Set<String> affectedProjects, IProgressMonitor monitor) throws McpToolException, JavaModelException {
		String home = member.getJavaProject().getElementName();
		affectedProjects.add(home);
		List<IMember> targets = new ArrayList<>(List.of(member));
		boolean truncated = false;
		JsonObject entry = new JsonObject().put("element", JavaModelSupport.describe(member)).put("project", home); //$NON-NLS-1$ //$NON-NLS-2$
		if (member instanceof IMethod method && !method.isConstructor()) {
			List<IMethod> overridden = ChangedElements.overridden(method, monitor);
			targets.addAll(overridden);
			List<IMethod> overriders = ChangedElements.overriders(method, monitor);
			entry.put("overrides", names(overridden, maxResults)); //$NON-NLS-1$
			entry.put("overriddenBy", names(overriders, maxResults)); //$NON-NLS-1$
			truncated = overridden.size() > maxResults || overriders.size() > maxResults;
		} else if (member instanceof IType type) {
			IType[] subtypes = type.newTypeHierarchy(monitor).getAllSubtypes(type);
			truncated = subtypes.length > maxResults;
			entry.put("subtypes", names(List.of(subtypes), maxResults)) //$NON-NLS-1$
					.put("subtypeTotal", Integer.valueOf(subtypes.length)); //$NON-NLS-1$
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
		JsonArray callerNames = new JsonArray();
		callers.stream().limit(maxResults).forEach(callerNames::add);
		JsonArray projectNames = new JsonArray();
		usingProjects.forEach(projectNames::add);
		JsonArray dependents = new JsonArray();
		for (IProject referencing : member.getJavaProject().getProject().getReferencingProjects()) {
			dependents.add(referencing.getName());
		}
		return entry.put("references", Integer.valueOf(matches.size())) //$NON-NLS-1$
				.put("callers", callerNames) //$NON-NLS-1$
				.put("callerTotal", Integer.valueOf(callers.size())) //$NON-NLS-1$
				.put("truncated", Boolean.valueOf(truncated || callers.size() > maxResults)) //$NON-NLS-1$
				.put("usedInProjects", projectNames) //$NON-NLS-1$
				.put("dependentProjects", dependents); //$NON-NLS-1$
	}

	private static JsonArray names(List<? extends IMember> members, int maxResults) {
		JsonArray names = new JsonArray();
		members.stream().limit(maxResults).forEach(member -> names.add(JavaModelSupport.describe(member)));
		return names;
	}
}
