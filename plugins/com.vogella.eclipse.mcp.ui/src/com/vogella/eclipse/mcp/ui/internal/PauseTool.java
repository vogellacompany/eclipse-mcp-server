package com.vogella.eclipse.mcp.ui.internal;

import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.swt.widgets.Display;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.Deadline;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Waits for a fixed time, which is what a recording a person will read needs
 * between steps and what nothing else here offers honestly.
 */
public final class PauseTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_pause"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Waits the given milliseconds, e.g. between demonstration steps. Changes nothing. Capped below the call timeout (clamped). On the headless backend displayMillis is the time a recording shows."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "required": ["millis"],
				  "properties": {
				    "millis": {"type":"integer","minimum":1,"maximum":600000}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		int requested = ToolArguments.of(arguments).getInt("millis", 0, 0, 600_000); //$NON-NLS-1$
		if (requested <= 0) {
			return McpToolResult.error("The argument 'millis' is required and has to be positive."); //$NON-NLS-1$
		}
		if (Display.getCurrent() != null) {
			return McpToolResult.error(
					"eclipse_pause is running on the UI thread, inside a batch of tools run in one UI turn; a pause there would only freeze the IDE and nothing would repaint. Pause between batches instead."); //$NON-NLS-1$
		}
		int cap = CallBudget.maxWaitSeconds() * 1000;
		int millis = Math.min(requested, cap);
		long start = Deadline.now();
		Deadline deadline = Deadline.inMillis(millis);
		String headless = HeadlessInput.applies() ? HeadlessInput.pauseFromWorker(millis) : "";
		while (headless != null) {
			long remaining = deadline.leftMillis();
			if (remaining <= 0 || monitor.isCanceled()) {
				break;
			}
			try {
				Thread.sleep(Math.min(100, remaining));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
		}
		long paused = Deadline.millisSince(start);
		JsonObject result = new JsonObject().put("requestedMillis", requested).put("pausedMillis", paused) //$NON-NLS-1$ //$NON-NLS-2$
				.put("clamped", millis < requested); //$NON-NLS-1$
		if (headless == null) {
			result.put("method", HeadlessInput.METHOD).put("displayMillis", millis); //$NON-NLS-1$ //$NON-NLS-2$
		} else if (!headless.isEmpty()) {
			result.put("headlessFallback", headless); //$NON-NLS-1$
		}
		if (millis < requested) {
			result.put("note", "Paused %d of the %d ms asked for, because one call may wait at most %d seconds before the server's %d second tool call timeout aborts it. Call eclipse_pause again for the rest." //$NON-NLS-1$
					.formatted(Integer.valueOf(millis), Integer.valueOf(requested), Integer.valueOf(CallBudget.maxWaitSeconds()),
							Integer.valueOf(CallBudget.callTimeoutSeconds())));
		}
		return McpToolResult.of(result.toString());
	}
}
