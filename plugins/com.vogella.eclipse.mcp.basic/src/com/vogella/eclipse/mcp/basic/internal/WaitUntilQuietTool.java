package com.vogella.eclipse.mcp.basic.internal;

import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.Deadline;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Waits until the workspace has stopped building and the jobs have run out.
 */
public final class WaitUntilQuietTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_wait_until_quiet"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Waits until builds, refreshes and other jobs, including a target platform resolve, have finished; use before timing anything. Changes nothing. State stillBusy means the call budget ran out: call again until quiet. timeoutSeconds 1 acts as a status query. Does not cover the Java index."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "timeoutSeconds": {"type":"integer","default":120,"minimum":1,"maximum":900,"description":"Maximum wait, capped by the server call timeout (budgetSeconds)."}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		int timeoutSeconds = ToolArguments.of(arguments).getInt("timeoutSeconds", 120, 1, 900); //$NON-NLS-1$
		int budget = CallBudget.boundedWaitSeconds(timeoutSeconds);
		JsonObject before = WorkspaceJobs.snapshot();
		long startedAt = Deadline.now();
		WorkspaceJobs.Quiet quiet = WorkspaceJobs.waitUntilQuiet(Deadline.inSeconds(Math.max(1, budget)));
		long elapsed = Deadline.millisSince(startedAt);
		boolean timedOut = quiet.timedOut();
		JsonArray waited = quiet.waitedFor();
		// the caller asked for longer than one call may take, so the wait is not over,
		// only this answer is
		boolean cut = timedOut && budget < timeoutSeconds;
		JsonObject json = new JsonObject().put("state", timedOut ? cut ? "stillBusy" : "timeout" : "quiet") //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$
				.put("elapsedMillis", Long.valueOf(elapsed)) //$NON-NLS-1$
				.put("budgetSeconds", Integer.valueOf(budget)) //$NON-NLS-1$
				.put("requestedSeconds", Integer.valueOf(timeoutSeconds)) //$NON-NLS-1$
				.put("waitedFor", waited); //$NON-NLS-1$
		if (cut) {
			// the caller is going to ask again, so what is still running is all it needs
			json.put("running", WorkspaceJobs.running()); //$NON-NLS-1$
		} else {
			json.put("jobsBefore", before).put("jobsAfter", WorkspaceJobs.snapshot()); //$NON-NLS-1$ //$NON-NLS-2$
		}
		return McpToolResult.of(json.put("note", note(timedOut, cut, waited.size(), budget)).toString()); //$NON-NLS-1$
	}

	private static String note(boolean timedOut, boolean cut, int waitedFor, int timeoutSeconds) {
		if (cut) {
			return "Still busy after %d seconds, which is as long as one call may take before the server abandons it. 'running' names what is still going; call again to go on waiting, or raise the call timeout in Preferences > General > MCP Server." //$NON-NLS-1$
					.formatted(Integer.valueOf(timeoutSeconds));
		}
		if (timedOut) {
			return "Gave up after %d seconds; jobsAfter names what is still running. A job that never ends, an auto-refresh over a slow file system for instance, keeps the workspace from ever going quiet." //$NON-NLS-1$
					.formatted(Integer.valueOf(timeoutSeconds));
		}
		if (waitedFor == 0) {
			return "Nothing was running when this was called, so nothing was waited for. That is the answer a measurement wants, and it is not the same as the quiet right after a restart, where the build has not begun yet."; //$NON-NLS-1$
		}
		return "The workspace is quiet as far as the job manager is concerned. JDT indexing runs outside it and is not covered."; //$NON-NLS-1$
	}
}
