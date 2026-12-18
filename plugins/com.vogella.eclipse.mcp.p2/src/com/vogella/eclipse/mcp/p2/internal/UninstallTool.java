package com.vogella.eclipse.mcp.p2.internal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.equinox.p2.core.IProvisioningAgent;
import org.eclipse.equinox.p2.engine.IProfile;
import org.eclipse.equinox.p2.engine.IProfileRegistry;
import org.eclipse.equinox.p2.engine.IProvisioningPlan;
import org.eclipse.equinox.p2.metadata.IInstallableUnit;
import org.eclipse.equinox.p2.metadata.Version;
import org.eclipse.equinox.p2.operations.ProvisioningJob;
import org.eclipse.equinox.p2.operations.ProvisioningSession;
import org.eclipse.equinox.p2.operations.UninstallOperation;
import org.eclipse.equinox.p2.query.IQueryable;
import org.eclipse.equinox.p2.query.QueryUtil;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Removes an installed unit from the running IDE through p2.
 */
public final class UninstallTool implements IMcpTool {

	private static final int DEFAULT_MAX_RESULTS = 100;

	private static final Comparator<IInstallableUnit> BY_ID_AND_VERSION = Comparator
			.comparing(IInstallableUnit::getId).thenComparing(unit -> unit.getVersion().toString());

	@Override
	public String getName() {
		return "eclipse_uninstall";
	}

	@Override
	public String getDescription() {
		return "UNINSTALLS SOFTWARE FROM THE RUNNING INSTALLATION; DRY RUN unless dryRun is false. The dry run shows everything the plan would remove, often more than the named unit. THE REMOVAL IS NOT IN EFFECT UNTIL THE IDE RESTARTS.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "required": ["unit"],
				  "properties": {
				    "unit":       {"type":"string","description":"Installed unit id, usually ending in .feature.group."},
				    "version":    {"type":"string","description":"Needed when several versions are installed."},
				    "dryRun":     {"type":"boolean","default":true},
				    "maxResults": {"type":"integer","default":100,"minimum":1,"maximum":2000,"description":"Additions and removals listed."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String unitId = args.getString("unit");
		if (unitId == null) {
			return McpToolResult.error(
					"Give the 'unit' to uninstall, the installable unit id eclipse_get_installation reports.");
		}
		int maxResults = args.getInt("maxResults", DEFAULT_MAX_RESULTS, 1, 2000);
		IProvisioningAgent agent = Provisioning.agent();
		if (agent == null) {
			return McpToolResult.error("No p2 provisioning agent is available, so nothing can be uninstalled.");
		}
		Version version = null;
		String versionText = args.getString("version");
		if (versionText != null) {
			try {
				version = Version.create(versionText);
			} catch (IllegalArgumentException e) {
				return McpToolResult.error("'%s' is not a valid version.".formatted(versionText));
			}
		}
		List<IInstallableUnit> installed = installed(agent, unitId, version);
		if (installed.isEmpty()) {
			return McpToolResult.error(("Refused: no unit '%s'%s is installed in this IDE, so there is nothing to "
					+ "uninstall and nothing was changed. eclipse_get_installation lists what is installed.")
					.formatted(unitId, version == null ? "" : " at version " + version));
		}
		if (version == null && installed.size() > 1) {
			return McpToolResult.error(
					"Refused: %s versions of '%s' are installed (%s), so nothing was changed. Name the exact 'version' to remove."
							.formatted(installed.size(), unitId, versionsOf(installed)));
		}

		UninstallOperation operation = new UninstallOperation(new ProvisioningSession(agent), installed);
		IStatus resolution = operation.resolveModal(monitor);
		if (resolution.getSeverity() == IStatus.ERROR) {
			return McpToolResult.error(ResolutionStatuses.failure("The uninstall could not be resolved", resolution));
		}
		IProvisioningPlan plan = operation.getProvisioningPlan();
		CappedList changes = capped(units(plan == null ? null : plan.getRemovals()),
				units(plan == null ? null : plan.getAdditions()), maxResults);

		if (args.getBoolean("dryRun", true)) {
			return McpToolResult.of(Provisioning
					.record("uninstall", "dryRun",
							"Nothing was changed. This is what would be removed; pass dryRun false to apply it. A removal takes effect on the next IDE restart.",
							changes.listed())
					.toJson()
					.put("total", Integer.valueOf(changes.total()))
					.put("truncated", Boolean.valueOf(changes.truncated()))
					.toString());
		}
		// an uninstall downloads nothing, so trust prompts should never fire here;
		// HeadlessTrust stays installed for the apply anyway and records a refusal
		// if p2 asks anything, so a surprise surfaces instead of blocking
		HeadlessTrust trust = new HeadlessTrust(false);
		HeadlessTrust.install(agent, trust);
		ProvisioningJob job = operation.getProvisioningJob(null);
		if (job == null) {
			HeadlessTrust.restore(agent, trust);
			return McpToolResult.error("p2 produced no provisioning job for the resolved uninstall.");
		}
		Provisioning.Operation handle = Provisioning.start("uninstall", tracked -> {
			Provisioning.setChanges(tracked, changes.listed(), changes.total(), changes.truncated());
			return job;
		});
		Provisioning.onFinished(handle, () -> {
			Provisioning.setTrust(handle, trust, false);
			HeadlessTrust.restore(agent, trust);
		});
		return McpToolResult.of(handle.toJson().toString());
	}

	private static JsonObject change(String kind, IInstallableUnit unit) {
		return new JsonObject().put("change", kind).put("unit", unit.getId())
				.put("version", unit.getVersion().toString());
	}

	private static CappedList capped(List<IInstallableUnit> removed, List<IInstallableUnit> added, int maxResults) {
		List<JsonObject> entries = new ArrayList<>();
		removed.forEach(unit -> entries.add(change("removed", unit)));
		added.forEach(unit -> entries.add(change("added", unit)));
		return CappedList.cap(entries, maxResults);
	}

	private static List<IInstallableUnit> installed(IProvisioningAgent agent, String unitId, Version version) {
		IProfileRegistry registry = agent.getService(IProfileRegistry.class);
		IProfile profile = registry == null ? null : registry.getProfile(IProfileRegistry.SELF);
		if (profile == null) {
			return List.of();
		}
		List<IInstallableUnit> found = new ArrayList<>();
		profile.query(QueryUtil.createIUQuery(unitId), null).forEach(found::add);
		if (version != null) {
			found.removeIf(unit -> !unit.getVersion().equals(version));
		}
		found.sort(BY_ID_AND_VERSION);
		return found;
	}

	private static String versionsOf(List<IInstallableUnit> units) {
		List<String> texts = new ArrayList<>();
		for (IInstallableUnit unit : units) {
			texts.add(unit.getVersion().toString());
		}
		return String.join(", ", texts);
	}

	/** The units of a plan side, sorted for a stable answer. */
	private static List<IInstallableUnit> units(IQueryable<IInstallableUnit> queryable) {
		List<IInstallableUnit> units = new ArrayList<>();
		if (queryable != null) {
			queryable.query(QueryUtil.ALL_UNITS, null).forEach(units::add);
		}
		units.sort(BY_ID_AND_VERSION);
		return units;
	}
}
