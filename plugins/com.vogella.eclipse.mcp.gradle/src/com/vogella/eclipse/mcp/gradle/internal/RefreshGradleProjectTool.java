package com.vogella.eclipse.mcp.gradle.internal;

import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;

/**
 * Synchronizes a Gradle project with its build scripts through Buildship.
 */
public final class RefreshGradleProjectTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_refresh_gradle_project"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Synchronizes a Gradle project with its build scripts (Refresh Gradle Project). CHANGES THE WORKSPACE and RUNS GRADLE, executing build scripts and possibly downloading. Returns a runId. Poll it with eclipse_get_gradle_run if it outlasts the wait."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "project": {"type":"string","description":"Gradle project name; a subproject syncs the whole build."},
				    "timeoutSeconds": {"type":"integer","default":25,"minimum":1,"maximum":3600,"description":"Wait before answering with the runId."}
				  },
				  "required": ["project"],
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		if (!Buildship.isAvailable()) {
			return McpToolResult.error(Buildship.unavailable());
		}
		ToolArguments args = ToolArguments.of(arguments);
		Buildship.Lookup found = Buildship.find(args.getString("project")); //$NON-NLS-1$
		if (found.failed()) {
			return McpToolResult.error(found.error());
		}
		var project = found.project();
		GradleRuns.Run run = GradleRuns.getInstance().start("synchronize", project.getName(), List.of(), //$NON-NLS-1$
				(handle, jobMonitor) -> GradleOperations.synchronize(project, handle, jobMonitor));
		return RunAnswers.waitAndDescribe(run, args.getInt("timeoutSeconds", 25, 1, 3600), 100); //$NON-NLS-1$
	}
}
