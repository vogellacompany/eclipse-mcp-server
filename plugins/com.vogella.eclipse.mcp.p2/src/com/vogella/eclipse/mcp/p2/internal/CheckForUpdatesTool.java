package com.vogella.eclipse.mcp.p2.internal;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.equinox.p2.core.IProvisioningAgent;
import org.eclipse.equinox.p2.operations.ProvisioningSession;
import org.eclipse.equinox.p2.operations.Update;
import org.eclipse.equinox.p2.operations.UpdateOperation;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/** Reports which installed units have updates, changing nothing. */
public final class CheckForUpdatesTool implements IMcpTool {

	private static final int DEFAULT_MAX_RESULTS = 200;

	@Override
	public String getName() {
		return "eclipse_check_for_updates";
	}

	@Override
	public String getDescription() {
		return "Reports installed units with an available update, versions and repository. Changes nothing.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "units":   {"type":"array","items":{"type":"string"},"description":"Installed unit ids; omit for all."},
				    "refresh": {"type":"boolean","default":true,"description":"Re-read repository metadata; false may give stale results."},
				    "maxResults": {"type":"integer","default":200,"minimum":1,"maximum":2000}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		IProvisioningAgent agent = Provisioning.agent();
		if (agent == null) {
			return McpToolResult.error(
					"No p2 provisioning agent is available. This IDE was probably not installed through p2, so it cannot update itself.");
		}
		ToolArguments args = ToolArguments.of(arguments);
		boolean refresh = args.getBoolean("refresh", true);
		int maxResults = args.getInt("maxResults", DEFAULT_MAX_RESULTS, 1, 2000);
		List<String> unitIds = Provisioning.stringList(arguments, "units");
		var units = Provisioning.installedUnits(agent, unitIds);
		if (!unitIds.isEmpty() && units.isEmpty()) {
			return McpToolResult.error("None of %s is installed, so there is nothing to check.".formatted(unitIds));
		}
		// scoped only when units were named: narrowing a broad question silently would
		// be the same class of mistake as reporting a stale cache as up to date
		URI[] locations = units.isEmpty() ? null : Provisioning.sourcesFor(agent, units, monitor);
		Set<String> unread = new LinkedHashSet<>();
		JsonArray repositories = Provisioning.describeRepositories(agent, refresh, locations, unread, monitor);
		UpdateOperation operation = units.isEmpty() ? new UpdateOperation(new ProvisioningSession(agent))
				: new UpdateOperation(new ProvisioningSession(agent), units);
		operation.setProvisioningContext(Provisioning.scope(agent, locations));
		IStatus status = operation.resolveModal(monitor);
		JsonObject result = new JsonObject().put("resolution", status.isOK() ? "ok" : status.getMessage());
		List<JsonObject> entries = new ArrayList<>();
		Update[] possible = operation.getPossibleUpdates();
		boolean widened = false;
		if (locations != null && (possible == null || possible.length == 0)) {
			// the scope was the repositories holding the installed version, and an
			// update lives somewhere else by definition
			operation = Provisioning.widenToAllRepositories(agent, units, unread, monitor);
			status = operation.resolveModal(monitor);
			result.put("resolution", status.isOK() ? "ok" : status.getMessage());
			widened = true;
			possible = operation.getPossibleUpdates();
		}
		if (possible != null) {
			for (Update update : possible) {
				entries.add(new JsonObject().put("unit", update.toUpdate.getId())
						.put("fromVersion", update.toUpdate.getVersion().toString())
						.put("toVersion", update.replacement.getVersion().toString())
						.put("name", update.replacement.getProperty("org.eclipse.equinox.p2.name", null)));
			}
		}
		CappedList capped = CappedList.cap(entries, maxResults);
		JsonArray updates = capped.listed();
		result.put("metadataRefreshed", refresh)
				.put("scopedToUnits", unitIds.isEmpty() ? null : String.join(", ", unitIds))
				.put("widenedToAllRepositories", Boolean.valueOf(widened));
		if (widened) {
			result.put("scopeNote",
					"Scoping to the repositories that can supply the named units found nothing, so every enabled repository was searched instead. That scope is where the INSTALLED version lives, and an update is published somewhere else: with a composite whose child location changes per release, the child the current version came from is the one that will never hold a newer one.");
		}
		if (!unread.isEmpty()) {
			result.put("unreadRepositories", JsonArray.of(unread));
		}
		if (capped.total() == 0 && !refresh) {
			result.put("caveat",
					"Nothing was found, but the repository metadata was read from p2's cache rather than from the network, so a newly published build would not be visible. Run again with refresh true before concluding that this IDE is current.");
		}
		return McpToolResult.of(result.put("total", Integer.valueOf(capped.total()))
				.put("truncated", Boolean.valueOf(capped.truncated()))
				.put("updates", updates)
				.put("configuredRepositories", repositories)
				.toString());
	}
}
