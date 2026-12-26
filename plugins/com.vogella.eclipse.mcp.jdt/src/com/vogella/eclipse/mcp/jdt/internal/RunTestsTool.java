package com.vogella.eclipse.mcp.jdt.internal;

import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.json.Json;
import java.util.concurrent.TimeUnit;
import java.util.HashMap;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.resources.IMarker;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IncrementalProjectBuilder;
import org.eclipse.core.resources.ProjectScope;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.OperationCanceledException;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.preferences.IScopeContext;
import org.eclipse.core.runtime.preferences.InstanceScope;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.ILaunchConfiguration;
import org.eclipse.debug.core.ILaunchConfigurationType;
import org.eclipse.debug.core.ILaunchConfigurationWorkingCopy;
import org.eclipse.debug.core.ILaunchManager;
import java.util.ArrayList;
import java.util.List;

import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IJavaModelMarker;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.IPackageFragment;
import org.eclipse.jdt.core.IPackageFragmentRoot;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.internal.junit.launcher.TestKindRegistry;
import org.eclipse.jdt.junit.JUnitCore;
import org.eclipse.jdt.launching.IJavaLaunchConfigurationConstants;
import org.eclipse.pde.launching.IPDELauncherConstants;

import com.vogella.eclipse.mcp.core.CompileErrorPrompt;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.LaunchAttributes;
import com.vogella.eclipse.mcp.core.LaunchDialogs;
import com.vogella.eclipse.mcp.core.LaunchOptions;
import com.vogella.eclipse.mcp.core.LaunchRecording;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.WorkspaceSync;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Runs JUnit tests through the IDE's own test runner.
 */
public final class RunTestsTool implements IMcpTool {

	private static final String LAUNCH_TYPE = "org.eclipse.jdt.junit.launchconfig";

	/** Declared by org.eclipse.pde.launching, which despite the id has no UI dependency. */
	private static final String PLUGIN_LAUNCH_TYPE = "org.eclipse.pde.ui.JunitLaunchConfig";

	/** Runs the tests in a platform with no workbench. */
	private static final String CORE_TEST_APPLICATION = "org.eclipse.pde.junit.runtime.coretestapplication";

	private static final String PLUGIN_NATURE = "org.eclipse.pde.PluginNature";

	/** Projects named in the pre-flight before it says how many more there are. */
	private static final int MAX_PREFLIGHT_PROJECTS = 10;

	/** Launch configuration attributes of the JUnit launcher, which are a stable contract. */
	private static final String ATTR_CONTAINER = "org.eclipse.jdt.junit.CONTAINER";

	private static final List<String> COMPILE_ERROR_KEYS = List.of("launchedWithCompileErrors", "compileErrorPromptWas",
			"compileErrorNote");

	private static final String ATTR_TEST_KIND = "org.eclipse.jdt.junit.TEST_KIND";

	private static final String ATTR_TEST_NAME = "org.eclipse.jdt.junit.TESTNAME";

	@Override
	public String getName() {
		return "eclipse_run_tests";
	}

