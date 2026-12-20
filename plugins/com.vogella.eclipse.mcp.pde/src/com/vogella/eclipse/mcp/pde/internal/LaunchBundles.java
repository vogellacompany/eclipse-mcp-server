package com.vogella.eclipse.mcp.pde.internal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.debug.core.ILaunchConfiguration;
import org.eclipse.osgi.service.resolver.BundleDescription;
import org.eclipse.osgi.service.resolver.BundleSpecification;
import org.eclipse.osgi.service.resolver.ExportPackageDescription;
import org.eclipse.osgi.service.resolver.GenericSpecification;
import org.eclipse.osgi.service.resolver.HostSpecification;
import org.eclipse.osgi.service.resolver.ImportPackageSpecification;
import org.eclipse.osgi.service.resolver.ResolverError;
import org.eclipse.osgi.service.resolver.State;
import org.eclipse.osgi.service.resolver.VersionConstraint;
import org.eclipse.pde.core.plugin.IPluginModelBase;
import org.eclipse.pde.core.plugin.ModelEntry;
import org.eclipse.pde.core.plugin.PluginRegistry;
import org.eclipse.pde.internal.core.FeatureModelManager;
import org.eclipse.pde.internal.core.PDECore;
import org.eclipse.pde.internal.launching.launcher.BundleLauncherHelper;
import org.eclipse.pde.internal.launching.launcher.LaunchValidationOperation;
import org.eclipse.pde.internal.launching.launcher.RequirementHelper;
import org.eclipse.pde.launching.EclipseApplicationLaunchConfiguration;
import org.eclipse.pde.launching.EquinoxLaunchConfiguration;
import org.eclipse.pde.launching.IPDELauncherConstants;

import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Computes the bundles of a PDE launch configuration and resolves them with PDE's launch validation, without launching.
 * <p>
 * All use of internal PDE launching API is in this class.
 */
@SuppressWarnings("restriction")
final class LaunchBundles {

	static final String ECLIPSE_APPLICATION = "org.eclipse.pde.ui.RuntimeWorkbench";

	static final String OSGI_FRAMEWORK = IPDELauncherConstants.OSGI_CONFIGURATION_TYPE;

	private static final String FRAMEWORK_BUNDLE = "org.eclipse.osgi";

	/** PDE adds org.eclipse.osgi only for this framework; a contributed one has its own launch delegate. */
	private static final String EQUINOX_FRAMEWORK = "org.eclipse.pde.ui.EquinoxFramework";

	private static final int MAX_NAMES = 5;

	static {
		// the delegates register their application requirements in their static initializers
		new EclipseApplicationLaunchConfiguration();
		new EquinoxLaunchConfiguration();
	}

	private LaunchBundles() {
	}

	/** Exposes the resolver state, which PDE keeps to its subclasses. */
	private static final class Validation extends LaunchValidationOperation {

		Validation(ILaunchConfiguration configuration, Set<IPluginModelBase> models) {
			super(configuration, models);
		}

		State state() {
			return getState();
		}
	}

