package com.vogella.eclipse.mcp.basic.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reads changes made outside the IDE into the workspace, without building.
 */
public final class RefreshTool implements IMcpTool {

	/** Below the default tool call timeout, so that waiting returns an answer rather than being killed. */
	private static final int DEFAULT_TIMEOUT_SECONDS = 25;

	@Override
	public String getName() {
		return "eclipse_refresh"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Refreshes the workspace from disk after outside changes, without building. CHANGES THE WORKSPACE resource tree. Returns a buildId to poll with eclipse_get_build_status."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "project":        {"type":"string","description":"Single project. Omit this and projects for the whole workspace."},
				    "projects":       {"type":"array","items":{"type":"string"}},
				    "wait":           {"type":"boolean","default":true},
				    "timeoutSeconds": {"type":"integer","default":25,"minimum":1,"maximum":3600,"description":"Then answers with state running."}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		List<String> projects = projectNames(arguments, args);
		for (String name : projects) {
			IProject project = ResourcesPlugin.getWorkspace().getRoot().getProject(name);
			if (!project.isAccessible()) {
				return McpToolResult.error("No open project named '%s' in this workspace.".formatted(name)); //$NON-NLS-1$
			}
		}
		boolean wait = args.getBoolean("wait", true); //$NON-NLS-1$
		int timeoutSeconds = args.getInt("timeoutSeconds", DEFAULT_TIMEOUT_SECONDS, 1, 3600); //$NON-NLS-1$

		// no problem counting: a refresh does not build, so the marker counts would
		// describe whatever the last build left behind and invite a wrong conclusion
		BuildRegistry.Build build = BuildRegistry.getInstance()
				.start(new BuildRegistry.Request(BuildRegistry.REFRESH, projects, false, true, false));
		int bounded = CallBudget.boundedWaitSeconds(timeoutSeconds);
		if (wait) {
			try {
				build.await(bounded, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
		JsonObject json = GetBuildStatusTool.toJson(build, false);
		String clamped = wait ? CallBudget.clampNote(timeoutSeconds, bounded, "eclipse_get_build_status with this buildId") : null; //$NON-NLS-1$
		if (clamped != null && "running".equals(build.state())) { //$NON-NLS-1$
			json.put("waitNote", clamped); //$NON-NLS-1$
		}
		return McpToolResult.of(json.toString());
	}

	private static List<String> projectNames(Map<String, Object> arguments, ToolArguments args) {
		List<String> names = new ArrayList<>();
		String single = args.getString("project"); //$NON-NLS-1$
		if (single != null) {
			names.add(single);
		}
		for (String name : ProjectSelection.names(arguments)) {
			if (!names.contains(name)) {
				names.add(name);
			}
		}
		return names;
	}
}
