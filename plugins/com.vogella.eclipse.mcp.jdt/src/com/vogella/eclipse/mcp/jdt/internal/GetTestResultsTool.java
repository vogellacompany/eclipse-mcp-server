package com.vogella.eclipse.mcp.jdt.internal;

import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.ClientSessions;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/** Reports a test run started through {@code eclipse_run_tests}. */
public final class GetTestResultsTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_get_test_results";
	}

	@Override
	public String getDescription() {
		return "Reports a test run: counts and failures with stack traces, expected and actual. A blocking dialog is reported as dialogOpen with 'dialogs'.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "runId":         {"type":"string","description":"From eclipse_run_tests; omit for the latest."},
				    "includePassed": {"type":"boolean","default":false},
				    "fullTrace":     {"type":"boolean","default":false,"description":"Whole stack traces and values instead of the project's frames and 500 characters around the difference."},
				    "maxResults":    {"type":"integer","default":50,"minimum":1,"maximum":2000},
				    "abandon":       {"type":"boolean","default":false,"description":"TERMINATES a run still going, which otherwise blocks later runs."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String runId = args.getString("runId");
		if (runId == null && !ClientSessions.canAssumeASingleClient()) {
			return McpToolResult.error(ClientSessions.ambiguousDefault("test run",
					"runId", TestRunRegistry.getInstance().ids()));
		}
		TestRunRegistry.Run run = runId == null ? TestRunRegistry.getInstance().findLatest()
				: TestRunRegistry.getInstance().find(runId);
		if (run == null) {
			if (runId != null) {
				return McpToolResult.error("No test run with the id '%s'.".formatted(runId));
			}
			return McpToolResult.of(new JsonObject().put("state", "none")
					.put("message", "No test run has been started.").toString());
		}
		boolean abandoned = args.getBoolean("abandon", false) && TestRunRegistry.abandon(run);
		JsonObject result = TestRunRegistry.toJson(run, args.getInt("maxResults", 50, 1, 2000),
				args.getBoolean("includePassed", false), args.getBoolean("fullTrace", false));
		if (abandoned) {
			// zero tests is the expected outcome of an abandon, so the warnings would be false alarms
			result.remove("stateInconsistent");
			result.remove("launchedPlatformErrors");
			result.remove("launchedPlatformNote");
		}
		if (args.getBoolean("abandon", false)) {
			result.put("abandoned", abandoned)
					.put("abandonNote", abandoned ? "The run was abandoned and its launch terminated."
							: "Nothing to abandon; the run had already finished.");
		}
		return McpToolResult.of(result.toString());
	}
}
