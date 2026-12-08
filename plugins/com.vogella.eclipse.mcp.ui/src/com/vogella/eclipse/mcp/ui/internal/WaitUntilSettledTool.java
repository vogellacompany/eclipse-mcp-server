package com.vogella.eclipse.mcp.ui.internal;

import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;

/**
 * Waits for the UI to look idle, and reports what it could not look at.
 */
public final class WaitUntilSettledTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_wait_until_settled"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Waits until the display queue, jobs and editor reconcilers look idle, e.g. before a capture. Read only. A HEURISTIC: assert what you actually need. It STILL CANNOT SEE any other plain background thread or work not yet scheduled. A reconciler that cannot be read counts as BUSY rather than idle: a settle may never succeed, never one that succeeds too early. Returns early with dialogOpen when a dialog opens while work is still busy, and lists open modal dialogs under modalDialogs."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "quietRounds":{"type":"integer","default":3,"minimum":1,"maximum":20,"description":"Consecutive idle rounds required."},
				    "timeoutSeconds":{"type":"integer","default":10,"minimum":1,"maximum":120,"description":"Running out answers settled false."},
				    "pauseMillis":{"type":"integer","default":120,"minimum":10,"maximum":2000,"description":"Pause between rounds."}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		if (!Workbenches.running()) {
			return McpToolResult.error("There is no running workbench."); //$NON-NLS-1$
		}
		ToolArguments args = ToolArguments.of(arguments);
		int rounds = args.getInt("quietRounds", 3, 1, 20); //$NON-NLS-1$
		int timeout = args.getInt("timeoutSeconds", 10, 1, 120); //$NON-NLS-1$
		int pause = args.getInt("pauseMillis", 120, 10, 2000); //$NON-NLS-1$
		// deliberately not on the UI thread: the whole mechanism is a fence posted
		// from outside it
		return McpToolResult.of(UiSettle.settle(rounds, timeout * 1000L, pause, monitor).toString());
	}
}