	static JsonObject validate(ILaunchConfiguration configuration, int maxResults, IProgressMonitor monitor)
			throws CoreException {
		boolean osgi = OSGI_FRAMEWORK.equals(configuration.getType().getIdentifier());
		boolean useDefault = !osgi && configuration.getAttribute(IPDELauncherConstants.USE_DEFAULT, true);
		boolean features = !useDefault && configuration.getAttribute(IPDELauncherConstants.USE_CUSTOM_FEATURES, false);
		boolean automaticAdd = !useDefault && !features
				&& configuration.getAttribute(IPDELauncherConstants.AUTOMATIC_ADD, true);

		// what the tab's Validate button resolves
		Map<IPluginModelBase, String> bundles = BundleLauncherHelper.getMergedBundleMap(configuration, osgi);
		Validation validation = run(configuration, bundles.keySet(), monitor);

		JsonObject json = new JsonObject().put("name", configuration.getName())
				.put("type", osgi ? "OSGi Framework" : "Eclipse Application")
				.put("selection", useDefault ? "all" : features ? "features" : "plug-ins")
				.put("bundleCount", bundles.size())
				.put("workspaceBundleCount",
						bundles.keySet().stream().filter(model -> model.getUnderlyingResource() != null).count());
		List<String> requirements = osgi ? List.of() : missingRequirements(configuration, validation.state());
		Map<Object, Object[]> errors = validation.getInput();
		json.put("resolves", !bundles.isEmpty() && errors.isEmpty() && requirements.isEmpty());
		if (bundles.isEmpty()) {
			json.put("note", "The configuration selects no bundle at all.");
		}
		if (!osgi) {
			putStrings(json, "missingRequirements", requirements, maxResults);
		}
		putUnresolved(json, errors, validation.state(), maxResults);
		if (!useDefault) {
			putConfigured(json, configuration, features, bundles.keySet(), maxResults);
			json.put("automaticIncludeRequirements",
					configuration.getAttribute(IPDELauncherConstants.AUTOMATIC_INCLUDE_REQUIREMENTS, features));
		}
		if (!useDefault && !features) {
			json.put("automaticAdd", automaticAdd);
			if (automaticAdd) {
				Set<String> selected = ids(entries(configuration, IPDELauncherConstants.SELECTED_WORKSPACE_BUNDLES,
						osgi ? IPDELauncherConstants.WORKSPACE_BUNDLES : IPDELauncherConstants.SELECTED_WORKSPACE_PLUGINS));
				putStrings(json, "addedByAutomaticAdd", bundles.keySet().stream()
						.filter(model -> model.getUnderlyingResource() != null)
						.map(model -> model.getPluginBase().getId()).filter(id -> id != null && !selected.contains(id)).sorted()
						.toList(), maxResults);
			}
		}
		if (osgi) {
			putLaunchAdditions(json, configuration, bundles, maxResults, monitor);
		}
		return json;
	}

	private static Validation run(ILaunchConfiguration configuration, Set<IPluginModelBase> models,
			IProgressMonitor monitor) throws CoreException {
		Validation validation = new Validation(configuration, models);
		validation.run(monitor);
		return validation;
	}

	/** The application and product plug-ins an Eclipse Application needs, worded as PDE's dialog does. */
	private static List<String> missingRequirements(ILaunchConfiguration configuration, State state)
			throws CoreException {
		return RequirementHelper.getApplicationLaunchRequirements(configuration).stream()
				.filter(id -> state.getBundle(id, null) == null).map(id -> id + " is missing").toList();
	}

	/** An OSGi launch adds the framework bundle itself, which the Validate button does not. */
	private static void putLaunchAdditions(JsonObject json, ILaunchConfiguration configuration,
			Map<IPluginModelBase, String> configured, int maxResults, IProgressMonitor monitor) throws CoreException {
		if (!EQUINOX_FRAMEWORK.equals(configuration.getAttribute(IPDELauncherConstants.OSGI_FRAMEWORK_ID, EQUINOX_FRAMEWORK))) {
			return;
		}
		Map<IPluginModelBase, String> launched = new LinkedHashMap<>(configured);
		if (!RequirementHelper.addApplicationLaunchRequirements(List.of(FRAMEWORK_BUNDLE), configuration, launched)) {
			json.put("launchNote", "Neither the target nor the workspace has org.eclipse.osgi, so PDE refuses the launch.");
			return;
		}
		List<String> added = launched.keySet().stream().filter(model -> !configured.containsKey(model))
				.map(model -> model.getPluginBase().getId()).toList();
		if (added.isEmpty()) {
			return;
		}
		Validation validation = run(configuration, launched.keySet(), monitor);
		Map<Object, Object[]> errors = validation.getInput();
		JsonObject atLaunch = new JsonObject().put("resolves", errors.isEmpty());
		putUnresolved(atLaunch, errors, validation.state(), maxResults);
		putStrings(json, "addedAtLaunch", added, maxResults);
		json.put("atLaunch", atLaunch)
				.put("launchNote",
						"The configuration does not select these bundles; PDE adds them when it launches. atLaunch is the resolution with them.");
	}

