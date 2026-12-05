package com.vogella.eclipse.mcp.p2.internal;

import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.ClientSessions;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/** Reports an update or install started through the provisioning tools. */
public final class GetProvisioningStatusTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_get_provisioning_status"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Reports an update, install or uninstall operation: state, changes and the previous configuration to revert to; can cancel it."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "operationId": {"type":"string","description":"Omit for the most recent."},
				    "cancel":      {"type":"boolean","default":false,"description":"CANCEL the running operation."}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		String id = ToolArguments.of(arguments).getString("operationId"); //$NON-NLS-1$
		if (id == null && !ClientSessions.canAssumeASingleClient()) {
			return McpToolResult.error(ClientSessions
					.ambiguousDefault("provisioning operation", "operationId", Provisioning.ids())); //$NON-NLS-1$ //$NON-NLS-2$
		}
		Provisioning.Operation operation = id == null ? Provisioning.findLatest() : Provisioning.find(id);
		if (operation == null) {
			if (id != null) {
				return McpToolResult.error("No provisioning operation with the id '%s'.".formatted(id)); //$NON-NLS-1$
			}
			return McpToolResult.of(new JsonObject().put("state", "none") //$NON-NLS-1$ //$NON-NLS-2$
					.put("message", "No update or install has been started.").toString()); //$NON-NLS-1$ //$NON-NLS-2$
		}
		if (ToolArguments.of(arguments).getBoolean("cancel", false)) { //$NON-NLS-1$
			boolean cancelled = Provisioning.cancel(operation);
			return McpToolResult.of(operation.toJson()
					.put("cancelRequested", cancelled) //$NON-NLS-1$
					.put("cancelNote", cancelled //$NON-NLS-1$
							? "Cancellation was requested. Work already downloaded is discarded, but an operation that had begun committing may still complete." //$NON-NLS-1$
							: "Nothing to cancel; the operation had already finished.") //$NON-NLS-1$
					.toString());
		}
		return McpToolResult.of(operation.toJson().toString());
	}
}
