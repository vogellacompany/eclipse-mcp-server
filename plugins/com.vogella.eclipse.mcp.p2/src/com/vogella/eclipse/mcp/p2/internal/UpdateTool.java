package com.vogella.eclipse.mcp.p2.internal;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.equinox.p2.core.IProvisioningAgent;
import org.eclipse.equinox.p2.metadata.IInstallableUnit;
import org.eclipse.equinox.p2.operations.ProvisioningSession;
import org.eclipse.equinox.p2.operations.Update;
import org.eclipse.equinox.p2.operations.UpdateOperation;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/** Applies available updates to the running IDE. */
public final class UpdateTool implements IMcpTool {

	private static final int DEFAULT_MAX_RESULTS = 200;

	@Override
	public String getName() {
		return "eclipse_update";
	}

	@Override
	public String getDescription() {
		return "Updates installed units from the configured repositories. MODIFIES THE INSTALLATION; DRY RUN unless dryRun is false. Returns an operationId to poll with eclipse_get_provisioning_status. The answer names the previous configuration, to revert via Help > About > Installation Details.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "acknowledgeSelfUpdate": {"type":"boolean","default":false,"description":"Required to update the MCP server itself, which can leave the IDE without a server."},
				    "units":          {"type":"array","items":{"type":"string"},"description":"Installed unit ids; omit for all."},
				    "dryRun":         {"type":"boolean","default":true},
				    "refresh":        {"type":"boolean","default":true,"description":"Re-read repository metadata first."},
				    "trustUnsigned":  {"type":"boolean","default":true,"description":"Accept unsigned or untrusted content (reported); false refuses it."},
				    "wait":           {"type":"boolean","default":false,"description":"Wait for the job."},
				    "timeoutSeconds": {"type":"integer","default":25,"minimum":1,"maximum":3600,"description":"Wait limit when wait is true."},
				    "maxResults":     {"type":"integer","default":200,"minimum":1,"maximum":2000,"description":"Caps the listed changes only; every update is still installed."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		int maxResults = args.getInt("maxResults", DEFAULT_MAX_RESULTS, 1, 2000);
		IProvisioningAgent agent = Provisioning.agent();
		if (agent == null) {
			return McpToolResult.error("No p2 provisioning agent is available, so this IDE cannot update itself.");
		}
		// refresh first for the same reason as the check tool: without it the update
		// resolves against cached metadata and finds nothing to apply
		List<String> unitIds = Provisioning.stringList(arguments, "units");
		var units = Provisioning.installedUnits(agent, unitIds);
		if (!unitIds.isEmpty() && units.isEmpty()) {
			return McpToolResult.error("None of %s is installed, so there is nothing to update.".formatted(unitIds));
		}
		URI[] locations = units.isEmpty() ? null : Provisioning.sourcesFor(agent, units, monitor);
		Set<String> unread = new LinkedHashSet<>();
		Provisioning.describeRepositories(agent, args.getBoolean("refresh", true), locations, unread, monitor);
		UpdateOperation operation = units.isEmpty() ? new UpdateOperation(new ProvisioningSession(agent))
				: new UpdateOperation(new ProvisioningSession(agent), units);
		operation.setProvisioningContext(Provisioning.scope(agent, locations));
		IStatus resolution = operation.resolveModal(monitor);
		Update[] possible = operation.getPossibleUpdates();
		if (locations != null && (possible == null || possible.length == 0)) {
			// the scope was the repositories holding the installed version, and an
			// update lives somewhere else by definition
			operation = Provisioning.widenToAllRepositories(agent, units, unread, monitor);
			resolution = operation.resolveModal(monitor);
			possible = operation.getPossibleUpdates();
		}
		if (resolution.getSeverity() == IStatus.CANCEL) {
			return McpToolResult.error("The search for updates was cancelled before it ended. Nothing was changed.");
		}
		// a resolution that failed finds no updates either, and must not read as up to date
		if ((possible == null || possible.length == 0) && resolution.getSeverity() == IStatus.ERROR) {
			return McpToolResult.error(ResolutionStatuses.failure("The update could not be resolved", resolution));
		}
		if (possible == null || possible.length == 0) {
			return nothingFound(unread,
					"No update was found. Every enabled repository was searched, not only the one the installed version came from.");
		}
		if (!unitIds.isEmpty()) {
			// Constructing the operation with the units restricts what is examined but
			// not what is selected: without setSelectedUpdates p2 applies every update
			// it found, which once updated a whole SDK when one feature was named.
			List<Update> wanted = newestPerUnit(possible, unitIds);
			if (wanted.isEmpty()) {
				return nothingFound(unread, "No update is available for %s.".formatted(unitIds));
			}
			operation.setSelectedUpdates(wanted.toArray(Update[]::new));
			resolution = operation.resolveModal(monitor);
		}
		// p2 lists every newer version as possible and applies only the selected ones
		possible = operation.getSelectedUpdates();
		if (!resolution.isOK() && resolution.getSeverity() == IStatus.ERROR) {
			return McpToolResult.error(ResolutionStatuses.failure("The update could not be resolved", resolution));
		}
		List<JsonObject> entries = new ArrayList<>();
		List<String> unexpected = new ArrayList<>();
		for (Update update : possible) {
			entries.add(new JsonObject().put("unit", update.toUpdate.getId())
					.put("fromVersion", update.toUpdate.getVersion().toString())
					.put("toVersion", update.replacement.getVersion().toString()));
			if (!unitIds.isEmpty() && !unitIds.contains(update.toUpdate.getId())) {
				unexpected.add(update.toUpdate.getId());
			}
		}
		CappedList capped = CappedList.cap(entries, maxResults);
		JsonArray changes = capped.listed();
		// last line of defence: never install something the caller did not name
		if (!unexpected.isEmpty()) {
			return McpToolResult.error(
					"Refused: the resolution wants to update %s, which you did not ask for. Only %s was named. Nothing was changed."
							.formatted(unexpected, unitIds));
		}
		List<String> roots = new ArrayList<>();
		for (Update update : possible) {
			roots.add(update.toUpdate.getId());
		}
		JsonObject planned = PlanEffects.of(operation.getProvisioningPlan(), roots).json();
		JsonObject plan = planned == null ? new JsonObject() : planned;
		List<String> self = selfUpdates(possible);
		if (!self.isEmpty() && !args.getBoolean("acknowledgeSelfUpdate", false)) {
			return McpToolResult.error(
					"Refused: %s is the MCP server itself, so applying this stops the bundle answering you while it does it. Nothing was changed. That is not merely a dropped connection: the provisioning job runs inside the bundles being replaced, so if anything goes wrong there is nothing left running to finish the update or to report why, and the IDE is then left with no server and no way to reach it except a restart by hand at the machine. Pass acknowledgeSelfUpdate true to accept that, and only when somebody can restart Eclipse if it does not come back."
							.formatted(self));
		}
		if (args.getBoolean("dryRun", true)) {
			Provisioning.Operation dry = Provisioning.record("update", "dryRun",
					"Nothing was changed. This is what would be updated; pass dryRun false to apply it. plan lists the other installed units it would replace, remove or add a second version beside.",
					changes, capped.total(), capped.truncated());
			Provisioning.setPlan(dry, plan);
			return McpToolResult.of(dry.toJson().toString());
		}
		Provisioning.Operation handle = Provisioning.apply(agent, operation, "update",
				args.getBoolean("trustUnsigned", true), tracked -> {
					Provisioning.setChanges(tracked, changes, capped.total(), capped.truncated());
					Provisioning.setPlan(tracked, plan);
				});
		if (handle == null) {
			return McpToolResult.error("p2 produced no provisioning job for the resolved update.");
		}
		return McpToolResult.of(Provisioning.answer(handle, args).toString());
	}

	private static McpToolResult nothingFound(Set<String> unread, String message) {
		JsonObject answer = Provisioning.record("update", "nothingFound", message, new JsonArray(), 0, false).toJson();
		if (!unread.isEmpty()) {
			answer.put("unreadRepositories", JsonArray.of(unread)).put("unreadNote",
					"These repositories could not be read, so an update may exist there.");
		}
		return McpToolResult.of(answer.toString());
	}

	/**
	 * The newest update for each installed unit named in {@code unitIds}.
	 * <p>
	 * p2 lists every newer version as a possible update, and selecting more than one
	 * for the same unit fails to resolve because only one version can be installed.
	 */
	public static List<Update> newestPerUnit(Update[] possible, List<String> unitIds) {
		Set<String> named = Set.copyOf(unitIds);
		Map<IInstallableUnit, Update> newest = new LinkedHashMap<>();
		for (Update update : possible) {
			if (named.contains(update.toUpdate.getId())) {
				newest.merge(update.toUpdate, update, (kept, other) -> other.replacement.getVersion()
						.compareTo(kept.replacement.getVersion()) > 0 ? other : kept);
			}
		}
		return new ArrayList<>(newest.values());
	}

	/**
	 * The units in this update that are the server itself.
	 * <p>
	 * A self update stops the bundle serving the request and can lose its own driver half way,
	 * leaving an IDE with no server and no way in.
	 */
	private static List<String> selfUpdates(Update[] updates) {
		List<String> self = new ArrayList<>();
		for (Update update : updates) {
			String id = update.toUpdate.getId();
			if (id.startsWith("com.vogella.eclipse.mcp")) {
				self.add(id);
			}
		}
		return self;
	}
}
