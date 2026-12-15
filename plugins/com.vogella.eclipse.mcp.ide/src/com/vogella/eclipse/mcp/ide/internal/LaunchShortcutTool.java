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
	private static final String VM_ARGUMENTS = "org.eclipse.jdt.launching.VM_ARGUMENTS"; //$NON-NLS-1$

	private static final String EXTENSION_POINT = "org.eclipse.debug.ui.launchShortcuts"; //$NON-NLS-1$

	// PDE's ids, spelled out so the bundle does not require PDE
	private static final String ECLIPSE_APPLICATION = "org.eclipse.pde.ui.RuntimeWorkbench"; //$NON-NLS-1$

	private static final String PRODUCT_FILE = "productFile"; //$NON-NLS-1$

	@Override
	public String getName() {
		return "eclipse_run_launch_shortcut"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Invokes a Run As or Debug As shortcut on workspace paths or projects, creating a launch configuration if none is saved. RUNS PROJECT CODE when dryRun is false; the default is a dry run. Pick one shortcut by shortcutId, label or launchConfigurationTypeId. Agents and code-loading options in a saved configuration the shortcut may reuse are refused unless allowAdvancedOptions; a shortcut that declares no configuration type is not checked. With recreateFromProduct, saved configurations of the .product file are DELETED first. A blocking dialog is reported as dialogOpen with 'dialogs'. Answer it with eclipse_dismiss_dialog. Stop a debug mode launch with eclipse_debug_control action terminate."; //$NON-NLS-1$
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
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		if (!(arguments != null && arguments.get("elements") instanceof List<?> requested) || requested.isEmpty()) { //$NON-NLS-1$
			return McpToolResult.error("Give 'elements' as a non-empty array of workspace paths or project names."); //$NON-NLS-1$
		}
		String mode = args.getString("mode", "run"); //$NON-NLS-1$ //$NON-NLS-2$
		if (!"run".equals(mode) && !"debug".equals(mode)) { //$NON-NLS-1$ //$NON-NLS-2$
			return McpToolResult.error("mode must be 'run' or 'debug'."); //$NON-NLS-1$
		}
		String shortcutId = args.getString("shortcutId"); //$NON-NLS-1$
		String typeId = args.getString("launchConfigurationTypeId"); //$NON-NLS-1$
		String label = args.getString("label"); //$NON-NLS-1$
		if ((shortcutId != null ? 1 : 0) + (typeId != null ? 1 : 0) + (label != null ? 1 : 0) != 1) {
			return McpToolResult.error(
					"Give exactly one of 'shortcutId', 'label' or 'launchConfigurationTypeId' to identify the shortcut."); //$NON-NLS-1$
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
			return McpToolResult.error("None of the given elements resolved to a workspace resource."); //$NON-NLS-1$
		}

		List<Candidate> matches = shortcuts(mode, shortcutId, typeId, label);
		if (matches.isEmpty()) {
			return McpToolResult.error("No launch shortcut for mode '%s' matches the requested selector.".formatted(mode)); //$NON-NLS-1$
		}
		if (matches.size() > 1) {
			int maxResults = args.getInt("maxResults", 100, 1, 2000); //$NON-NLS-1$
			JsonArray candidates = new JsonArray();
			matches.stream().limit(maxResults).forEach(candidate -> candidates.add(candidate.describe()));
			return McpToolResult.of(new JsonObject().put("total", Integer.valueOf(matches.size())) //$NON-NLS-1$
					.put("truncated", Boolean.valueOf(matches.size() > maxResults)) //$NON-NLS-1$
					.put("candidates", candidates).toString()); //$NON-NLS-1$
		}

		Candidate shortcut = matches.get(0);
		JsonObject result = result(shortcut, mode, elements.size(), unresolved);
		ILaunchManager manager = DebugPlugin.getDefault().getLaunchManager();
		int maxResults = args.getInt("maxResults", 100, 1, 2000); //$NON-NLS-1$
		boolean dryRun = args.getBoolean("dryRun", true); //$NON-NLS-1$
		List<ILaunchConfiguration> replaced = List.of();
		if (args.getBoolean("recreateFromProduct", false)) { //$NON-NLS-1$
			if (requested.size() != 1 || !(elements.get(0) instanceof IFile product)
					|| !"product".equals(product.getFileExtension())) { //$NON-NLS-1$
				return McpToolResult.error("recreateFromProduct needs exactly one element, a .product file."); //$NON-NLS-1$
			}
			if (!declares(shortcut.element(), ECLIPSE_APPLICATION)) {
				return McpToolResult.error("recreateFromProduct needs the shortcut for %s.".formatted(ECLIPSE_APPLICATION)); //$NON-NLS-1$
			}
			replaced = productConfigurations(manager, product);
			JsonArray names = new JsonArray();
			replaced.stream().limit(maxResults).forEach(configuration -> names.add(configuration.getName()));
			result.put("productConfigurationsTotal", Integer.valueOf(replaced.size())) //$NON-NLS-1$
					.put("productConfigurationsTruncated", Boolean.valueOf(replaced.size() > maxResults)) //$NON-NLS-1$
					.put("productConfigurations", names); //$NON-NLS-1$
		}
		if (dryRun) {
			return McpToolResult.of(result.put("dryRun", Boolean.TRUE).toString()); //$NON-NLS-1$
		}
		try {
			for (ILaunchConfiguration configuration : replaced) {
				delete(manager, configuration);
			}
		} catch (CoreException e) {
			return McpToolResult.error("Could not delete the product's launch configurations: " + e.getMessage()); //$NON-NLS-1$
		}
		int requestedTimeout = args.getInt("timeoutSeconds", 20, 1, 120); //$NON-NLS-1$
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
		result.put("compileErrorPromptWas", promptWas); //$NON-NLS-1$
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout);
		try {
			UiThread.TimedOutcome outcome = UiThread.timed(timeout, () -> launch(shortcut, elements, mode,
					args.getBoolean(LaunchOptions.ALLOW, false)));
			if (outcome.error() != null) {
				return McpToolResult.error(replaced.isEmpty() ? outcome.error()
						: outcome.error() + " The product's previous launch configurations were already deleted."); //$NON-NLS-1$
			}
			if (outcome.timedOut()) {
				return McpToolResult.of(describeDialogs(report(result, manager, knownConfigurations, started, maxResults),
						dialogs.confirm(maxResults))
						.put("timedOut", Boolean.TRUE) //$NON-NLS-1$
						.put("waitedSeconds", Integer.valueOf(timeout)) //$NON-NLS-1$
						.put("clamped", Boolean.valueOf(timeout < requestedTimeout)) //$NON-NLS-1$
						.put("note", "The shortcut may still be waiting in a modal dialog. Use eclipse_list_ui_targets and eclipse_dismiss_dialog, then inspect eclipse_debug_status and eclipse_list_launch_configurations.") //$NON-NLS-1$ //$NON-NLS-2$
						.toString());
			}
			// the shortcut hands the launch to a job, so it shows up after the call returned
			boolean launched = awaitLaunch(firstLaunch, started, dialogs, deadline);
			result.put("invoked", Boolean.TRUE); //$NON-NLS-1$
			List<LaunchDialogs.Dialog> holding = launched && allCameUp(manager, started) ? List.of()
					: dialogs.confirm(maxResults);
			describeDialogs(result, holding);
			if (!launched && holding.isEmpty()) {
				result.put("note", "No launch appeared within the wait; the shortcut may have been refused, or the launch may still be coming up. Check eclipse_debug_status.") //$NON-NLS-1$ //$NON-NLS-2$
						.put("launchPending", Boolean.TRUE); //$NON-NLS-1$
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
								.equals(IPath.fromOSString(configuration.getAttribute(PRODUCT_FILE, "")))) { //$NON-NLS-1$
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
			result.put("dialogOpen", Boolean.TRUE) //$NON-NLS-1$
					.put("dialogs", LaunchDialogs.describe(holding)) //$NON-NLS-1$
					.put("dialogNote", LaunchDialogs.blockedBy(holding)); //$NON-NLS-1$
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
				.put("name", configuration.getName()).put("typeId", typeId(configuration)))); //$NON-NLS-1$ //$NON-NLS-2$
		JsonArray launchesJson = new JsonArray();
		started.stream().limit(maxResults).forEach(launch -> {
			ILaunchConfiguration configuration = launch.getLaunchConfiguration();
			launchesJson.add(new JsonObject()
					.put("configuration", configuration == null ? null : configuration.getName()) //$NON-NLS-1$
					.put("mode", launch.getLaunchMode()) //$NON-NLS-1$
					.put("terminated", Boolean.valueOf(launch.isTerminated()))); //$NON-NLS-1$
		});
		return result.put("newConfigurationsTotal", Integer.valueOf(created.size())) //$NON-NLS-1$
				.put("newConfigurationsTruncated", Boolean.valueOf(created.size() > maxResults)) //$NON-NLS-1$
				.put("newConfigurations", createdJson) //$NON-NLS-1$
				.put("launchesTotal", Integer.valueOf(started.size())) //$NON-NLS-1$
				.put("launchesTruncated", Boolean.valueOf(started.size() > maxResults)) //$NON-NLS-1$
				.put("launches", launchesJson); //$NON-NLS-1$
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
			ILaunchShortcut implementation = (ILaunchShortcut) shortcut.element().createExecutableExtension("class"); //$NON-NLS-1$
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
			throw new IllegalStateException("Could not instantiate the shortcut: " + e.getMessage(), e); //$NON-NLS-1$
		}
	}

	private static JsonObject result(Candidate shortcut, String mode, int resolved, JsonArray unresolved) {
		return new JsonObject().put("matched", shortcut.describe()) //$NON-NLS-1$
				.put("mode", mode).put("resolved", Integer.valueOf(resolved)) //$NON-NLS-1$ //$NON-NLS-2$
				.put("unresolved", unresolved); //$NON-NLS-1$
	}

	private static List<Candidate> shortcuts(String mode, String shortcutId, String typeId, String label) {
		List<Candidate> matches = new ArrayList<>();
		if (Platform.getExtensionRegistry() == null) {
			return matches;
		}
		for (IConfigurationElement element : Platform.getExtensionRegistry().getConfigurationElementsFor(EXTENSION_POINT)) {
			if (!"shortcut".equals(element.getName()) || !supports(element, mode)) { //$NON-NLS-1$
				continue;
			}
			String id = element.getAttribute("id"); //$NON-NLS-1$
			String shortcutLabel = element.getAttribute("label"); //$NON-NLS-1$
			if ((shortcutId != null && shortcutId.equals(id)) || (typeId != null && declares(element, typeId))
					|| (label != null && shortcutLabel != null
							&& shortcutLabel.toLowerCase(Locale.ROOT).contains(label.toLowerCase(Locale.ROOT)))) {
				matches.add(new Candidate(element, id, shortcutLabel));
			}
		}
		return matches;
	}

	private static boolean supports(IConfigurationElement shortcut, String mode) {
		String modes = shortcut.getAttribute("modes"); //$NON-NLS-1$
		return modes != null && Arrays.stream(modes.split(",")).map(String::strip).anyMatch(mode::equals); //$NON-NLS-1$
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
			if (element instanceof IFile file && "product".equals(file.getFileExtension())) { //$NON-NLS-1$
				products.addAll(productConfigurations(manager, file));
			}
		}
		if (!products.isEmpty()) {
			return products;
		}
		List<ILaunchConfiguration> declared = new ArrayList<>();
		for (IConfigurationElement type : shortcut.element().getChildren("configurationType")) { //$NON-NLS-1$
			ILaunchConfigurationType launchType = manager.getLaunchConfigurationType(type.getAttribute("id")); //$NON-NLS-1$
			if (launchType != null) {
				declared.addAll(List.of(manager.getLaunchConfigurations(launchType)));
			}
		}
		return declared;
	}

	private static boolean declares(IConfigurationElement shortcut, String typeId) {
		return Arrays.stream(shortcut.getChildren("configurationType")) //$NON-NLS-1$
				.anyMatch(type -> typeId.equals(type.getAttribute("id"))); //$NON-NLS-1$
	}

	private record Candidate(IConfigurationElement element, String id, String label) {
		JsonObject describe() {
			return new JsonObject().put("id", id).put("label", label); //$NON-NLS-1$ //$NON-NLS-2$
		}
	}
}
