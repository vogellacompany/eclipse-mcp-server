package com.vogella.eclipse.mcp.ide.internal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IConfigurationElement;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.Platform;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.ILaunchConfiguration;
import org.eclipse.debug.core.ILaunchConfigurationType;
import org.eclipse.debug.core.ILaunchListener;
import org.eclipse.debug.core.ILaunchManager;
import org.eclipse.debug.ui.IDebugUIConstants;
import org.eclipse.debug.ui.ILaunchShortcut;
import org.eclipse.debug.ui.ILaunchShortcut2;
import org.eclipse.jface.viewers.StructuredSelection;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.CompileErrorPrompt;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.LaunchDialogs;
import com.vogella.eclipse.mcp.core.LaunchOptions;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;
import com.vogella.eclipse.mcp.ui.internal.SelectionTools;
import com.vogella.eclipse.mcp.ui.internal.UiThread;

/** Invokes a Run As or Debug As shortcut with resources named by the caller. */
public final class LaunchShortcutTool implements IMcpTool {

	/** JDT's VM arguments attribute, which PDE's launches use too; this bundle does not require JDT. */
	private static final String VM_ARGUMENTS = "org.eclipse.jdt.launching.VM_ARGUMENTS";

	private static final String EXTENSION_POINT = "org.eclipse.debug.ui.launchShortcuts";

	// PDE's ids, spelled out so the bundle does not require PDE
	private static final String ECLIPSE_APPLICATION = "org.eclipse.pde.ui.RuntimeWorkbench";

	private static final String PRODUCT_FILE = "productFile";

	@Override
	public String getName() {
		return "eclipse_run_launch_shortcut";
	}

	@Override
	public String getDescription() {
		return "Invokes a Run As or Debug As shortcut on workspace paths or projects, creating a launch configuration if none is saved. RUNS PROJECT CODE when dryRun is false; the default is a dry run. Pick one shortcut by shortcutId, label or launchConfigurationTypeId. Agents and code-loading options in a saved configuration the shortcut may reuse are refused unless allowAdvancedOptions; a shortcut that declares no configuration type is not checked. With recreateFromProduct, saved configurations of the .product file are DELETED first. A blocking dialog is reported as dialogOpen with 'dialogs'. Answer it with eclipse_dismiss_dialog. Stop a debug mode launch with eclipse_debug_control action terminate.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "elements": {"type":"array","items":{"type":"string"},"description":"Workspace paths or project names to select."},
				    "mode": {"type":"string","enum":["run","debug"],"default":"run"},
				    "shortcutId": {"type":"string"},
				    "label": {"type":"string","description":"Case-insensitive substring of the menu label."},
				    "launchConfigurationTypeId": {"type":"string","description":"A configuration type declared by the shortcut."},
				    "timeoutSeconds": {"type":"integer","minimum":1,"maximum":120,"default":20},
				    "maxResults": {"type":"integer","minimum":1,"maximum":2000,"default":100},
				    "recreateFromProduct": {"type":"boolean","default":false,"description":"For one .product file in 'elements': delete its launch configurations and create a new one."},
				    "dryRun": {"type":"boolean","default":true},
				    "allowAdvancedOptions": {"type":"boolean","default":false,"description":"Permit agents, argument files and code-loading environment variables; only when the user asked for them."}
				  },
				  "required": ["elements"],
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		if (!(arguments != null && arguments.get("elements") instanceof List<?> requested) || requested.isEmpty()) {
			return McpToolResult.error("Give 'elements' as a non-empty array of workspace paths or project names.");
		}
		String mode = args.getString("mode", "run");
		if (!"run".equals(mode) && !"debug".equals(mode)) {
			return McpToolResult.error("mode must be 'run' or 'debug'.");
		}
		String shortcutId = args.getString("shortcutId");
		String typeId = args.getString("launchConfigurationTypeId");
		String label = args.getString("label");
		if ((shortcutId != null ? 1 : 0) + (typeId != null ? 1 : 0) + (label != null ? 1 : 0) != 1) {
			return McpToolResult.error(
					"Give exactly one of 'shortcutId', 'label' or 'launchConfigurationTypeId' to identify the shortcut.");
		}

		List<Object> elements = new ArrayList<>();
		JsonArray unresolved = new JsonArray();
		for (Object requestedElement : requested) {
			String spec = String.valueOf(requestedElement);
			Object element = SelectionTools.resolveResource(spec);
			if (element == null) {
				unresolved.add(spec);
			} else {
				elements.add(element);
			}
		}
		if (elements.isEmpty()) {
			return McpToolResult.error("None of the given elements resolved to a workspace resource.");
		}

