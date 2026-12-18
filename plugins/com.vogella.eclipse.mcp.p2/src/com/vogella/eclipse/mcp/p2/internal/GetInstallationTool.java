package com.vogella.eclipse.mcp.p2.internal;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.eclipse.core.runtime.IProduct;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.Platform;
import org.eclipse.equinox.p2.core.IProvisioningAgent;
import org.eclipse.equinox.p2.engine.IProfile;
import org.eclipse.equinox.p2.engine.IProfileRegistry;
import org.eclipse.equinox.p2.metadata.IInstallableUnit;
import org.eclipse.equinox.p2.query.QueryUtil;
import org.osgi.framework.Bundle;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reports what is installed in this IDE and at which version.
 */
public final class GetInstallationTool implements IMcpTool {

	private static final int DEFAULT_MAX_RESULTS = 100;

	@Override
	public String getName() {
		return "eclipse_get_installation";
	}

	@Override
	public String getDescription() {
		return "Reports the product, installed feature groups with versions and the current configuration timestamp; runtime.mismatches lists bundles where what p2 records differs from what is actually running, e.g. an update not yet in effect. Read-only.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "filter":     {"type":"string","description":"Feature id or name substring; does not filter runtime.mismatches."},
				    "maxResults": {"type":"integer","default":100,"minimum":1,"maximum":2000},
				    "timestamps": {"type":"boolean","default":false,"description":"Also list the revertible configuration timestamps."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String filter = args.getString("filter");
		int maxResults = args.getInt("maxResults", DEFAULT_MAX_RESULTS, 1, 2000);
		IProvisioningAgent agent = Provisioning.agent();
		if (agent == null) {
			return McpToolResult.error("This IDE has no provisioning agent, so it cannot report its installation.");
		}
		IProfileRegistry registry = agent.getService(IProfileRegistry.class);
		if (registry == null) {
			return McpToolResult.error("This IDE has no profile registry, so it cannot report its installation.");
		}
		IProfile profile = registry.getProfile(IProfileRegistry.SELF);
		if (profile == null) {
			return McpToolResult.error(
					"This IDE has no self profile, which is normal for one started from a development launch rather than installed.");
		}

		String needle = filter == null ? null : filter.toLowerCase(Locale.ROOT);
		List<IInstallableUnit> matched = new ArrayList<>();
		int total = 0;
		for (IInstallableUnit unit : profile.query(QueryUtil.createIUGroupQuery(), monitor)) {
			total++;
			if (needle == null || contains(unit, needle)) {
				matched.add(unit);
			}
		}
		matched.sort((left, right) -> left.getId().compareToIgnoreCase(right.getId()));

		JsonArray features = new JsonArray();
		for (IInstallableUnit unit : matched) {
			if (features.size() >= maxResults) {
				break;
			}
			features.add(new JsonObject().put("id", unit.getId())
					.put("version", unit.getVersion().toString())
					.put("name", unit.getProperty(IInstallableUnit.PROP_NAME, null)));
		}

		JsonObject result = new JsonObject().put("product", product())
				.put("profile", profile.getProfileId())
				.put("currentTimestamp", Long.valueOf(profile.getTimestamp()))
				.put("total", Integer.valueOf(total))
				.put("matched", Integer.valueOf(matched.size()))
				.put("truncated", Boolean.valueOf(matched.size() > features.size()))
				.put("features", features);
		result.put("runtime", runtimeCheck(profile, monitor, maxResults));
		if (args.getBoolean("timestamps", false)) {
			JsonArray stamps = new JsonArray();
			long[] values = registry.listProfileTimestamps(IProfileRegistry.SELF);
			if (values != null) {
				for (int i = values.length - 1; i >= 0; i--) {
					stamps.add(new JsonObject().put("timestamp", Long.valueOf(values[i]))
							.put("when", new Date(values[i]).toString()));
				}
			}
			result.put("revertPoints", stamps);
		}
		return McpToolResult.of(result.toString());
	}

	/**
	 * What the framework actually started, compared against what the profile says.
	 * <p>
	 * The p2 profile is what p2 BELIEVES is installed, and it can diverge from what runs (a
	 * surrogate profile, a hot {@code eclipse_install_bundle}, a dropin, a refused bundle),
	 * so the live {@code BundleContext} decides. Bundles p2 does not know are skipped,
	 * since a dropin or hot install is legitimately outside the profile.
	 */
	private static JsonObject runtimeCheck(IProfile profile, IProgressMonitor monitor, int maxResults) {
		Bundle self = org.osgi.framework.FrameworkUtil.getBundle(GetInstallationTool.class);
		org.osgi.framework.BundleContext context = self == null ? null : self.getBundleContext();
		if (context == null) {
			return new JsonObject().put("checked", Integer.valueOf(0))
					.put("note",
							"The running bundles could not be read, so everything above is the p2 profile's view alone and nothing here confirms the IDE is running it.");
		}
		// EVERY version: an installation legitimately carries several versions of a bundle
		// (junit-jupiter-api 5 and 6), and one version per id reports false mismatches
		Map<String, java.util.Set<String>> inProfile = new java.util.HashMap<>();
		for (IInstallableUnit unit : profile.query(QueryUtil.createIUAnyQuery(), monitor)) {
			// a bundle IU carries the symbolic name as its id, so this is the join
			inProfile.computeIfAbsent(unit.getId(), id -> new java.util.HashSet<>())
					.add(unit.getVersion().toString());
		}
		JsonArray mismatches = new JsonArray();
		JsonArray notResolved = new JsonArray();
		int checked = 0;
		int diverged = 0;
		int unresolved = 0;
		for (Bundle bundle : context.getBundles()) {
			String name = bundle.getSymbolicName();
			if (name == null) {
				continue;
			}
			java.util.Set<String> expected = inProfile.get(name);
			if (expected == null) {
				continue;
			}
			// installed is not running: of two copies of a singleton only the higher version resolves
			if ((bundle.getState() & (Bundle.INSTALLED | Bundle.UNINSTALLED)) != 0) {
				unresolved++;
				if (notResolved.size() < maxResults) {
					notResolved.add(new JsonObject().put("bundle", name)
							.put("version", bundle.getVersion().toString())
							.put("location", bundle.getLocation()));
				}
				continue;
			}
			checked++;
			String running = bundle.getVersion().toString();
			if (expected.contains(running)) {
				continue;
			}
			diverged++;
			// not narrowed by the feature filter: a count whose bundle cannot be named is
			// an alarm nobody can act on
			if (mismatches.size() < maxResults) {
				List<String> versions = new ArrayList<>(expected);
				versions.sort(null);
				mismatches.add(new JsonObject().put("bundle", name)
						.put("profileSays", String.join(", ", versions))
						.put("actuallyRunning", running));
			}
		}
		JsonObject runtime = new JsonObject().put("checked", Integer.valueOf(checked))
				.put("diverged", Integer.valueOf(diverged))
				.put("agrees", Boolean.valueOf(diverged == 0))
				.put("mismatches", mismatches)
				.put("mismatchesTruncated", Boolean.valueOf(diverged > mismatches.size()));
		if (unresolved > 0) {
			runtime.put("installedNotResolved", notResolved)
					.put("installedNotResolvedTotal", Integer.valueOf(unresolved))
					.put("installedNotResolvedTruncated", Boolean.valueOf(unresolved > notResolved.size()))
					.put("installedNotResolvedNote",
							"These copies are installed in the framework but NOT resolved, so none of them is running and none was compared above. Usually a second copy of a singleton that lost to a higher version; a line left in bundles.info by an earlier bundle substitution is the common cause, and restarting with -clean does not remove it.");
		}
		if (diverged > 0) {
			runtime.put("warning",
					"THE VERSIONS ABOVE ARE NOT ALL RUNNING. %d of the %d bundles p2 knows about are running a different version than the profile records, so a feature version listed above may describe an install that never took effect. actuallyRunning is the truth; profileSays is what p2 believes. Causes: an update whose bundles were written somewhere the framework does not load from, a hot eclipse_install_bundle, a dropin, or a bundle the reconciler refused. Compare against configuration/org.eclipse.equinox.simpleconfigurator/bundles.info, and restart with -clean if bundles.info is already correct."
							.formatted(Integer.valueOf(diverged), Integer.valueOf(checked)));
		}
		return runtime;
	}

	private static boolean contains(IInstallableUnit unit, String needle) {
		if (unit.getId().toLowerCase(Locale.ROOT).contains(needle)) {
			return true;
		}
		String name = unit.getProperty(IInstallableUnit.PROP_NAME, null);
		return name != null && name.toLowerCase(Locale.ROOT).contains(needle);
	}

	/** The product this IDE runs, and the version of the bundle that defines it. */
	private static JsonObject product() {
		IProduct product = Platform.getProduct();
		if (product == null) {
			return null;
		}
		Bundle defining = product.getDefiningBundle();
		return new JsonObject().put("id", product.getId())
				.put("name", product.getName())
				.put("definingBundle", defining == null ? null : defining.getSymbolicName())
				.put("version", defining == null ? null : defining.getVersion().toString());
	}
}