	@Override
	public String getDescription() {
		return "Runs JUnit tests with the IDE's test runner and reports failures with the project's stack frames, expected and actual value. RUNS PROJECT CODE. Version and classpath come from the project. Pass testClasses to run several classes in one call. Plug-in projects launch as JUnit Plug-in Test (a second Eclipse, slower); poll a returned runId with eclipse_get_test_results. For SWTBot against an RCP product pass product (or application) and uiThread false, or run a saved JUnit Plug-in Test configuration by name. While a dialog keeps the launch from starting, the answer carries dialogOpen and 'dialogs'.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  				  "properties": {
				    "project":        {"type":"string","description":"Optional if the test class is found in one project."},
				    "testClass":      {"type":"string","description":"Fully qualified; omit to run all tests of the project."},
				    "testClasses":    {"type":"array","items":{"type":"string"},"description":"Several classes, one result each in runs."},
				    "testMethod":     {"type":"string","description":"Single method of testClass."},
 				    "pluginTest":     {"type":"string","enum":["auto","true","false"],"default":"auto","description":"'auto' launches a platform for a plug-in project."},
				    "buildFirst":     {"type":"string","enum":["auto","full","never"],"default":"auto","description":"never tests what is compiled, without reading outside edits; full also regenerates OSGi component descriptors; costly in a large workspace."},
				    "display":        {"type":"string","description":"X display for a UI run, such as :99; GTK only."},
				    "workspacePlugins": {"type":"string","enum":["required","all"],"default":"required","description":"required: the test bundle and its dependencies; all: every workspace plug-in."},
				    "ui":             {"type":"boolean","default":false,"description":"Use the UI test application, which opens a workbench window on the user's screen."},
				    "product":        {"type":"string","description":"Product id to launch the tests in, such as an RCP product, instead of application; implies ui, and workspacePlugins defaults to all."},
				    "application":    {"type":"string","description":"Application id to test in instead of the IDE workbench; implies ui."},
				    "uiThread":       {"type":"boolean","default":true,"description":"false runs the tests off the UI thread, which SWTBot needs."},
				    "configuration":  {"type":"string","description":"Name of a saved JUnit or JUnit Plug-in Test launch configuration to run; it runs as saved, so ui, pluginTest, runtimeWorkspace and workspacePlugins do not apply; project must match it; testClass and testMethod replace its target."},
				    "debug":          {"type":"boolean","default":false,"description":"Launch in the debugger."},
				    "vmArguments":    {"type":"string","description":"VM arguments for the test JVM."},
				    "runtimeWorkspace": {"type":"string","description":"Workspace of the launched platform, CLEARED on every run."},
				    "maxResults":     {"type":"integer","default":50,"minimum":1,"maximum":2000,"description":"Reported cases."},
				    "flightRecording":{"type":"string","enum":["off","default","profile"],"default":"off","description":"Java Flight Recorder for the test JVM; the file is written when it exits."},
				    "dryRun":         {"type":"boolean","default":false,"description":"Only list the test types."},
				    "wait":           {"type":"boolean","default":true,"description":"Defaults to false for a plug-in test."},
				    "timeoutSeconds": {"type":"integer","default":25,"minimum":1,"maximum":3600,"description":"Keep below the server's call timeout."},
				    "allowAdvancedOptions":{"type":"boolean","default":false,"description":"Permit agents, argument files and code-loading environment variables; only when the user asked for them."}
				  },
				  "additionalProperties": false
				}""";
	}

	/** Runs one class after the other, since two runs must not overlap, and stops at one that does not finish in time. */
	@SuppressWarnings("unchecked")
	private McpToolResult runEach(Map<String, Object> arguments, List<?> classes, IProgressMonitor monitor)
			throws McpToolException {
		if (arguments.get("testClass") != null || arguments.get("testMethod") != null) {
			return McpToolResult.error("Give either 'testClasses' or 'testClass'.");
		}
		int seconds = ToolArguments.of(arguments).getInt("timeoutSeconds", 25, 1, 3600);
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
		JsonArray runs = new JsonArray();
		JsonArray notRun = new JsonArray();
		Map<String, Object> compileErrors = new LinkedHashMap<>();
		boolean stopped = false;
		for (Object name : classes) {
			long left = TimeUnit.NANOSECONDS.toSeconds(deadline - System.nanoTime());
			if (stopped || left < 1) {
				notRun.add(String.valueOf(name));
				continue;
			}
			Map<String, Object> one = new HashMap<>(arguments);
			one.remove("testClasses");
			one.put("testClass", String.valueOf(name));
			one.put("wait", Boolean.TRUE);
			one.put("timeoutSeconds", Long.valueOf(left));
			McpToolResult result = call(one, monitor);
			if (result.isError()) {
				runs.add(new JsonObject().put("testClass", String.valueOf(name)).put("error", result.text()));
			} else {
				Map<String, Object> run = (Map<String, Object>) Json.parse(result.text());
				// the project's state, which would repeat in every run
				for (String key : COMPILE_ERROR_KEYS) {
					if (run.containsKey(key)) {
						compileErrors.put(key, run.remove(key));
					}
				}
				runs.add(run);
			}
			stopped = TestRunRegistry.getInstance().findRunning() != null;
		}
		JsonObject answer = new JsonObject().put("runs", runs);
		compileErrors.forEach(answer::put);
		if (!notRun.isEmpty()) {
			answer.put("notRun", notRun);
		}
		return McpToolResult.of(answer.toString());
	}

	private static List<String> projectsDeclaring(String typeName) throws McpToolException {
		try {
			List<String> names = new ArrayList<>();
			for (IJavaProject project : JavaCore.create(ResourcesPlugin.getWorkspace().getRoot()).getJavaProjects()) {
				IType type = project.findType(typeName);
				if (type != null && !type.isBinary() && project.equals(type.getJavaProject())
						&& project.getProject().equals(type.getResource().getProject())) {
					names.add(project.getElementName());
				}
			}
			return names;
		} catch (JavaModelException e) {
			throw new McpToolException("Could not search the workspace for " + typeName, e);
		}
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		if (arguments.get("testClasses") instanceof List<?> classes && !classes.isEmpty()) {
			return runEach(arguments, classes, monitor);
		}
		String projectName = args.getString("project");
		ILaunchConfiguration base;
		try {
			base = savedConfiguration(args.getString("configuration"));
			if (base != null && projectName == null) {
				projectName = base.getAttribute(IJavaLaunchConfigurationConstants.ATTR_PROJECT_NAME, (String) null);
			} else if (base != null) {
				String savedProject = base.getAttribute(IJavaLaunchConfigurationConstants.ATTR_PROJECT_NAME,
						(String) null);
				if (savedProject != null && !savedProject.equals(projectName)) {
					return McpToolResult.error("Configuration '%s' belongs to project '%s', not '%s'."
							.formatted(base.getName(), savedProject, projectName));
				}
			}
		} catch (McpToolException e) {
			return McpToolResult.error(e.getMessage());
		} catch (CoreException e) {
			return McpToolResult.error("Could not read the launch configuration: " + e.getMessage());
		}
		if (projectName == null) {
			String wanted = args.getString("testClass");
			String stale = null;
			List<String> holding = wanted == null ? List.of() : projectsDeclaring(wanted);
			if (wanted != null && holding.isEmpty() && !"never".equals(args.getString("buildFirst", "auto"))
					&& TestRunRegistry.getInstance().findRunning() == null) {
				// the class may have been written outside the IDE
				stale = refresh(ResourcesPlugin.getWorkspace().getRoot(), monitor);
				holding = projectsDeclaring(wanted);
			}
			if (holding.size() != 1) {
				return McpToolResult.error(holding.isEmpty() ? "Give 'project', or a 'testClass' declared in the workspace." + (stale == null ? "" : " " + stale)
						: "'%s' is declared in %s, so give 'project'.".formatted(wanted, String.join(", ", holding)));
			}
			projectName = holding.get(0);
		}
		IProject project = ResourcesPlugin.getWorkspace().getRoot().getProject(projectName);
		if (!project.isAccessible()) {
			return ToolErrors.noOpenProject(projectName);
		}
		IJavaProject javaProject = JavaCore.create(project);
		if (javaProject == null || !javaProject.exists()) {
			return McpToolResult.error("'%s' is not a Java project.".formatted(projectName));
		}
		String testClass = args.getString("testClass");
		String testMethod = args.getString("testMethod");
		if (testMethod != null && testClass == null) {
			return McpToolResult.error("'testMethod' needs a 'testClass' to belong to.");
		}
		boolean dryRun = args.getBoolean("dryRun", false);
		TestRunRegistry.Run running = TestRunRegistry.getInstance().findRunning();
		if (!dryRun && running != null) {
			return overlapping(running);
		}
		String buildFirst = args.getString("buildFirst", "auto");
		long prepareStart = System.nanoTime();
		// a refresh would rebuild classes under an active run
		String notRefreshed = running != null || "never".equals(buildFirst) ? null : refreshAll(project, monitor);
		if (notRefreshed != null && !dryRun) {
			return McpToolResult.error("No test was run, since old classes could have been tested. " + notRefreshed);
		}

		try {
			IType type = null;
			if (testClass != null) {
				type = javaProject.findType(testClass);
				if (type == null || !type.exists()) {
					return McpToolResult.error("No type '%s' in project '%s'.".formatted(testClass, projectName));
				}
				if (testMethod != null && !declaresMethod(type, testMethod, monitor)) {
					return McpToolResult.error("No method '%s' in %s or its supertypes.".formatted(testMethod, testClass));
				}
			}
			String vmArguments = args.getString("vmArguments");
			String kind = base != null && base.hasAttribute(ATTR_TEST_KIND) ? base.getAttribute(ATTR_TEST_KIND, "")
					: testKind(type == null ? javaProject : type);
			boolean asPlugin = asPlugin(project, args, base);
			String product = args.getString("product");
			String application = args.getString("application");
			if (!asPlugin && (product != null || application != null || arguments.containsKey("uiThread"))) {
				return McpToolResult.error("product, application and uiThread need a JUnit Plug-in Test launch.");
			}
			if (product != null && application != null) {
				return McpToolResult.error(
						"Give either product, for an RCP product, or application, for a bare application, not both.");
			}
			if (dryRun) {
				JsonObject listed = dryRun(javaProject, type, monitor, args.getInt("maxResults", 50, 1, 2000),
						launchedAs(project, args, base), vmArguments, kind);
				if (notRefreshed != null) {
					listed.put("refreshNote", notRefreshed);
				}
				return McpToolResult.of(listed.toString());
			}

			JsonObject built;
			try {
				built = buildForLaunch(project, buildFirst, monitor);
			} catch (OperationCanceledException e) {
				return McpToolResult.error(
						"No test was run: the build did not finish in the time the call had, and old classes would have been tested. Run eclipse_build, then call this again.");
			}
			int prepareSeconds = (int) TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - prepareStart);
			boolean ui = (base == null && args.getBoolean("ui", false)) || product != null || application != null
					|| (base != null && asPlugin && !CORE_TEST_APPLICATION
							.equals(base.getAttribute(IPDELauncherConstants.APPLICATION, (String) null)));
			String launchedAs = launchedAs(project, args, base);
			// this run answers the prompt itself and puts the setting back
			String compileErrorPromptWas = CompileErrorPrompt.originalValue();
			TestRunRegistry.Run run = TestRunRegistry.getInstance()
					.create(testClass == null ? projectName : testClass + (testMethod == null ? "" : "#" + testMethod));
			if (run == null) {
				return McpToolResult.error("Another test run started while this one was being prepared; poll eclipse_get_test_results for it first.");
			}

			// a run stuck in "running" would block every later run until abandoned
			boolean scheduled = false;
			try {
				ILaunchManager manager = DebugPlugin.getDefault().getLaunchManager();
				ILaunchConfigurationType launchType = base != null ? base.getType()
						: manager.getLaunchConfigurationType(asPlugin ? PLUGIN_LAUNCH_TYPE : LAUNCH_TYPE);
				if (launchType == null) {
					TestRunRegistry.failed(run, "no launch configuration type");
					return McpToolResult.error(asPlugin
							? "This IDE has no plug-in JUnit launch configuration type, so PDE is probably not installed. Pass pluginTest false to run as plain JUnit."
							: "This IDE has no JUnit launch configuration type.");
				}
				// a copy, so the saved configuration stays as the user left it
				ILaunchConfigurationWorkingCopy configuration = base != null ? base.copy(run.launchName())
						: launchType.newInstance(null, run.launchName());
				configuration.setAttribute(IJavaLaunchConfigurationConstants.ATTR_PROJECT_NAME, projectName);
				configuration.setAttribute(ATTR_TEST_KIND, kind);
				// a suspended debugged test would otherwise raise the modal perspective switch prompt
				configuration.setAttribute(LaunchAttributes.TARGET_DEBUG_PERSPECTIVE,
						LaunchAttributes.PERSPECTIVE_NONE);
				configuration.setAttribute(LaunchAttributes.TARGET_RUN_PERSPECTIVE,
						LaunchAttributes.PERSPECTIVE_NONE);
				configuration.setAttribute(LaunchAttributes.STARTED_BY_MCP, true);
				// launching saves the configuration; private keeps it out of the user's Run Configurations
				configuration.setAttribute(LaunchAttributes.PRIVATE, true);
				if (type == null && base == null) {
					// a container runs everything under it, which is how Run As on a project works
					configuration.setAttribute(ATTR_CONTAINER, javaProject.getHandleIdentifier());
				} else if (type != null) {
					configuration.removeAttribute(ATTR_CONTAINER);
					configuration.setAttribute(IJavaLaunchConfigurationConstants.ATTR_MAIN_TYPE_NAME, testClass);
					configuration.removeAttribute(ATTR_TEST_NAME);
					if (testMethod != null) {
						configuration.setAttribute(ATTR_TEST_NAME, testMethod);
					}
				}
				Path recordingFile = null;
				if (vmArguments != null && !vmArguments.isBlank()) {
					configuration.setAttribute(IJavaLaunchConfigurationConstants.ATTR_VM_ARGUMENTS, vmArguments);
				}
				String recording = args.getString("flightRecording", "off");
				if (LaunchRecording.wanted(recording)) {
					recordingFile = LaunchRecording.fileFor(run.launchName());
					configuration.setAttribute(IJavaLaunchConfigurationConstants.ATTR_VM_ARGUMENTS,
							LaunchRecording.appendTo(
									configuration.getAttribute(IJavaLaunchConfigurationConstants.ATTR_VM_ARGUMENTS,
											(String) null),
									LaunchRecording.vmArgument(recording, recordingFile, 0)));
				}
				JsonObject displayed = ui && asPlugin ? applyDisplay(configuration, args.getString("display")) : null;
				boolean allWorkspacePlugins = "all".equals(
						args.getString("workspacePlugins", product != null ? "all" : "required"));
				String testBundle = FileText.symbolicName(project.getFile("META-INF/MANIFEST.MF"));
				if (asPlugin && base == null) {
					configurePlatform(configuration, args.getString("runtimeWorkspace"), ui, allWorkspacePlugins,
							testBundle);
				}
				if (asPlugin) {
					testIn(configuration, product, application, args.getBoolean("uiThread",
							configuration.getAttribute(IPDELauncherConstants.RUN_IN_UI_THREAD, true)));
				}
				try {
					LaunchOptions.check(
							configuration.getAttribute(IJavaLaunchConfigurationConstants.ATTR_VM_ARGUMENTS, (String) null),
							configuration.getAttribute(ILaunchManager.ATTR_ENVIRONMENT_VARIABLES, Map.<String, String>of()),
							args.getBoolean(LaunchOptions.ALLOW, false));
				} catch (McpToolException e) {
					TestRunRegistry.failed(run, "refused launch options");
					return McpToolResult.error(e.getMessage());
				}
				// unbuilt workspace plug-ins shadow installed bundles and keep the UI workbench from starting
				JsonObject preflight = ui && asPlugin ? unbuiltWorkspacePlugins() : null;
				// launched in a job: preLaunchCheck alone can outlast wait:false
				run.launchedAs(launchedAs);
				run.project(project);
				boolean debug = args.getBoolean("debug", false);
				run.dialogs(LaunchDialogs.watch());
				Job.create("MCP test launch " + run.id(), progress -> {
					CompileErrorPrompt.suppress();
					try {
						ILaunch launch = configuration.launch(
								debug ? ILaunchManager.DEBUG_MODE : ILaunchManager.RUN_MODE, null);
						TestRunRegistry.watch(run, launch, asPlugin ? 300 : 120);
					} catch (CoreException | RuntimeException e) {
						// the runner bundles ship with the SDK, and JDT reports a missing one
						// as an assertion rather than a CoreException
						TestRunRegistry.failed(run, describe(e));
					} finally {
						CompileErrorPrompt.restore();
					}
					return Status.OK_STATUS;
				}).schedule();
				scheduled = true;

				if (args.getBoolean("wait", !asPlugin)) {
					try {
						run.awaitUnlessBlocked(Math.max(1, args.getInt("timeoutSeconds", 25, 1, 3600) - prepareSeconds));
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				}
				JsonObject result = TestRunRegistry.toJson(run, args.getInt("maxResults", 50, 1, 2000), false, false)
						.put("testKind", kind);
				if (asPlugin && run.running()) {
					result.put("note",
							"A second Eclipse is starting, which takes tens of seconds before the first test runs. Poll eclipse_get_test_results with this runId.");
				}
				// read back from the configuration, not echoed
				if (asPlugin) {
					result.put("launchAttributes", new JsonObject()
							.put(IPDELauncherConstants.APPLICATION,
									configuration.getAttribute(IPDELauncherConstants.APPLICATION, (String) null))
							.put(IPDELauncherConstants.APP_TO_TEST,
									configuration.getAttribute(IPDELauncherConstants.APP_TO_TEST, (String) null))
							.put("workspacePlugins", base != null ? null : allWorkspacePlugins ? "all" : "required")
							.put("workspaceBundle", base != null ? null : testBundle)
							.put(IPDELauncherConstants.USE_DEFAULT,
									configuration.getAttribute(IPDELauncherConstants.USE_DEFAULT, true))
							.put("configurationArea",
									"%s/.metadata/.plugins/org.eclipse.pde.core/%s (config.ini holds osgi.bundles; bundles.info is written next to it only for the wide set)"
											.formatted(ResourcesPlugin.getWorkspace().getRoot()
													.getLocation(), run.launchName()))
							.put(IPDELauncherConstants.SELECTED_WORKSPACE_BUNDLES,
									String.join(", ", configuration.getAttribute(
											IPDELauncherConstants.SELECTED_WORKSPACE_BUNDLES, Set.<String>of())))
							.put(IPDELauncherConstants.USE_PRODUCT,
									configuration.getAttribute(IPDELauncherConstants.USE_PRODUCT, false))
							.put(IPDELauncherConstants.PRODUCT,
									configuration.getAttribute(IPDELauncherConstants.PRODUCT, (String) null))
							.put(IPDELauncherConstants.RUN_IN_UI_THREAD,
									configuration.getAttribute(IPDELauncherConstants.RUN_IN_UI_THREAD, true))
							.put(IPDELauncherConstants.LOCATION,
									configuration.getAttribute(IPDELauncherConstants.LOCATION, (String) null)));
				}
				if (preflight != null) {
					result.put("workspacePluginErrors", preflight);
				}
				// a plain run is told only what may have made it test old classes
				if (asPlugin || built.get("note") != null || built.get("reason") != null) {
					result.put("buildBeforeLaunch", built);
				}
				if (displayed != null) {
					result.put("display", displayed);
				}
				if (recordingFile != null) {
					result.put("flightRecordingFile", recordingFile.toString())
							.put("flightRecordingNote",
									LaunchRecording.note(recordingFile, 0));
				}
				if (asPlugin) {
					result.put("descriptorGeneration", descriptorGeneration(project));
				}
				JsonArray broken = projectsWithErrors(project);
				if (!broken.isEmpty()) {
					result.put("launchedWithCompileErrors", broken)
							.put("compileErrorPromptWas", compileErrorPromptWas)
							.put("compileErrorNote",
									"These do not compile; the launch-anyway prompt was answered yes, so failures may come from stale classes.");
				}
				if (asPlugin && !ui && base == null) {
					result.put("headless",
							"No workbench: tests that need a Display fail here, pass ui true for them.");
				}
				if (debug) {
					result.put("debug", Boolean.TRUE).put("debugNote",
							"A debug session, see eclipse_debug_status; a breakpoint set beforehand suspends the run.");
				}
				if (!asPlugin && project.hasNature(PLUGIN_NATURE)) {
					result.put("caveat",
							"'%s' is a plug-in project but was run as plain JUnit, so tests needing OSGi fail with errors such as 'The application has not been initialized', a null IExtensionRegistry or NoClassDefFoundError. Those are not test failures. Omit pluginTest to launch a platform."
									.formatted(projectName));
				}
				return McpToolResult.of(result.toString());
			} catch (CoreException | RuntimeException e) {
				if (!scheduled) {
					TestRunRegistry.failed(run, describe(e));
				}
				throw e;
			}
		} catch (CoreException e) {
			throw new McpToolException(
					"Could not run the tests of %s: %s".formatted(projectName, describe(e)), e);
		}
	}

	/**
	 * The projects the launch depends on that do not compile, transitively.
	 * The launch delegate checks the whole required closure, not just direct references.
	 */
	public static JsonArray projectsWithErrors(IProject project) {
		Set<String> seen = new LinkedHashSet<>();
		ArrayDeque<IProject> queue = new ArrayDeque<>(List.of(project));
		JsonArray broken = new JsonArray();
		while (!queue.isEmpty() && seen.size() < 500) {
			IProject current = queue.removeFirst();
			if (!current.isAccessible() || !seen.add(current.getName())) {
				continue;
			}
			if (hasErrors(current)) {
				broken.add(current.getName());
			}
			try {
				queue.addAll(List.of(current.getReferencedProjects()));
			} catch (CoreException | RuntimeException e) {
				// PDE can throw computing dynamic references on a stale bundle wiring
			}
		}
		return broken;
	}

	/** Compiler and build path errors only, since API Tools or manifest errors leave no stale classes. */
	private static boolean hasErrors(IProject project) {
		try {
			for (String type : List.of(IJavaModelMarker.JAVA_MODEL_PROBLEM_MARKER, IJavaModelMarker.BUILDPATH_PROBLEM_MARKER)) {
				if (project.findMaxProblemSeverity(type, true, IResource.DEPTH_INFINITE) == IMarker.SEVERITY_ERROR) {
					return true;
				}
			}
		} catch (CoreException e) {
			// a project whose markers cannot be read is not evidence either way
		}
		return false;
	}

	/** Whether the class or a supertype has a method of this name; parameters after the name are ignored. */
	private static boolean declaresMethod(IType type, String testMethod, IProgressMonitor monitor)
			throws JavaModelException {
		int parameters = testMethod.indexOf('(');
		String name = parameters < 0 ? testMethod : testMethod.substring(0, parameters);
		List<IType> types = new ArrayList<>(List.of(type));
		types.addAll(List.of(type.newSupertypeHierarchy(monitor).getAllSupertypes(type)));
		for (IType declaring : types) {
			for (IMethod method : declaring.getMethods()) {
				if (method.getElementName().equals(name)) {
					return true;
				}
			}
		}
		return false;
	}

	/** An exception with no message is useless to a caller; name the type at least. */
	private static String describe(Throwable e) {
		if (e.getMessage() != null && !e.getMessage().isBlank()) {
			return e.getMessage();
		}
		StackTraceElement[] frames = e.getStackTrace();
		return e.getClass().getName() + (frames.length == 0 ? "" : " at " + frames[0]);
	}

	/** The tests run inside a product or an application other than the IDE, on or off the UI thread. */
	public static void testIn(ILaunchConfigurationWorkingCopy configuration, String product, String application,
			boolean uiThread) {
		if (product != null || application != null) {
			// APPLICATION unset selects PDE's UI test application, which starts what is tested
			configuration.removeAttribute(IPDELauncherConstants.APPLICATION);
		}
		if (product != null) {
			configuration.setAttribute(IPDELauncherConstants.USE_PRODUCT, true);
			configuration.setAttribute(IPDELauncherConstants.PRODUCT, product);
		}
		if (application != null) {
			configuration.setAttribute(IPDELauncherConstants.USE_PRODUCT, product != null);
			configuration.setAttribute(IPDELauncherConstants.APP_TO_TEST, application);
		} else if (product != null) {
			configuration.removeAttribute(IPDELauncherConstants.APP_TO_TEST);
		}
		configuration.setAttribute(IPDELauncherConstants.RUN_IN_UI_THREAD, uiThread);
	}

	/** The saved JUnit launch configuration of this name, or {@code null} without a name. */
	private static ILaunchConfiguration savedConfiguration(String name) throws CoreException, McpToolException {
		if (name == null) {
			return null;
		}
		List<ILaunchConfiguration> matches = new ArrayList<>();
		for (ILaunchConfiguration candidate : DebugPlugin.getDefault().getLaunchManager().getLaunchConfigurations()) {
			if (candidate.getName().equals(name)) {
				matches.add(candidate);
			}
		}
		if (matches.size() != 1) {
			throw new McpToolException(matches.isEmpty() ? "No launch configuration named '%s'.".formatted(name)
					: "%d launch configurations are named '%s'.".formatted(Integer.valueOf(matches.size()), name));
		}
		String typeId = matches.get(0).getType().getIdentifier();
		if (!typeId.equals(PLUGIN_LAUNCH_TYPE) && !typeId.equals(LAUNCH_TYPE)) {
			throw new McpToolException("'%s' is a %s configuration, not JUnit or JUnit Plug-in Test.".formatted(name, typeId));
		}
		return matches.get(0);
	}

	private static boolean asPlugin(IProject project, ToolArguments args, ILaunchConfiguration base)
			throws CoreException {
		if (base != null) {
			return PLUGIN_LAUNCH_TYPE.equals(base.getType().getIdentifier());
		}
		String pluginTest = args.getString("pluginTest", "auto");
		return "true".equals(pluginTest) || ("auto".equals(pluginTest) && project.hasNature(PLUGIN_NATURE));
	}

	/**
	 * Configures a plug-in test launch with its own workspace and a headless application unless {@code ui} is set.
	 */
	private static void configurePlatform(ILaunchConfigurationWorkingCopy configuration, String runtimeWorkspace,
			boolean ui, boolean allWorkspacePlugins, String testBundle) {
		// APPLICATION set means a headless app, unset means the UI one; APP_TO_TEST is the UI product only
		if (ui) {
			configuration.removeAttribute(IPDELauncherConstants.APPLICATION);
			configuration.setAttribute(IPDELauncherConstants.APP_TO_TEST, "org.eclipse.ui.ide.workbench");
		} else {
			configuration.setAttribute(IPDELauncherConstants.APPLICATION, CORE_TEST_APPLICATION);
			configuration.removeAttribute(IPDELauncherConstants.APP_TO_TEST);
		}
		configuration.setAttribute(IPDELauncherConstants.USE_PRODUCT, false);
		configuration.setAttribute(IPDELauncherConstants.LOCATION,
				runtimeWorkspace == null ? "${workspace_loc}/../mcp-junit-workspace" : runtimeWorkspace);
		// cleared and never asked about: a prompt would block a call nobody is watching
		configuration.setAttribute(IPDELauncherConstants.DOCLEAR, true);
		configuration.setAttribute(IPDELauncherConstants.ASKCLEAR, false);
		configuration.setAttribute(IPDELauncherConstants.CONFIG_CLEAR_AREA, true);
		// USE_DEFAULT true makes PDE ignore the selection (BundleLauncherHelper.getMergedBundleMap), so it must follow
		// allWorkspacePlugins; AUTOMATIC_ADD true takes every workspace plug-in, which breaks UI launches with unbuilt copies
		configuration.setAttribute(IPDELauncherConstants.USE_DEFAULT, allWorkspacePlugins);
		configuration.setAttribute(IPDELauncherConstants.AUTOMATIC_ADD, allWorkspacePlugins);
		configuration.setAttribute(IPDELauncherConstants.AUTOMATIC_INCLUDE_REQUIREMENTS, true);
		if (!allWorkspacePlugins && testBundle != null) {
			configuration.setAttribute(IPDELauncherConstants.SELECTED_WORKSPACE_BUNDLES, Set.of(testBundle));
		}
	}

	/**
	 * Workspace plug-in projects PDE reports errors on, which a UI test launch
	 * takes with it because every workspace plug-in is on its bundle list.
	 * Markers only, no build, so with auto-build off an empty answer proves nothing.
	 */
	private static JsonObject unbuiltWorkspacePlugins() {
		JsonArray projects = new JsonArray();
		int total = 0;
		try {
			IMarker[] markers = ResourcesPlugin.getWorkspace().getRoot()
					.findMarkers("org.eclipse.pde.core.problem", true, IResource.DEPTH_INFINITE);
			Set<String> named = new LinkedHashSet<>();
			for (IMarker marker : markers) {
				if (marker.getAttribute(IMarker.SEVERITY, IMarker.SEVERITY_INFO) != IMarker.SEVERITY_ERROR) {
					continue;
				}
				total++;
				if (named.size() < MAX_PREFLIGHT_PROJECTS && marker.getResource().getProject() != null) {
					named.add(marker.getResource().getProject().getName());
				}
			}
			named.forEach(projects::add);
		} catch (CoreException e) {
			return null;
		}
		boolean autoBuilding = ResourcesPlugin.getWorkspace().isAutoBuilding();
		if (total == 0 && autoBuilding) {
			return null;
		}
		return new JsonObject().put("projects", projects)
				.put("total", Integer.valueOf(total))
				.put("truncated", Boolean.valueOf(projects.size() < total))
				.put("autoBuilding", Boolean.valueOf(autoBuilding))
				.put("note",
						"With workspacePlugins all, a workspace plug-in without compiled classes shadows the installed one and the run reports no tests; with total 0, build first.");
	}

	/**
	 * Builds the projects going into the launch, when anything else would not.
	 * The OSGI-INF descriptors are written by the DS builder, so current class files can still come with stale descriptors.
	 */
	private static JsonObject buildForLaunch(IProject project, String buildFirst, IProgressMonitor monitor) {
		boolean autoBuilding = ResourcesPlugin.getWorkspace().isAutoBuilding();
		boolean full = "full".equals(buildFirst);
		boolean wanted = full || ("auto".equals(buildFirst) && !autoBuilding);
		IProgressMonitor bounded = WorkspaceSync.untilBudget(monitor);
		// the refresh may just have started an auto-build
		if (!"never".equals(buildFirst) && !WorkspaceSync.waitForBuild(bounded)) {
			throw new OperationCanceledException();
		}
		JsonObject result = new JsonObject().put("requested", buildFirst)
				.put("autoBuilding", Boolean.valueOf(autoBuilding));
		if (!wanted) {
			result.put("built", Boolean.FALSE);
			if ("never".equals(buildFirst)) {
				result.put("note",
						"Nothing was refreshed or built, so this launch may use stale artefacts; pass buildFirst auto or full.");
			}
			return result;
		}
		JsonArray builtProjects = new JsonArray();
		long started = System.nanoTime();
		try {
			// dependencies first, or the tests compile against their old classes
			for (IProject each : ResourcesPlugin.getWorkspace()
					.computeProjectOrder(launchProjects(project).toArray(IProject[]::new)).projects) {
				// descriptors come from a compilation participant, so an incremental build may write none
				each.build(full ? IncrementalProjectBuilder.FULL_BUILD
						: IncrementalProjectBuilder.INCREMENTAL_BUILD, bounded);
				builtProjects.add(each.getName());
			}
		} catch (OperationCanceledException e) {
			throw e;
		} catch (CoreException | RuntimeException e) {
			return result.put("built", Boolean.FALSE).put("projects", builtProjects)
					.put("reason", String.valueOf(e.getMessage()));
		}
		return result.put("built", Boolean.TRUE).put("kind", full ? "full" : "incremental")
				.put("projects", builtProjects)
				.put("elapsedMillis", Long.valueOf((System.nanoTime() - started) / 1_000_000L));
	}

	private static McpToolResult overlapping(TestRunRegistry.Run active) {
		return McpToolResult.error(
				"A test run is already in progress (%s). Two overlapping runs share JDT's AST parser and can fail with an IllegalStateException, so this one is refused; poll eclipse_get_test_results for the active run first."
						.formatted(active.id()));
	}

	/** Reads outside edits of the test project and its dependencies, and returns why it could not, or null. */
	private static String refreshAll(IProject project, IProgressMonitor monitor) throws McpToolException {
		try {
			for (IProject each : launchProjects(project)) {
				String note = refresh(each, monitor);
				if (note != null) {
					return note;
				}
			}
			return null;
		} catch (CoreException e) {
			throw new McpToolException("Could not read the project references", e);
		}
	}

	private static String refresh(IResource resource, IProgressMonitor monitor) throws McpToolException {
		try {
			return WorkspaceSync.refreshWithinBudget(resource, monitor);
		} catch (CoreException e) {
			throw new McpToolException("Could not refresh the projects", e);
		}
	}

	/** The test project and what it references, which is what the launch runs. */
	static List<IProject> launchProjects(IProject project) throws CoreException {
		LinkedHashMap<String, IProject> found = new LinkedHashMap<>();
		ArrayDeque<IProject> queue = new ArrayDeque<>(List.of(project));
		while (!queue.isEmpty() && found.size() < 200) {
			IProject current = queue.removeFirst();
			if (!current.isAccessible() || found.putIfAbsent(current.getName(), current) != null) {
				continue;
			}
			try {
				queue.addAll(List.of(current.getReferencedProjects()));
			} catch (RuntimeException e) {
				// PDE can throw while it computes the references, which must not fail the run or its results
			}
		}
		return List.copyOf(found.values());
	}

	/**
	 * Whether the test project generates its declarative services descriptors.
	 * Off by platform default and set per project, so it is always reported.
	 */
	private static JsonObject descriptorGeneration(IProject project) {
		String qualifier = "org.eclipse.pde.ds.annotations";
		var lookup = Platform.getPreferencesService();
		var scopes = new IScopeContext[] {
				new ProjectScope(project),
				InstanceScope.INSTANCE };
		boolean enabled = lookup.getBoolean(qualifier, "enabled", false, scopes);
		String path = lookup.getString(qualifier, "path", "OSGI-INF", scopes);
		int descriptors = 0;
		try {
			var folder = project.getFolder(path);
			if (folder.exists()) {
				for (var member : folder.members()) {
					if (member.getName().endsWith(".xml")) {
						descriptors++;
					}
				}
			}
		} catch (CoreException e) {
			descriptors = -1;
		}
		JsonObject result = new JsonObject().put("enabled", Boolean.valueOf(enabled))
				.put("project", project.getName()).put("path", path)
				.put("descriptorsOnDisk", Integer.valueOf(descriptors));
		if (!enabled) {
			return result.put("note",
					"This project does NOT generate its OSGi declarative services descriptors: org.eclipse.pde.ds.annotations/enabled is false for it, which is the platform default, and a project that wants them turns it on in its own .settings. A plug-in launch reads those files off disk, so a component whose descriptor is missing registers with the wrong services and the launched platform misbehaves in ways that look nothing like a descriptor problem. Turning the preference on changes nothing by itself: the descriptors are written by a compilation participant, so only sources that are actually recompiled produce them. Set the preference, then run once with buildFirst full.");
		}
		if (descriptors == 0) {
			return result.put("note",
					"Descriptor generation is on for this project but nothing is under %s, which is what a project looks like when the preference was turned on and nothing has been recompiled since. The descriptors come from a compilation participant, so run once with buildFirst full."
							.formatted(path));
		}
		return result;
	}

	/**
	 * Sends a UI run to another X display.
	 * GDK_BACKEND goes with it because GTK otherwise takes the Wayland compositor and ignores the display.
	 */
	private static JsonObject applyDisplay(ILaunchConfigurationWorkingCopy configuration, String display) {
		if (display == null) {
			return null;
		}
		String windowSystem = Platform.getWS();
		JsonObject result = new JsonObject().put("requested", display)
				.put("windowSystem", windowSystem);
		if (!"gtk".equals(windowSystem)) {
			return result.put("applied", Boolean.FALSE)
					.put("reason",
							"DISPLAY only redirects an X11 toolkit, and this IDE runs on the %s window system, where SWT does not draw through X11. The run will open on the usual screen."
									.formatted(windowSystem));
		}
		Map<String, String> environment = new HashMap<>();
		try {
			environment.putAll(configuration.getAttribute(ILaunchManager.ATTR_ENVIRONMENT_VARIABLES,
					Map.<String, String>of()));
		} catch (CoreException e) {
			// an unreadable saved environment is replaced rather than failing the run
		}
		environment.put("DISPLAY", display);
		environment.put("GDK_BACKEND", "x11");
		configuration.setAttribute(ILaunchManager.ATTR_ENVIRONMENT_VARIABLES, environment);
		configuration.setAttribute(ILaunchManager.ATTR_APPEND_ENVIRONMENT_VARIABLES, true);
		return result.put("applied", Boolean.TRUE)
				.put("variables", "DISPLAY=%s, GDK_BACKEND=x11".formatted(display))
				.put("note",
						"The workbench opens on that display rather than on this screen. Nothing here starts or checks it: a launch against a display that is not running fails in the launched process, not in this answer.");
	}

	/** How the run would be launched, which a dry run has to report as well. */
	private static String launchedAs(IProject project, ToolArguments args, ILaunchConfiguration base)
			throws CoreException {
		if (base != null) {
			return "configuration";
		}
		boolean ui = args.getBoolean("ui", false) || args.getString("product") != null
				|| args.getString("application") != null;
		return asPlugin(project, args, null) ? (ui ? "pluginTest-ui" : "pluginTest") : "junit";
	}

	private static JsonObject dryRun(IJavaProject javaProject, IType type, IProgressMonitor monitor, int maxResults,
			String launchedAs, String vmArguments, String kind) throws CoreException {
		List<String> names = new ArrayList<>();
		JsonObject result = new JsonObject().put("dryRun", Boolean.TRUE)
				.put("testKind", kind)
				.put("launchedAs", launchedAs);
		if (vmArguments != null && !vmArguments.isBlank()) {
			result.put("vmArguments", vmArguments);
		}
		try {
			for (IType candidate : JUnitCore.findTestTypes(type == null ? javaProject : type, monitor)) {
				names.add(candidate.getFullyQualifiedName());
			}
		} catch (JavaModelException | RuntimeException e) {
			// JDT descends into an anonymous type inside a lambda and fails for the whole project
			int skipped = perTypeScan(javaProject, monitor, names);
			result.put("scan", "perType")
					.put("skippedTypes", Integer.valueOf(skipped))
					.put("scanNote",
							"The project-wide scan of JDT failed with '%s', so the types were collected one at a time and %d of them were skipped. The list may therefore be incomplete."
									.formatted(String.valueOf(e.getMessage()), Integer.valueOf(skipped)));
		}
		names.sort(String::compareTo);
		JsonArray types = JsonArray.of(names.stream().limit(maxResults).toList());
		return result.put("total", Integer.valueOf(names.size()))
				.put("truncated", Boolean.valueOf(names.size() > maxResults))
				.put("testTypes", types);
	}

	/**
	 * Asks JDT per top level type so one unresolvable type costs only itself, and returns how many were skipped.
	 */
	private static int perTypeScan(IJavaProject javaProject, IProgressMonitor monitor, List<String> into)
			throws JavaModelException {
		int skipped = 0;
		for (IPackageFragment fragment : javaProject.getPackageFragments()) {
			if (fragment.getKind() != IPackageFragmentRoot.K_SOURCE) {
				continue;
			}
			for (ICompilationUnit unit : fragment.getCompilationUnits()) {
				for (IType candidate : unit.getTypes()) {
					try {
						for (IType test : JUnitCore.findTestTypes(candidate, monitor)) {
							into.add(test.getFullyQualifiedName());
						}
					} catch (CoreException | RuntimeException e) {
						skipped++;
					}
				}
			}
		}
		return skipped;
	}

	/**
	 * The test kind JDT's launch delegate expects for the element, which tells JUnit 5 from JUnit 6 and,
	 * given the test class, a {@code @RunWith(JUnitPlatform)} class from a Jupiter one.
	 */
	private static String testKind(IJavaElement element) {
		return TestKindRegistry.getContainerTestKindId(element);
	}
}