		List<Candidate> matches = shortcuts(mode, shortcutId, typeId, label);
		if (matches.isEmpty()) {
			return McpToolResult.error("No launch shortcut for mode '%s' matches the requested selector.".formatted(mode));
		}
		if (matches.size() > 1) {
			int maxResults = args.getInt("maxResults", 100, 1, 2000);
			JsonArray candidates = new JsonArray();
			matches.stream().limit(maxResults).forEach(candidate -> candidates.add(candidate.describe()));
			return McpToolResult.of(new JsonObject().put("total", Integer.valueOf(matches.size()))
					.put("truncated", Boolean.valueOf(matches.size() > maxResults))
					.put("candidates", candidates).toString());
		}

		Candidate shortcut = matches.get(0);
		JsonObject result = result(shortcut, mode, elements.size(), unresolved);
		ILaunchManager manager = DebugPlugin.getDefault().getLaunchManager();
		int maxResults = args.getInt("maxResults", 100, 1, 2000);
		boolean dryRun = args.getBoolean("dryRun", true);
		List<ILaunchConfiguration> replaced = List.of();
		if (args.getBoolean("recreateFromProduct", false)) {
			if (requested.size() != 1 || !(elements.get(0) instanceof IFile product)
					|| !"product".equals(product.getFileExtension())) {
				return McpToolResult.error("recreateFromProduct needs exactly one element, a .product file.");
			}
			if (!declares(shortcut.element(), ECLIPSE_APPLICATION)) {
				return McpToolResult.error("recreateFromProduct needs the shortcut for %s.".formatted(ECLIPSE_APPLICATION));
			}
			replaced = productConfigurations(manager, product);
			JsonArray names = new JsonArray();
			replaced.stream().limit(maxResults).forEach(configuration -> names.add(configuration.getName()));
			result.put("productConfigurationsTotal", Integer.valueOf(replaced.size()))
					.put("productConfigurationsTruncated", Boolean.valueOf(replaced.size() > maxResults))
					.put("productConfigurations", names);
		}
		if (dryRun) {
			return McpToolResult.of(result.put("dryRun", Boolean.TRUE).toString());
		}
		try {
			for (ILaunchConfiguration configuration : replaced) {
				delete(manager, configuration);
			}
		} catch (CoreException e) {
			return McpToolResult.error("Could not delete the product's launch configurations: " + e.getMessage());
		}
		int requestedTimeout = args.getInt("timeoutSeconds", 20, 1, 120);
		int timeout = CallBudget.boundedWaitSeconds(requestedTimeout);
		Set<ILaunchConfiguration> knownConfigurations = configurations(manager);
		Set<ILaunch> knownLaunches = new HashSet<>(List.of(manager.getLaunches()));
		List<ILaunch> started = new CopyOnWriteArrayList<>();
		CountDownLatch firstLaunch = new CountDownLatch(1);
		ILaunchListener listener = new ILaunchListener() {
			@Override
			public void launchAdded(ILaunch launch) {
				if (!knownLaunches.contains(launch)) {
					started.add(launch);
					firstLaunch.countDown();
				}
			}

			@Override
			public void launchChanged(ILaunch launch) {
			}

			@Override
			public void launchRemoved(ILaunch launch) {
			}
		};
		manager.addLaunchListener(listener);
		LaunchDialogs.Watch dialogs = LaunchDialogs.watch();
		String promptWas = CompileErrorPrompt.suppress();
		result.put("compileErrorPromptWas", promptWas);
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout);
		try {
			UiThread.TimedOutcome outcome = UiThread.timed(timeout, () -> launch(shortcut, elements, mode,
					args.getBoolean(LaunchOptions.ALLOW, false)));
			if (outcome.error() != null) {
				return McpToolResult.error(replaced.isEmpty() ? outcome.error()
						: outcome.error() + " The product's previous launch configurations were already deleted.");
			}
			if (outcome.timedOut()) {
				return McpToolResult.of(describeDialogs(report(result, manager, knownConfigurations, started, maxResults),
						dialogs.confirm(maxResults))
						.put("timedOut", Boolean.TRUE)
						.put("waitedSeconds", Integer.valueOf(timeout))
						.put("clamped", Boolean.valueOf(timeout < requestedTimeout))
						.put("note", "The shortcut may still be waiting in a modal dialog. Use eclipse_list_ui_targets and eclipse_dismiss_dialog, then inspect eclipse_debug_status and eclipse_list_launch_configurations.")
						.toString());
			}
			// the shortcut hands the launch to a job, so it shows up after the call returned
			boolean launched = awaitLaunch(firstLaunch, started, dialogs, deadline);
			result.put("invoked", Boolean.TRUE);
			List<LaunchDialogs.Dialog> holding = launched && allCameUp(manager, started) ? List.of()
					: dialogs.confirm(maxResults);
			describeDialogs(result, holding);
			if (!launched && holding.isEmpty()) {
				result.put("note", "No launch appeared within the wait; the shortcut may have been refused, or the launch may still be coming up. Check eclipse_debug_status.")
						.put("launchPending", Boolean.TRUE);
			}
			return McpToolResult.of(report(result, manager, knownConfigurations, started, maxResults).toString());
		} finally {
			manager.removeLaunchListener(listener);
			CompileErrorPrompt.restore();
		}
	}

	/** The saved configurations the product launch of this file would reuse. */
	public static List<ILaunchConfiguration> productConfigurations(ILaunchManager manager, IFile product) {
		List<ILaunchConfiguration> result = new ArrayList<>();
		for (ILaunchConfiguration configuration : configurations(manager)) {
			try {
				if (ECLIPSE_APPLICATION.equals(configuration.getType().getIdentifier())
						&& !configuration.getAttribute(IDebugUIConstants.ATTR_PRIVATE, false)
						&& product.getFullPath()
								.equals(IPath.fromOSString(configuration.getAttribute(PRODUCT_FILE, "")))) {
					result.add(configuration);
				}
			} catch (CoreException e) {
				// unreadable, so the shortcut cannot reuse it either
			}
		}
		return result;
	}

	private static void delete(ILaunchManager manager, ILaunchConfiguration configuration) throws CoreException {
		if (configuration.isLocal() && !configuration.exists()) {
			// delete() ignores a configuration without a file and leaves it cached, so write one first
			manager.getLaunchConfigurationType(ECLIPSE_APPLICATION).newInstance(null, configuration.getName()).doSave();
		}
		configuration.delete();
	}

	/** Waits for a launch to appear and, where dialogs can be seen, to come up or be held by one. */
	private static boolean awaitLaunch(CountDownLatch firstLaunch, List<ILaunch> started, LaunchDialogs.Watch dialogs,
			long deadline) {
		ILaunchManager manager = DebugPlugin.getDefault().getLaunchManager();
		try {
			while (System.nanoTime() < deadline) {
				if (firstLaunch.getCount() == 0) {
					// a shortcut can start several launches, and a debug target joins them shortly after
					Thread.sleep(300);
					if (!dialogs.active() || allCameUp(manager, started)) {
						return true;
					}
				}
				if (!dialogs.poll(0).isEmpty()) {
					break;
				}
				if (firstLaunch.getCount() == 0) {
					Thread.sleep(200);
				} else {
					firstLaunch.await(Math.min(deadline - System.nanoTime(), TimeUnit.MILLISECONDS.toNanos(300)),
							TimeUnit.NANOSECONDS);
				}
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		return firstLaunch.getCount() == 0;
	}

	private static boolean allCameUp(ILaunchManager manager, List<ILaunch> started) {
		Set<ILaunch> registered = Set.of(manager.getLaunches());
		return started.stream().allMatch(launch -> !registered.contains(launch) || launch.getProcesses().length > 0
				|| launch.getDebugTargets().length > 0);
	}

	private static JsonObject describeDialogs(JsonObject result, List<LaunchDialogs.Dialog> holding) {
		if (!holding.isEmpty()) {
			result.put("dialogOpen", Boolean.TRUE)
					.put("dialogs", LaunchDialogs.describe(holding))
					.put("dialogNote", LaunchDialogs.blockedBy(holding));
		}
		return result;
	}

	private static Set<ILaunchConfiguration> configurations(ILaunchManager manager) {
		try {
			return new HashSet<>(List.of(manager.getLaunchConfigurations()));
		} catch (CoreException e) {
			return new HashSet<>();
		}
	}

	private static JsonObject report(JsonObject result, ILaunchManager manager, Set<ILaunchConfiguration> known,
			List<ILaunch> started, int maxResults) {
		List<ILaunchConfiguration> created = new ArrayList<>(configurations(manager));
		created.removeAll(known);
		JsonArray createdJson = new JsonArray();
		created.stream().limit(maxResults).forEach(configuration -> createdJson.add(new JsonObject()
				.put("name", configuration.getName()).put("typeId", typeId(configuration))));
		JsonArray launchesJson = new JsonArray();
		started.stream().limit(maxResults).forEach(launch -> {
			ILaunchConfiguration configuration = launch.getLaunchConfiguration();
			launchesJson.add(new JsonObject()
					.put("configuration", configuration == null ? null : configuration.getName())
					.put("mode", launch.getLaunchMode())
					.put("terminated", Boolean.valueOf(launch.isTerminated())));
		});
		return result.put("newConfigurationsTotal", Integer.valueOf(created.size()))
				.put("newConfigurationsTruncated", Boolean.valueOf(created.size() > maxResults))
				.put("newConfigurations", createdJson)
				.put("launchesTotal", Integer.valueOf(started.size()))
				.put("launchesTruncated", Boolean.valueOf(started.size() > maxResults))
				.put("launches", launchesJson);
	}

	private static String typeId(ILaunchConfiguration configuration) {
		try {
			return configuration.getType().getIdentifier();
		} catch (CoreException e) {
			return null;
		}
	}

	private static JsonObject launch(Candidate shortcut, List<Object> elements, String mode, boolean allowed) {
		try {
			ILaunchShortcut implementation = (ILaunchShortcut) shortcut.element().createExecutableExtension("class");
			StructuredSelection selection = new StructuredSelection(elements);
			// a shortcut reuses a saved configuration for the selection, which brings its own VM arguments
			for (ILaunchConfiguration configuration : reusable(implementation, shortcut, selection, elements)) {
				LaunchOptions.check(configuration.getAttribute(VM_ARGUMENTS, (String) null),
						configuration.getAttribute(ILaunchManager.ATTR_ENVIRONMENT_VARIABLES, Map.<String, String>of()),
						allowed);
			}
			implementation.launch(selection, mode);
			return new JsonObject();
		} catch (McpToolException e) {
			throw new IllegalStateException(e.getMessage());
		} catch (CoreException e) {
			throw new IllegalStateException("Could not instantiate the shortcut: " + e.getMessage(), e);
		}
	}

	private static JsonObject result(Candidate shortcut, String mode, int resolved, JsonArray unresolved) {
		return new JsonObject().put("matched", shortcut.describe())
				.put("mode", mode).put("resolved", Integer.valueOf(resolved))
				.put("unresolved", unresolved);
	}

	private static List<Candidate> shortcuts(String mode, String shortcutId, String typeId, String label) {
		List<Candidate> matches = new ArrayList<>();
		if (Platform.getExtensionRegistry() == null) {
			return matches;
		}
		for (IConfigurationElement element : Platform.getExtensionRegistry().getConfigurationElementsFor(EXTENSION_POINT)) {
			if (!"shortcut".equals(element.getName()) || !supports(element, mode)) {
				continue;
			}
			String id = element.getAttribute("id");
			String shortcutLabel = element.getAttribute("label");
			if ((shortcutId != null && shortcutId.equals(id)) || (typeId != null && declares(element, typeId))
					|| (label != null && shortcutLabel != null
							&& shortcutLabel.toLowerCase(Locale.ROOT).contains(label.toLowerCase(Locale.ROOT)))) {
				matches.add(new Candidate(element, id, shortcutLabel));
			}
		}
		return matches;
	}

	private static boolean supports(IConfigurationElement shortcut, String mode) {
		String modes = shortcut.getAttribute("modes");
		return modes != null && Arrays.stream(modes.split(",")).map(String::strip).anyMatch(mode::equals);
	}

	/**
	 * The saved configurations the shortcut may reuse: those it reports itself, else those of a selected product,
	 * else every saved configuration of the types it declares, which PDE's shortcuts match on their own.
	 */
	private static List<ILaunchConfiguration> reusable(ILaunchShortcut implementation, Candidate shortcut,
			StructuredSelection selection, List<Object> elements) throws CoreException {
		if (implementation instanceof ILaunchShortcut2 reporting) {
			ILaunchConfiguration[] reused = reporting.getLaunchConfigurations(selection);
			return reused == null ? List.of() : List.of(reused);
		}
		ILaunchManager manager = DebugPlugin.getDefault().getLaunchManager();
		List<ILaunchConfiguration> products = new ArrayList<>();
		for (Object element : elements) {
			if (element instanceof IFile file && "product".equals(file.getFileExtension())) {
				products.addAll(productConfigurations(manager, file));
			}
		}
		if (!products.isEmpty()) {
			return products;
		}
		List<ILaunchConfiguration> declared = new ArrayList<>();
		for (IConfigurationElement type : shortcut.element().getChildren("configurationType")) {
			ILaunchConfigurationType launchType = manager.getLaunchConfigurationType(type.getAttribute("id"));
			if (launchType != null) {
				declared.addAll(List.of(manager.getLaunchConfigurations(launchType)));
			}
		}
		return declared;
	}

	private static boolean declares(IConfigurationElement shortcut, String typeId) {
		return Arrays.stream(shortcut.getChildren("configurationType"))
				.anyMatch(type -> typeId.equals(type.getAttribute("id")));
	}

	private record Candidate(IConfigurationElement element, String id, String label) {
		JsonObject describe() {
			return new JsonObject().put("id", id).put("label", label);
		}
	}
}