	private static void putUnresolved(JsonObject json, Map<Object, Object[]> errors, State state, int maxResults) {
		List<Map.Entry<BundleDescription, Object[]>> failed = errors.entrySet().stream()
				.filter(entry -> entry.getKey() instanceof BundleDescription)
				.map(entry -> Map.entry((BundleDescription) entry.getKey(), entry.getValue()))
				.sorted(Comparator.comparing(entry -> String.valueOf(entry.getKey().getSymbolicName()))).toList();
		JsonArray unresolved = new JsonArray();
		for (Map.Entry<BundleDescription, Object[]> entry : failed.subList(0, Math.min(maxResults, failed.size()))) {
			BundleDescription bundle = entry.getKey();
			List<String> constraints = Arrays.stream(entry.getValue()).map(LaunchBundles::describe).sorted().toList();
			JsonObject row = new JsonObject().put("bundle", bundle.getSymbolicName())
					.put("version", String.valueOf(bundle.getVersion()))
					.put("location", bundle.getLocation());
			putStrings(row, "constraints", constraints, maxResults);
			unresolved.add(row);
		}
		json.put("unresolved", unresolved).put("unresolvedTotal", failed.size())
				.put("unresolvedTruncated", failed.size() > unresolved.size());
		putRootCauses(json, failed.stream().map(Map.Entry::getKey).filter(bundle -> !bundle.isResolved())
				.toArray(BundleDescription[]::new), state, maxResults);
	}

	/** The constraints no bundle of the launch can satisfy, as opposed to those that fail only because another bundle did. */
	private static void putRootCauses(JsonObject json, BundleDescription[] unresolved, State state, int maxResults) {
		Map<String, VersionConstraint> constraints = new LinkedHashMap<>();
		Map<String, Set<String>> requiredBy = new LinkedHashMap<>();
		if (unresolved.length > 0) {
			for (VersionConstraint leaf : state.getStateHelper().getUnsatisfiedLeaves(unresolved)) {
				String text = leaf.toString();
				constraints.put(text, leaf);
				requiredBy.computeIfAbsent(text, key -> new LinkedHashSet<>()).add(leaf.getBundle().getSymbolicName());
			}
		}
		List<String> sorted = constraints.keySet().stream()
				.sorted(Comparator.<String>comparingInt(text -> -requiredBy.get(text).size())
						.thenComparing(Comparator.naturalOrder()))
				.toList();
		JsonArray causes = new JsonArray();
		for (String text : sorted.subList(0, Math.min(maxResults, sorted.size()))) {
			JsonObject cause = new JsonObject().put("constraint", text);
			putStrings(cause, "requiredBy", requiredBy.get(text).stream().sorted().toList(), MAX_NAMES);
			putStrings(cause, "providedBy", providers(constraints.get(text)), MAX_NAMES);
			causes.add(cause);
		}
		json.put("rootCauses", causes).put("rootCausesTotal", sorted.size())
				.put("rootCausesTruncated", sorted.size() > causes.size());
	}

	/** The bundles of the workspace and target that could satisfy the constraint. */
	private static List<String> providers(VersionConstraint constraint) {
		Set<String> names = new LinkedHashSet<>();
		for (IPluginModelBase model : PluginRegistry.getActiveModels(true)) {
			BundleDescription bundle = model.getBundleDescription();
			if (bundle == null) {
				continue;
			}
			boolean provides = switch (constraint) {
				case ImportPackageSpecification imported -> {
					boolean exports = false;
					for (ExportPackageDescription export : bundle.getExportPackages()) {
						exports |= imported.isSatisfiedBy(export);
					}
					yield exports;
				}
				case BundleSpecification required -> required.isSatisfiedBy(bundle);
				case HostSpecification host -> host.isSatisfiedBy(bundle);
				case GenericSpecification generic -> Arrays.stream(bundle.getGenericCapabilities())
						.anyMatch(generic::isSatisfiedBy);
				default -> false;
			};
			if (provides) {
				names.add(bundle.getSymbolicName());
			}
		}
		return names.stream().sorted().toList();
	}

	private static String describe(Object error) {
		if (error instanceof ResolverError resolverError) {
			return resolverError.toString();
		}
		if (error instanceof org.eclipse.core.runtime.IStatus status) {
			return Arrays.stream(status.getChildren()).map(org.eclipse.core.runtime.IStatus::getMessage)
					.collect(Collectors.joining(", ", status.getMessage() + ": ", ""));
		}
		return String.valueOf(error);
	}

