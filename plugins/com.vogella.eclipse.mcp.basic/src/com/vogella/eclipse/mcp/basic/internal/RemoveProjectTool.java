package com.vogella.eclipse.mcp.basic.internal;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IProjectDescription;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.Globs;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Takes projects out of the workspace and leaves every file where it is.
 */
public final class RemoveProjectTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_remove_project";
	}

	@Override
	public String getDescription() {
		return "Removes projects from the workspace. MODIFIES THE WORKSPACE; dry run by default. Files on disk are NOT deleted, but a project without a .project file is hard to import again. Refused if open projects reference it, unless force.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "projects":    {"type":"array","items":{"type":"string"}},
				    "namePattern": {"type":"string","description":"Glob over project names, '*' and '?', case insensitive."},
				    "dryRun":      {"type":"boolean","default":true,"description":"Report only, change nothing."},
				    "force":       {"type":"boolean","default":false,"description":"Remove even if referenced."},
				    "maxResults":  {"type":"integer","default":200,"minimum":1,"maximum":2000}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		Set<String> named = ProjectSelection.names(arguments);
		Pattern namePattern = Globs.compile(args.getString("namePattern"));
		if (named.isEmpty() && namePattern == null) {
			return McpToolResult.error("Name what to remove with 'projects' or 'namePattern'.");
		}
		boolean dryRun = args.getBoolean("dryRun", true);
		boolean force = args.getBoolean("force", false);
		int maxResults = args.getInt("maxResults", 200, 1, 2000);

		List<IProject> selected = new ArrayList<>();
		for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
			if (named.contains(project.getName())
					|| (namePattern != null && namePattern.matcher(project.getName()).matches())) {
				selected.add(project);
			}
		}
		Set<String> removing = new LinkedHashSet<>();
		for (IProject project : selected) {
			removing.add(project.getName());
		}
		for (String name : named) {
			if (!removing.contains(name)) {
				return McpToolResult.error("No project named '%s' in this workspace.".formatted(name));
			}
		}

		JsonArray results = new JsonArray();
		int removed = 0;
		int refused = 0;
		boolean unimportable = false;
		for (IProject project : selected) {
			unimportable |= !hasProjectFile(project);
			JsonObject entry = new JsonObject().put("name", project.getName())
					.put("location", location(project))
					.put("hasProjectFile", Boolean.valueOf(hasProjectFile(project)));
			List<String> blocking = ProjectSelection.blockingDependents(project, removing);
			if (!blocking.isEmpty()) {
				entry.put("dependents", of(blocking));
			}
			if (!blocking.isEmpty() && !force) {
				refused++;
				report(results, maxResults, entry.put("removed", Boolean.FALSE)
						.put("refusedBecause",
								"These open projects reference it and would lose it from their build path. Pass force to remove anyway, or remove them together."));
				continue;
			}
			if (dryRun) {
				report(results, maxResults, entry.put("removed", Boolean.FALSE));
				continue;
			}
			try {
				// deleteContent false is the whole point: the workspace entry goes and
				// the working tree stays
				project.delete(false, force, monitor);
				removed++;
				report(results, maxResults, entry.put("removed", Boolean.TRUE));
			} catch (CoreException e) {
				report(results, maxResults, entry.put("removed", Boolean.FALSE).put("error", e.getMessage()));
			}
		}

		JsonObject result = new JsonObject().put("dryRun", Boolean.valueOf(dryRun))
				.put("selected", Integer.valueOf(selected.size()))
				.put("removed", Integer.valueOf(removed))
				.put("refused", Integer.valueOf(refused))
				.put("truncated", Boolean.valueOf(selected.size() > results.size()))
				.put("projects", results);
		if (selected.isEmpty()) {
			result.put("note", "No project matched, so nothing was removed.");
		} else if (unimportable) {
			result.put("note", "A project with hasProjectFile false, such as a pomless Tycho module, cannot simply be imported again.");
		}
		return McpToolResult.of(result.toString());
	}

	/** Every selected project is acted on; only the report is capped. */
	private static void report(JsonArray results, int maxResults, JsonObject entry) {
		if (results.size() < maxResults) {
			results.add(entry);
		}
	}

	/** Whether anything on disk would let this project be imported again. */
	private static boolean hasProjectFile(IProject project) {
		IPath location = project.getLocation();
		return location != null
				&& location.append(IProjectDescription.DESCRIPTION_FILE_NAME).toFile()
						.isFile();
	}

	private static String location(IProject project) {
		IPath location = project.getLocation();
		return location == null ? null : location.toOSString();
	}

	private static JsonArray of(List<String> values) {
		JsonArray array = new JsonArray();
		values.forEach(array::add);
		return array;
	}
}
