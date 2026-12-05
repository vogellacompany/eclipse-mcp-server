package com.vogella.eclipse.mcp.gradle.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;

/**
 * Runs Gradle tasks of a project through Buildship's connection.
 */
public final class RunGradleTasksTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_run_gradle_tasks"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Runs Gradle tasks of a project through Buildship. RUNS PROJECT CODE with the user's rights; may change files and download. Returns a runId; output keeps the last 2000 lines. Poll or cancel it with eclipse_get_gradle_run."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "project": {"type":"string","description":"Gradle project name."},
				    "tasks":   {"type":"array","minItems":1,"items":{"type":"string"},"description":"Task names with options, resolved against the root project, e.g. [\\"build\\"] or [\\":app:test\\",\\"--tests\\",\\"com.acme.FooTest\\"]."},
				    "arguments": {"type":"array","items":{"type":"string"},"description":"Build-wide Gradle options, e.g. [\\"--info\\"]."},
				    "timeoutSeconds": {"type":"integer","default":25,"minimum":0,"maximum":3600,"description":"Wait before answering with the runId; 0 answers at once."}
				  },
				  "required": ["project", "tasks"],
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
		List<String> tasks = strings(arguments, "tasks"); //$NON-NLS-1$
		if (tasks.isEmpty()) {
			return McpToolResult.error("Give 'tasks' as a list of task names, for example [\"build\"]."); //$NON-NLS-1$
		}
		List<String> gradleArguments = strings(arguments, "arguments"); //$NON-NLS-1$
		var project = found.project();
		GradleRuns.Run run = GradleRuns.getInstance().start("run", project.getName(), tasks, //$NON-NLS-1$
				(handle, jobMonitor) -> GradleOperations.runTasks(project, tasks, gradleArguments, handle,
						jobMonitor));
		return RunAnswers.waitAndDescribe(run, args.getInt("timeoutSeconds", 25, 0, 3600), 100); //$NON-NLS-1$
	}

	private static List<String> strings(Map<String, Object> arguments, String name) {
		List<String> values = new ArrayList<>();
		if (arguments != null && arguments.get(name) instanceof List<?> list) {
			list.forEach(value -> values.add(String.valueOf(value)));
		}
		return values;
	}
}
