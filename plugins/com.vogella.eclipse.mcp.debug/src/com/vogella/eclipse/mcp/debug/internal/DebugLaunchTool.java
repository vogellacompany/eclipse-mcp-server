package com.vogella.eclipse.mcp.debug.internal;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunchConfiguration;
import org.eclipse.debug.core.ILaunchConfigurationType;
import org.eclipse.debug.core.ILaunchConfigurationWorkingCopy;
import org.eclipse.debug.core.ILaunchManager;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.launching.IJavaLaunchConfigurationConstants;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.CompileErrorPrompt;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.LaunchAttributes;
import com.vogella.eclipse.mcp.core.LaunchDialogs;
import com.vogella.eclipse.mcp.core.LaunchOptions;
import com.vogella.eclipse.mcp.core.LaunchRecording;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Starts a debug session, from a saved launch configuration or from a project and
 * a main type, and answers with the session id.
 */
public final class DebugLaunchTool implements IMcpTool {

	private static final String JAVA_APPLICATION = IJavaLaunchConfigurationConstants.ID_JAVA_APPLICATION;

	/**
	 * Keeps a launch nobody is watching from asking a question: without these a
	 * suspend raises the modal perspective switch prompt, which blocks the IDE.
	 * The marker is what tells an adopted session apart from one a person started.
	 */
	static void unattended(org.eclipse.debug.core.ILaunchConfigurationWorkingCopy configuration) {
		configuration.setAttribute(LaunchAttributes.TARGET_DEBUG_PERSPECTIVE,
				LaunchAttributes.PERSPECTIVE_NONE);
		configuration.setAttribute(LaunchAttributes.TARGET_RUN_PERSPECTIVE,
				LaunchAttributes.PERSPECTIVE_NONE);
		configuration.setAttribute(LaunchAttributes.STARTED_BY_MCP, true);
		configuration.setAttribute(LaunchAttributes.PRIVATE, true);
	}

