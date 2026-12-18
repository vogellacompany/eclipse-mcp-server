package com.vogella.eclipse.mcp.debug.internal;

import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Lists the live debug sessions and their threads, optionally blocking until the
 * next suspend event.
 */
public final class DebugStatusTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_debug_status";
	}

	@Override
	public String getDescription() {
		return "Lists debug sessions with suspended threads, their breakpoint and top frame. Read-only. waitForSuspendSeconds blocks until the next suspend.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "sessionId":            {"type":"string","description":"Only this session."},
				    "waitForSuspendSeconds":{"type":"integer","default":0,"minimum":0,"maximum":25,"description":"Wait for the next suspend; reports timedOut."},
				    "maxResults":           {"type":"integer","default":20,"minimum":1,"maximum":200,"description":"Sessions, and threads per session."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String sessionId = args.getString("sessionId");
		int maxResults = args.getInt("maxResults", 20, 1, 200);
		int waitSeconds = args.getInt("waitForSuspendSeconds", 0, 0, 25);

		DebugSessionRegistry registry = DebugSessionRegistry.getInstance();
		boolean timedOut = false;
		DebugSessionRegistry.Session named = sessionId == null ? null : registry.find(sessionId);
		boolean alreadySuspended = named == null ? registry.anythingSuspended() : named.suspended();
		if ((sessionId == null || named != null) && waitSeconds > 0 && !alreadySuspended) {
			DebugSessionRegistry.SuspendSignal signal = registry.onNextSuspend(named);
			try {
				timedOut = !signal.await(CallBudget.boundedWaitSeconds(waitSeconds));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}

		List<DebugSessionRegistry.Session> selected;
		if (sessionId != null) {
			DebugSessionRegistry.Session session = named;
			if (session == null) {
				return McpToolResult.error("No debug session '%s'. Known ids, oldest first: %s".formatted(
						sessionId, String.join(", ", registry.ids())));
			}
			selected = List.of(session);
		} else {
			selected = registry.all();
			if (selected.isEmpty()) {
				return McpToolResult.of(new JsonObject().put("total", Integer.valueOf(0))
						.put("truncated", Boolean.FALSE).put("sessions", new JsonArray())
						.put("note", "No debug session exists yet; start one through eclipse_debug_launch.")
						.toString());
			}
		}
		JsonArray sessions = new JsonArray();
		for (DebugSessionRegistry.Session session : selected) {
			if (sessions.size() >= maxResults) {
				break;
			}
			sessions.add(DebugSupport.sessionJson(session, maxResults));
		}
		JsonObject json = new JsonObject().put("total", Integer.valueOf(selected.size()))
				.put("truncated", Boolean.valueOf(sessions.size() < selected.size()))
				.put("sessions", sessions);
		if (timedOut) {
			json.put("timedOut", Boolean.TRUE).put("waitNote",
					"Nothing suspended within %d seconds.".formatted(Integer.valueOf(waitSeconds)));
		}
		return McpToolResult.of(json.toString());
	}
}
