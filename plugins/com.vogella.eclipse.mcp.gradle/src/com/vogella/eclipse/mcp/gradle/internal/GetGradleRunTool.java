package com.vogella.eclipse.mcp.gradle.internal;

import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.ClientSessions;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reports, and cancels, a run started through the Gradle tools.
 */
public final class GetGradleRunTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_get_gradle_run"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Reports state and output tail of a Gradle run. Changes nothing unless cancel is set, which CANCELS the build."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "runId":     {"type":"string","description":"From eclipse_run_gradle_tasks or eclipse_refresh_gradle_project; omit for the latest (refused with several clients)."},
				    "tailLines": {"type":"integer","default":200,"minimum":1,"maximum":2000},
				    "cancel":    {"type":"boolean","default":false},
				    "wait":      {"type":"boolean","default":false,"description":"Wait for the run to finish."},
				    "timeoutSeconds": {"type":"integer","default":25,"minimum":1,"maximum":3600}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String id = args.getString("runId"); //$NON-NLS-1$
		GradleRuns registry = GradleRuns.getInstance();
		if (registry.isEmpty()) {
			return McpToolResult.of(new JsonObject().put("state", "none") //$NON-NLS-1$ //$NON-NLS-2$
					.put("note", "No Gradle run has been started through this server yet.").toString()); //$NON-NLS-1$ //$NON-NLS-2$
		}
		if (id == null && !ClientSessions.canAssumeASingleClient()) {
			return McpToolResult.error(ClientSessions.ambiguousDefault("run", "runId", registry.knownIds())); //$NON-NLS-1$ //$NON-NLS-2$
		}
		GradleRuns.Run run = registry.get(id);
		if (run == null) {
			return McpToolResult.error("There is no Gradle run '%s'. Known: %s".formatted(id, //$NON-NLS-1$
					String.join(", ", registry.knownIds()))); //$NON-NLS-1$
		}
		if (args.getBoolean("cancel", false)) { //$NON-NLS-1$
			run.cancel();
		}
		int requested = args.getInt("timeoutSeconds", 25, 1, 3600); //$NON-NLS-1$
		int tail = args.getInt("tailLines", 200, 1, 2000); //$NON-NLS-1$
		boolean wait = args.getBoolean("wait", false); //$NON-NLS-1$
		int bounded = wait ? CallBudget.boundedWaitSeconds(requested) : requested;
		if (wait || args.getBoolean("cancel", false)) { //$NON-NLS-1$
			// a cancel is given a moment to take effect, so the answer says cancelled and not running
			run.await(wait ? bounded * 1000L : 2000L);
		}
		return RunAnswers.describe(run, requested, bounded, tail);
	}
}