	/** The configured entries PDE leaves out of the launch without saying so. */
	private static void putConfigured(JsonObject json, ILaunchConfiguration configuration, boolean features,
			Set<IPluginModelBase> launched, int maxResults) throws CoreException {
		boolean osgi = OSGI_FRAMEWORK.equals(configuration.getType().getIdentifier());
		Set<String> launchedIds = launched.stream().map(model -> model.getPluginBase().getId())
				.collect(Collectors.toSet());
		List<JsonObject> missing = new ArrayList<>();
		List<JsonObject> leftOut = new ArrayList<>();
		if (features) {
			for (String entry : configuration.getAttribute(IPDELauncherConstants.SELECTED_FEATURES, Set.of())) {
				String id = entry.split(":", 2)[0];
				FeatureModelManager manager = PDECore.getDefault().getFeatureModelManager();
				if (Stream.of(manager.getWorkspaceModels(), manager.getExternalModels()).flatMap(Arrays::stream)
						.noneMatch(model -> id.equals(model.getFeature().getId()))) {
					missing.add(configured(id, "feature"));
				}
			}
			for (String entry : configuration.getAttribute(IPDELauncherConstants.ADDITIONAL_PLUGINS, Set.of())) {
				String[] data = entry.split(":");
				if (data.length > 3 && Boolean.parseBoolean(data[3])) {
					check(data[0], "additional plug-in", launchedIds, missing, leftOut);
				}
			}
		} else {
			// with automaticAdd PDE reads the deselected set, so the selected one may be stale
			if (!configuration.getAttribute(IPDELauncherConstants.AUTOMATIC_ADD, true)) {
				for (String id : ids(entries(configuration, IPDELauncherConstants.SELECTED_WORKSPACE_BUNDLES,
						osgi ? IPDELauncherConstants.WORKSPACE_BUNDLES
								: IPDELauncherConstants.SELECTED_WORKSPACE_PLUGINS))) {
					check(id, "workspace", launchedIds, missing, leftOut);
				}
			}
			for (String id : ids(entries(configuration, IPDELauncherConstants.SELECTED_TARGET_BUNDLES,
					osgi ? IPDELauncherConstants.TARGET_BUNDLES : IPDELauncherConstants.SELECTED_TARGET_PLUGINS))) {
				check(id, "target", launchedIds, missing, leftOut);
			}
		}
		putObjects(json, "missingBundles", missing, maxResults);
		putObjects(json, "leftOutBundles", leftOut, maxResults);
	}

	private static void check(String id, String configuredAs, Set<String> launchedIds, List<JsonObject> missing,
			List<JsonObject> leftOut) {
		if (launchedIds.contains(id)) {
			return;
		}
		ModelEntry entry = PluginRegistry.findEntry(id);
		if (entry == null || !entry.hasWorkspaceModels() && !entry.hasExternalModels()) {
			missing.add(configured(id, configuredAs));
			return;
		}
		JsonArray availableIn = new JsonArray();
		if (entry.hasWorkspaceModels()) {
			availableIn.add("workspace");
		}
		if (entry.hasExternalModels()) {
			availableIn.add("target");
		}
		leftOut.add(configured(id, configuredAs).put("availableIn", availableIn));
	}

	private static JsonObject configured(String id, String configuredAs) {
		return new JsonObject().put("id", id).put("configuredAs", configuredAs);
	}

	private static Set<String> entries(ILaunchConfiguration configuration, String attribute, String legacy)
			throws CoreException {
		if (configuration.hasAttribute(attribute)) {
			return configuration.getAttribute(attribute, Set.of());
		}
		String joined = configuration.getAttribute(legacy, "");
		return joined.isBlank() ? Set.of() : new LinkedHashSet<>(List.of(joined.split(",")));
	}

	/** The symbolic names of entries written as {@code id*version@level:autostart}. */
	private static Set<String> ids(Set<String> entries) {
		return entries.stream().map(entry -> entry.split("[@*]", 2)[0].strip()).filter(id -> !id.isEmpty()).sorted()
				.collect(Collectors.toCollection(LinkedHashSet::new));
	}

	private static void putStrings(JsonObject json, String name, List<String> values, int maxResults) {
		JsonArray array = new JsonArray();
		values.stream().limit(maxResults).forEach(array::add);
		json.put(name, array).put(name + "Total", values.size())
				.put(name + "Truncated", values.size() > array.size());
	}

	private static void putObjects(JsonObject json, String name, List<JsonObject> values, int maxResults) {
		JsonArray array = new JsonArray();
		values.stream().limit(maxResults).forEach(array::add);
		json.put(name, array).put(name + "Total", values.size())
				.put(name + "Truncated", values.size() > array.size());
	}
}