	@Override
	public String getName() {
		return "eclipse_debug_launch"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Starts a launch configuration, or project plus mainType, under the debugger and returns a sessionId. STARTS A PROCESS THAT RUNS PROJECT CODE. Sessions are terminated after autoTerminateAfterSeconds. A blocking dialog fails the call and is reported under dialogs; the launch continues once it is answered."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "configuration":           {"type":"string","description":"Existing launch configuration name."},
				    "project":                 {"type":"string","description":"Project of mainType, or of the configuration if the name is ambiguous."},
				    "mainType":                {"type":"string","description":"Fully qualified main class."},
				    "arguments":               {"type":"string"},
				    "vmArguments":             {"type":"string"},
				    "stopInMain":              {"type":"boolean","default":false,"description":"Suspend at the start of main."},
				    "autoTerminateAfterSeconds":{"type":"integer","default":900,"minimum":0,"maximum":86400,"description":"TERMINATES the program after this time."},
				    "waitForSuspendSeconds":   {"type":"integer","default":20,"minimum":0,"maximum":25,"description":"Wait for the first suspend."},
				    "maxResults":              {"type":"integer","default":50,"minimum":1,"maximum":500,"description":"Threads, and lines per dialog."},
				    "mode":                    {"type":"string","enum":["debug","run"],"default":"debug","description":"'run' starts without debugger, e.g. for profiling."},
				    "replaceExisting":         {"type":"boolean","default":true,"description":"TERMINATES a running launch of this configuration started by this server."},
				    "quiet":                   {"type":"boolean","default":true,"description":"Temporarily disable suspend on uncaught exceptions and compile errors and the perspective switch prompt."},
				    "environment":             {"type":"object","additionalProperties":{"type":"string"},"description":"Extra environment variables; the saved configuration is not changed."},
				    "waitForOutput":           {"type":"string","description":"Regex to await in stdout or stderr; answers ready, terminated or timedOut."},
				    "waitForPort":             {"type":"integer","minimum":1,"maximum":65535,"description":"Wait until localhost accepts TCP on this port."},
				    "readyTimeoutSeconds":     {"type":"integer","default":20,"minimum":1,"maximum":25,"description":"Limit for waitForOutput and waitForPort."},
				    "flightRecordingSeconds":  {"type":"integer","default":0,"minimum":0,"maximum":3600,"description":"End the recording after this long while the program runs; 0 writes it only at exit."},
				    "flightRecording":         {"type":"string","enum":["off","default","profile"],"default":"off","description":"Record the launched JVM with Java Flight Recorder."},
				    "allowAdvancedOptions":{"type":"boolean","default":false,"description":"Permit agents, argument files and code-loading environment variables; only when the user asked for them."}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	/** Refuses agents and code-loading environment variables, whether the call or the saved configuration brings them. */
	static void checkOptions(ILaunchConfiguration configuration, boolean allowed) throws McpToolException {
		try {
			LaunchOptions.check(
					configuration.getAttribute(IJavaLaunchConfigurationConstants.ATTR_VM_ARGUMENTS, (String) null),
					configuration.getAttribute(ILaunchManager.ATTR_ENVIRONMENT_VARIABLES, Map.<String, String>of()),
					allowed);
		} catch (CoreException e) {
			throw new McpToolException("Could not read the launch configuration: %s".formatted(e.getMessage()), e); //$NON-NLS-1$
		}
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String outputPattern = args.getString("waitForOutput"); //$NON-NLS-1$
		int readyPort = args.getInt("waitForPort", 0, 0, 65535); //$NON-NLS-1$
		boolean wantsReady = outputPattern != null || readyPort > 0;
		java.util.regex.Pattern ready;
		try {
			ready = outputPattern == null ? null : java.util.regex.Pattern.compile(outputPattern);
		} catch (java.util.regex.PatternSyntaxException e) {
			throw new McpToolException("waitForOutput is not a valid regular expression: %s".formatted(e.getDescription())); //$NON-NLS-1$
		}
		// a readiness wait replaces the default suspend wait, which would only delay a running program
		int waitForSuspend = args.getInt("waitForSuspendSeconds", wantsReady ? 0 : 20, 0, 25); //$NON-NLS-1$
		ILaunchConfigurationWorkingCopy configuration;
		try {
			configuration = configuration(args);
		} catch (CoreException e) {
			throw new McpToolException("Could not build the launch configuration: %s".formatted(e.getMessage()), e);
		}
		applyEnvironment(configuration, arguments);
		checkOptions(configuration, args.getBoolean(LaunchOptions.ALLOW, false));
		int recordingSeconds = args.getInt("flightRecordingSeconds", 0, 0, 3600); //$NON-NLS-1$
		Path recordingFile = record(configuration, args.getString("flightRecording", "off"), //$NON-NLS-1$ //$NON-NLS-2$
				recordingSeconds);
		String mode = "run".equals(args.getString("mode", "debug")) ? ILaunchManager.RUN_MODE //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				: ILaunchManager.DEBUG_MODE;
		try {
			long started = System.nanoTime();
			DebugSessionRegistry registry = DebugSessionRegistry.getInstance();
			// refused before replaceExisting, which would otherwise end the running program for a call that fails
			DebugSessionRegistry.Session blocking = registry.starting(configuration.getName());
			if (blocking != null) {
				return starting(configuration.getName(), blocking, args.getInt("maxResults", 50, 1, 500)); //$NON-NLS-1$
			}
			JsonObject replaced = args.getBoolean("replaceExisting", true) //$NON-NLS-1$
					? replaceExisting(registry, configuration.getName())
					: null;
			DebugSessionRegistry.Session session = registry.prepare(configuration.getName());
			if (session == null) {
				return starting(configuration.getName(), registry.starting(configuration.getName()),
						args.getInt("maxResults", 50, 1, 500)); //$NON-NLS-1$
			}
			if (args.getBoolean("quiet", true)) { //$NON-NLS-1$
				session.holdQuiet();
			}
			int idle = args.getInt("autoTerminateAfterSeconds", 900, 0, 86_400); //$NON-NLS-1$
			if (idle > 0) {
				registry.scheduleAutoTerminate(session, idle);
			}
			int maxResults = args.getInt("maxResults", 50, 1, 500); //$NON-NLS-1$
			LaunchDialogs.Watch dialogs = LaunchDialogs.watch();
			AtomicBoolean launchReturned = new AtomicBoolean();
			// launching happens in a job: creating the JVM takes seconds, and doing it on
			// the calling thread would hold the request open for all of it; it is named as
			// Eclipse names its own, since the progress area shows it to whoever watches the IDE
			org.eclipse.core.runtime.jobs.Job.create("Launching " + configuration.getName(), progress -> { //$NON-NLS-1$
				// the same prompt eclipse_run_tests answers: launching a project with
				// compile errors otherwise opens a modal dialog and the launch waits for
				// a person who does not know they are being asked
				CompileErrorPrompt.suppress();
				try {
					org.eclipse.debug.core.ILaunch launched = configuration.launch(mode, progress);
					if (!session.registered()) {
						// a run mode launch produces no adoptable launch event
						registry.attachLaunched(session, launched);
					}
				} catch (CoreException | RuntimeException e) {
					registry.fail(session, e.getMessage() == null ? String.valueOf(e) : e.getMessage());
				} finally {
					launchReturned.set(true);
					CompileErrorPrompt.restore();
					// an uncaught Error or a missing launch must not leave the name pending forever
					if (!session.registered()) {
						registry.fail(session, "The launch produced no debug session."); //$NON-NLS-1$
					}
				}
				return org.eclipse.core.runtime.Status.OK_STATUS;
			}).schedule();

			long registrationWait = Math.max(1, Math.min(
					CallBudget.maxWaitSeconds() - (System.nanoTime() - started) / 1_000_000_000L,
					Math.max(waitForSuspend, 10)));
			List<LaunchDialogs.Dialog> holding = dialogs.active()
					? awaitStart(session, launchReturned, dialogs, registrationWait, maxResults)
					: List.of();
			if (!holding.isEmpty()) {
				return blocked(session, holding);
			}
			if (!session.awaitRegistration(dialogs.active() ? 0 : registrationWait)) {
				String message = ("The JVM of session %s did not come up within %d seconds. %s") //$NON-NLS-1$
						.formatted(session.id(), Long.valueOf(registrationWait),
								session.failure() == null
										? "It may still be starting, and a second launch of this configuration is refused until it comes up or fails." //$NON-NLS-1$
										: session.failure());
				List<LaunchDialogs.Dialog> open = LaunchDialogs.modal(maxResults);
				if (open.isEmpty()) {
					return McpToolResult.error(message);
				}
				return McpToolResult.error(new JsonObject().put("message", //$NON-NLS-1$
						message + " A modal dialog that was already open may be what holds it.") //$NON-NLS-1$
						.put("sessionId", session.id()) //$NON-NLS-1$
						.put("dialogs", LaunchDialogs.describe(open)).toString()); //$NON-NLS-1$
			}
			if (session.failure() != null && session.launch() == null) {
				return McpToolResult
						.error("The launch failed: %s".formatted(session.failure())); //$NON-NLS-1$
			}
			int maxThreads = args.getInt("maxResults", 50, 1, 500); //$NON-NLS-1$
			JsonObject readiness = wantsReady
					? awaitReady(session, ready, readyPort, args.getInt("readyTimeoutSeconds", 20, 1, 25), started) //$NON-NLS-1$
					: null;
			JsonObject json;
			if (waitForSuspend > 0 && !session.suspended()) {
				DebugSessionRegistry.SuspendSignal signal = registry.onNextSuspend(session);
				long remaining = CallBudget.maxWaitSeconds() - (System.nanoTime() - started) / 1_000_000_000L;
				long waited = Math.max(0, Math.min(waitForSuspend, remaining));
				boolean arrived = signal.await(waited);
				json = DebugSupport.sessionJson(session, maxThreads);
				if (!arrived && !session.suspended()) {
					String note = waited < waitForSuspend
							? "No suspend within the %d seconds the call timeout left after the launch; the program is probably still running. Poll eclipse_debug_status with waitForSuspendSeconds to keep waiting." //$NON-NLS-1$
							: "No suspend within %d seconds; the program is probably still running. Poll eclipse_debug_status with waitForSuspendSeconds to keep waiting."; //$NON-NLS-1$
					json.put("timedOut", Boolean.TRUE).put("waitNote", note.formatted(Long.valueOf(waited))); //$NON-NLS-1$ //$NON-NLS-2$
				} else {
					json.put("timedOut", Boolean.FALSE); //$NON-NLS-1$
				}
			} else {
				json = DebugSupport.sessionJson(session, maxThreads);
			}
			if (!cameUp(session, launchReturned)) {
				holding = dialogs.confirm(maxResults);
				if (!holding.isEmpty()) {
					return blocked(session, holding);
				}
			}
			json.put("note", "The session ends with eclipse_debug_control action terminate; it also terminates by itself after autoTerminateAfterSeconds."); //$NON-NLS-1$ //$NON-NLS-2$
			if (recordingFile != null) {
				json.put("flightRecordingFile", recordingFile.toString()) //$NON-NLS-1$
						.put("flightRecordingNote", //$NON-NLS-1$
								LaunchRecording.note(recordingFile, recordingSeconds));
			}
			if (readiness != null) {
				json.put("ready", readiness.remove("ready")).put("readiness", readiness); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			}
			json.put("mode", mode); //$NON-NLS-1$
			if (replaced != null) {
				json.put("replaced", replaced); //$NON-NLS-1$
			}
			if (args.getBoolean("quiet", true)) { //$NON-NLS-1$
				json.put("quiet", new JsonObject().put("applied", Boolean.TRUE) //$NON-NLS-1$ //$NON-NLS-2$
						.put("note", //$NON-NLS-1$
								"Suspend on uncaught exceptions, suspend on compilation errors and the perspective switch question are off while this launch runs, and go back to their previous values when it ends. They are not breakpoints, so eclipse_list_breakpoints never showed them.")); //$NON-NLS-1$
			}
			DebugSupport.describeProcesses(json, session);
			if (session.terminated()) {
				json.put("outputNote", //$NON-NLS-1$
						"The program has already ended; read its console and exit code with eclipse_get_launch_output for this sessionId, with includeLog for the log of a launched Eclipse application."); //$NON-NLS-1$
			}
			return McpToolResult.of(json.toString());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new McpToolException("Interrupted while waiting for the debug session to start.", e);
		}
	}

	/** Waits until the program is there, the launch gave up, or a new dialog holds it, which is the answer then. */
	private static List<LaunchDialogs.Dialog> awaitStart(DebugSessionRegistry.Session session,
			AtomicBoolean launchReturned, LaunchDialogs.Watch dialogs, long seconds, int maxResults)
			throws InterruptedException {
		long deadline = System.nanoTime() + seconds * 1_000_000_000L;
		while (session.failure() == null && !cameUp(session, launchReturned) && System.nanoTime() < deadline) {
			List<LaunchDialogs.Dialog> holding = dialogs.poll(maxResults);
			if (!holding.isEmpty() && !cameUp(session, launchReturned)) {
				return holding;
			}
			Thread.sleep(250);
		}
		return List.of();
	}

	/** A launch is registered before its delegate runs, so registration alone says nothing about the program. */
	private static boolean cameUp(DebugSessionRegistry.Session session, AtomicBoolean launchReturned) {
		org.eclipse.debug.core.ILaunch launch = session.launch();
		return launch != null
				&& (launchReturned.get() || launch.getProcesses().length > 0 || launch.getDebugTargets().length > 0);
	}

	private static McpToolResult blocked(DebugSessionRegistry.Session session, List<LaunchDialogs.Dialog> holding) {
		return McpToolResult.error(new JsonObject()
				.put("message", LaunchDialogs.blockedBy(holding) //$NON-NLS-1$
						+ " Then poll eclipse_debug_status with this sessionId.") //$NON-NLS-1$
				.put("sessionId", session.id()) //$NON-NLS-1$
				.put("dialogOpen", Boolean.TRUE) //$NON-NLS-1$
				.put("dialogs", LaunchDialogs.describe(holding)).toString()); //$NON-NLS-1$
	}

	/**
	 * Ends a still running launch of the same configuration that this server
	 * started, so the new one does not meet the old one's workspace lock.
	 */
	private static JsonObject replaceExisting(DebugSessionRegistry registry, String configName) {
		JsonArray ended = new JsonArray();
		boolean allGone = true;
		for (DebugSessionRegistry.Session previous : registry.liveStartedByMcp(configName)) {
			boolean gone = DebugSessionRegistry.terminateAndWait(previous, 10);
			allGone &= gone;
			ended.add(new JsonObject().put("sessionId", previous.id()).put("processGone", Boolean.valueOf(gone))); //$NON-NLS-1$ //$NON-NLS-2$
		}
		if (ended.size() == 0) {
			return null;
		}
		JsonObject json = new JsonObject().put("sessions", ended); //$NON-NLS-1$
		if (!allGone) {
			json.put("warning", //$NON-NLS-1$
					"One of them had not actually ended within ten seconds. It may still hold the workspace lock, in which case this launch stops inside its own process with a dialog no tool here can reach."); //$NON-NLS-1$
		}
		return json;
	}

	/**
	 * Waits until the output matches, the port accepts a connection, the program ends or the budget
	 * is spent; every outcome is an answer, not an error.
	 */
	private static JsonObject awaitReady(DebugSessionRegistry.Session session, java.util.regex.Pattern pattern,
			int port, int seconds, long startedNanos) throws InterruptedException {
		long left = CallBudget.maxWaitSeconds() - (System.nanoTime() - startedNanos) / 1_000_000_000L;
		long deadline = System.nanoTime() + Math.max(0, Math.min(seconds, left)) * 1_000_000_000L;
		JsonObject result = new JsonObject();
		boolean suspendSeen = false;
		while (true) {
			if (pattern != null && pattern.matcher(GetLaunchOutputTool.contents(session.launch())).find()) {
				return result.put("ready", Boolean.TRUE).put("by", "output"); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			}
			if (port > 0 && accepts(port)) {
				return result.put("ready", Boolean.TRUE).put("by", "port"); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			}
			if (session.terminated()) {
				return result.put("ready", Boolean.FALSE).put("terminated", Boolean.TRUE).put("note", //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
						"The program ended before it was ready; exit code and the last output are in processes and processOutputTail, and eclipse_get_launch_output has the rest."); //$NON-NLS-1$
			}
			if (session.suspended()) {
				// a program calling System.exit shows its threads suspended for a moment while the VM dies
				if (suspendSeen) {
					return result.put("ready", Boolean.FALSE).put("suspended", Boolean.TRUE).put("note", //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
							"The program suspended before it was ready."); //$NON-NLS-1$
				}
				suspendSeen = true;
			} else {
				suspendSeen = false;
			}
			if (System.nanoTime() >= deadline) {
				return result.put("ready", Boolean.FALSE).put("timedOut", Boolean.TRUE).put("note", //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
						"Not ready within the wait; the program is still running. Poll eclipse_get_launch_output."); //$NON-NLS-1$
			}
			Thread.sleep(200);
		}
	}

	private static boolean accepts(int port) {
		for (String host : new String[] { "127.0.0.1", "::1" }) { //$NON-NLS-1$ //$NON-NLS-2$
			try (java.net.Socket socket = new java.net.Socket()) {
				socket.connect(new java.net.InetSocketAddress(host, port), 200);
				return true;
			} catch (java.io.IOException e) {
				// try the other loopback address
			}
		}
		return false;
	}

	/** Merges the variables over the configuration's own; the working copy is launched, never saved. */
	private static void applyEnvironment(ILaunchConfigurationWorkingCopy configuration, Map<String, Object> arguments)
			throws McpToolException {
		if (arguments == null || !(arguments.get("environment") instanceof Map<?, ?> extra) || extra.isEmpty()) { //$NON-NLS-1$
			return;
		}
		try {
			Map<String, String> merged = new java.util.LinkedHashMap<>(
					configuration.getAttribute(ILaunchManager.ATTR_ENVIRONMENT_VARIABLES, Map.<String, String>of()));
			extra.forEach((name, value) -> merged.put(String.valueOf(name), String.valueOf(value)));
			configuration.setAttribute(ILaunchManager.ATTR_ENVIRONMENT_VARIABLES, merged);
			configuration.setAttribute(ILaunchManager.ATTR_APPEND_ENVIRONMENT_VARIABLES, true);
		} catch (CoreException e) {
			throw new McpToolException("Could not read the environment of the launch configuration: %s" //$NON-NLS-1$
					.formatted(e.getMessage()), e);
		}
	}

	/**
	 * Adds the flight recorder flag to whatever VM arguments the configuration
	 * already carries, saved ones included, and answers where it will write.
	 *
	 * @return {@code null} when no recording was asked for
	 */
	private static Path record(ILaunchConfigurationWorkingCopy configuration, String settings,
			int seconds) {
		if (!LaunchRecording.wanted(settings)) {
			return null;
		}
		Path file = LaunchRecording.fileFor(configuration.getName());
		String existing = null;
		try {
			existing = configuration.getAttribute(IJavaLaunchConfigurationConstants.ATTR_VM_ARGUMENTS, (String) null);
		} catch (CoreException e) {
			// unreadable VM arguments are not a reason to lose the recording
		}
		configuration.setAttribute(IJavaLaunchConfigurationConstants.ATTR_VM_ARGUMENTS,
				LaunchRecording.appendTo(existing,
						LaunchRecording.vmArgument(settings, file, seconds)));
		return file;
	}

	private static McpToolResult starting(String name, DebugSessionRegistry.Session session, int maxResults) {
		String message = ("A launch of '%s' started through MCP is still starting as session %s. " //$NON-NLS-1$
				+ "Poll eclipse_debug_status with that sessionId, or launch again once it has come up or failed.") //$NON-NLS-1$
				.formatted(name, session == null ? "(unknown)" : session.id()); //$NON-NLS-1$
		List<LaunchDialogs.Dialog> open = LaunchDialogs.modal(maxResults);
		if (open.isEmpty()) {
			return McpToolResult.error(message);
		}
		return McpToolResult.error(new JsonObject()
				.put("message", message + " A modal dialog is open and may be what holds it.") //$NON-NLS-1$ //$NON-NLS-2$
				.put("dialogs", LaunchDialogs.describe(open)).toString()); //$NON-NLS-1$
	}

	/**
	 * Two projects can each share a configuration of the same name, and the launch manager
	 * lists them in no particular order, so taking the first one would start either.
	 */
	private static ILaunchConfiguration pick(String name, List<ILaunchConfiguration> matches, String projectName)
			throws McpToolException {
		if (matches.size() == 1) {
			return matches.get(0);
		}
		if (projectName != null) {
			List<ILaunchConfiguration> inProject = matches.stream().filter(candidate -> candidate.getFile() != null
					&& candidate.getFile().getProject().getName().equals(projectName)).toList();
			if (inProject.size() == 1) {
				return inProject.get(0);
			}
			throw new McpToolException("None of the launch configurations named '%s' is stored in project '%s'. They are stored at: %s" //$NON-NLS-1$
					.formatted(name, projectName, locations(matches)));
		}
		throw new McpToolException(
				"%d launch configurations are named '%s', stored at: %s. Pass 'project' to say which one to start." //$NON-NLS-1$
						.formatted(Integer.valueOf(matches.size()), name, locations(matches)));
	}

	private static String locations(List<ILaunchConfiguration> configurations) {
		return String.join(", ", configurations.stream().map(configuration -> configuration.getFile() != null //$NON-NLS-1$
				? configuration.getFile().getFullPath().toString()
				: "(local to the workspace metadata)").toList()); //$NON-NLS-1$
	}

	private ILaunchConfigurationWorkingCopy configuration(ToolArguments args)
			throws McpToolException, CoreException {
		String name = args.getString("configuration"); //$NON-NLS-1$
		ILaunchManager manager = DebugPlugin.getDefault().getLaunchManager();
		if (name != null) {
			List<String> names = new ArrayList<>();
			List<ILaunchConfiguration> matches = new ArrayList<>();
			for (ILaunchConfiguration candidate : manager.getLaunchConfigurations()) {
				names.add(candidate.getName());
				if (candidate.getName().equals(name)) {
					matches.add(candidate);
				}
			}
			if (matches.isEmpty()) {
				throw new McpToolException(
						"No launch configuration named '%s'. Existing ones: %s".formatted(name, String.join(", ", names))); //$NON-NLS-1$ //$NON-NLS-2$
			}
			return pick(name, matches, args.getString("project")).getWorkingCopy(); //$NON-NLS-1$
		}
		String projectName = args.getString("project"); //$NON-NLS-1$
		String mainType = args.getString("mainType"); //$NON-NLS-1$
		if (projectName == null || mainType == null) {
			throw new McpToolException(
					"Give 'configuration', or both 'project' and 'mainType'."); //$NON-NLS-1$
		}
		IProject project = ResourcesPlugin.getWorkspace().getRoot().getProject(projectName);
		if (!project.isAccessible()) {
			throw new McpToolException(ToolErrors.noOpenProjectMessage(projectName));
		}
		IJavaProject javaProject = JavaCore.create(project);
		if (javaProject == null || !javaProject.exists()) {
			throw new McpToolException("'%s' is not a Java project.".formatted(projectName)); //$NON-NLS-1$
		}
		IType type = javaProject.findType(mainType);
		if (type == null) {
			throw new McpToolException("No type '%s' resolvable from project '%s'.".formatted(mainType, projectName)); //$NON-NLS-1$
		}
		ILaunchConfigurationType launchType = manager.getLaunchConfigurationType(JAVA_APPLICATION);
		if (launchType == null) {
			throw new McpToolException("This IDE has no Java Application launch configuration type."); //$NON-NLS-1$
		}
		ILaunchConfigurationWorkingCopy configuration = launchType.newInstance(null, "MCP debug " + mainType + " " + System.nanoTime()); //$NON-NLS-1$ //$NON-NLS-2$
		configuration.setAttribute(IJavaLaunchConfigurationConstants.ATTR_PROJECT_NAME, projectName);
		configuration.setAttribute(IJavaLaunchConfigurationConstants.ATTR_MAIN_TYPE_NAME, mainType);
		unattended(configuration);
		if (args.getBoolean("stopInMain", false)) { //$NON-NLS-1$
			configuration.setAttribute(IJavaLaunchConfigurationConstants.ATTR_STOP_IN_MAIN, true);
		}
		if (args.getString("arguments") != null) { //$NON-NLS-1$
			configuration.setAttribute(IJavaLaunchConfigurationConstants.ATTR_PROGRAM_ARGUMENTS,
					args.getString("arguments")); //$NON-NLS-1$
		}
		if (args.getString("vmArguments") != null) { //$NON-NLS-1$
			configuration.setAttribute(IJavaLaunchConfigurationConstants.ATTR_VM_ARGUMENTS,
					args.getString("vmArguments")); //$NON-NLS-1$
		}
		return configuration;
	}
}
