package com.vogella.eclipse.mcp.jdt.internal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.variables.VariablesPlugin;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.model.IProcess;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.junit.JUnitCore;
import org.eclipse.jdt.junit.TestRunListener;
import org.eclipse.jdt.junit.model.ITestCaseElement;
import org.eclipse.jdt.junit.model.ITestElement;
import org.eclipse.jdt.junit.model.ITestRunSession;

import org.eclipse.pde.launching.IPDELauncherConstants;

import com.vogella.eclipse.mcp.core.Deadline;
import com.vogella.eclipse.mcp.core.LaunchAttributes;
import com.vogella.eclipse.mcp.core.LaunchDialogs;
import com.vogella.eclipse.mcp.core.Stopwatch;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Collects JUnit results from the IDE's own test runner.
 * <p>
 * The JUnit listener is global, so runs are matched by their generated launch configuration name and a run
 * started from the UI is never reported as ours.
 */
public final class TestRunRegistry {

	private static final TestRunRegistry INSTANCE = new TestRunRegistry();

	private static final String NAME_PREFIX = "MCP tests ";

	private static final String ENDED_EARLY = "The test process ended without reporting the end of the run, so tests may be missing. It crashed, called System.exit or was terminated.";

	private final AtomicLong ids = new AtomicLong();

	private final Map<String, Run> runs = new LinkedHashMap<>() {
		private static final long serialVersionUID = 1L;

		@Override
		protected boolean removeEldestEntry(Map.Entry<String, Run> eldest) {
			return size() > 20 && !eldest.getValue().running;
		}
	};

	private String lastId;

	private boolean listening;

	public static TestRunRegistry getInstance() {
		return INSTANCE;
	}

	private TestRunRegistry() {
	}

	/** One test run. */
	public static final class Run {

		private final String id;
		private final String launchName;
		private final String scope;
		private final Stopwatch clock = new Stopwatch();
		private final CountDownLatch finished = new CountDownLatch(1);
		private final List<Case> cases = new ArrayList<>();

		private volatile boolean running = true;
		private volatile String state = "running";
		private volatile String message;
		private volatile String launchedAs;
		private volatile ILaunch launch;
		private volatile boolean terminating;
		private volatile boolean neverReported;
		private volatile boolean connected;

		Run(String id, String launchName, String scope) {
			this.id = id;
			this.launchName = launchName;
			this.scope = scope;
		}

		public String id() {
			return id;
		}

		public boolean running() {
			return running;
		}

		/** Which launcher was used, kept so a polled result can say what it is waiting on. */
		public void launchedAs(String value) {
			launchedAs = value;
		}

		private volatile IProject project;

		void project(IProject value) {
			project = value;
		}

		private volatile LaunchDialogs.Watch dialogs;

		void dialogs(LaunchDialogs.Watch value) {
			dialogs = value;
		}

		/** Like {@link #await}, ending early when a dialog keeps the launch from returning. */
		void awaitUnlessBlocked(long seconds) throws InterruptedException {
			if (dialogs == null || !dialogs.active()) {
				await(seconds);
				return;
			}
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
			while (running && System.nanoTime() < deadline) {
				if (finished.await(500, TimeUnit.MILLISECONDS)
						|| launch == null && !dialogs.poll(0).isEmpty()) {
					return;
				}
			}
		}

		String launchName() {
			return launchName;
		}

		public boolean await(long seconds) throws InterruptedException {
			return finished.await(seconds, TimeUnit.SECONDS);
		}

		/** Moves to a terminal state, once, so a later sessionFinished cannot overwrite "abandoned" with "done"; false if it already had one. */
		synchronized boolean finish(String terminalState, String reason) {
			if (!running) {
				return false;
			}
			state = terminalState;
			message = reason;
			clock.stop();
			running = false;
			finished.countDown();
			return true;
		}
	}

	private record Case(String className, String methodName, String result, double seconds, String trace,
			String expected, String actual) {
	}

	/** Registers the listener once, lazily, so a workspace that never runs tests pays nothing. */
	private synchronized void listen() {
		if (listening) {
			return;
		}
		deleteLeftoverConfigurations();
		JUnitCore.addTestRunListener(new TestRunListener() {
			@Override
			public void sessionStarted(ITestRunSession session) {
				Run run = match(session);
				if (run != null) {
					run.state = "running";
					run.connected = true;
				}
			}

			@Override
			public void testCaseFinished(ITestCaseElement element) {
				Run run = match(element.getTestRunSession());
				if (run == null) {
					return;
				}
				ITestElement.FailureTrace trace = element.getFailureTrace();
				synchronized (run.cases) {
					run.cases.add(new Case(element.getTestClassName(), element.getTestMethodName(),
							// Result.toString() is "Failure", so normalise or the counters match only OK
							String.valueOf(element.getTestResult(false)).toUpperCase(Locale.ROOT),
							element.getElapsedTimeInSeconds(),
							trace == null ? null : trace.getTrace(), trace == null ? null : trace.getExpected(),
							trace == null ? null : trace.getActual()));
				}
			}

			@Override
			public void sessionFinished(ITestRunSession session) {
				Run run = match(session);
				if (run == null) {
					return;
				}
				if (session.getProgressState() == ITestElement.ProgressState.STOPPED) {
					stopped(run);
				} else {
					run.finish("done", null);
				}
			}
		});
		listening = true;
	}

	/** Ends a run whose test process went away before it reported the end of the run. */
	private static void stopped(Run run) {
		if (run.terminating) {
			// whoever terminates the run also names its final state
			return;
		}
		boolean anyResult;
		synchronized (run.cases) {
			anyResult = !run.cases.isEmpty();
		}
		if (anyResult) {
			run.finish("incomplete", ENDED_EARLY);
		} else {
			run.neverReported = true;
			run.finish("failed",
					"The test process ended before it reported any test, so nothing is known about the tests. Unless it was terminated on purpose, run them again; if it repeats, the process does not start properly.");
		}
	}

	/** Matches by launch configuration name, which is unique per run. */
	private synchronized Run match(ITestRunSession session) {
		if (session == null || session.getTestRunName() == null) {
			return null;
		}
		for (Run run : runs.values()) {
			if (session.getTestRunName().startsWith(run.launchName())) {
				return run;
			}
		}
		return null;
	}

	/**
	 * Removes launch configurations this server left behind in earlier sessions, identified by its own marker.
	 */
	private static void deleteLeftoverConfigurations() {
		try {
			var manager = DebugPlugin.getDefault().getLaunchManager();
			for (var configuration : manager.getLaunchConfigurations()) {
				if (!configuration.getAttribute(LaunchAttributes.STARTED_BY_MCP,
						false)) {
					continue;
				}
				boolean running = false;
				for (var launch : manager.getLaunches()) {
					running |= configuration.equals(launch.getLaunchConfiguration()) && !launch.isTerminated();
				}
				if (!running) {
					configuration.delete();
				}
			}
		} catch (CoreException | RuntimeException e) {
			// tidying is a courtesy; failing at it must not stop a test run
		}
	}

	/** Distinguishes launch names across server generations, since the ids restart. */
	private static final long GENERATION = System.currentTimeMillis();

	/** Registers a run, or returns null while another one is in progress. */
	public synchronized Run create(String scope) {
		if (findRunning() != null) {
			return null;
		}
		listen();
		String id = "testrun-" + ids.incrementAndGet();
		// ids restart with the server, so the generation keeps launch names (and .launch files) apart
		Run run = new Run(id, NAME_PREFIX + id + " " + GENERATION, scope);
		runs.put(id, run);
		lastId = id;
		return run;
	}

	public synchronized Run find(String id) {
		return runs.get(id);
	}

	/** The run still in progress, if any. JDT's AST parser is not safe to share. */
	public synchronized Run findRunning() {
		for (Run run : runs.values()) {
			if (run.running) {
				return run;
			}
		}
		return null;
	}

	public synchronized Run findLatest() {
		return lastId == null ? null : runs.get(lastId);
	}

	/** The ids still held, oldest first, for a caller that has to name one. */
	public synchronized List<String> ids() {
		return List.copyOf(runs.keySet());
	}

	public static void failed(Run run, String reason) {
		run.finish("failed", reason);
	}

	/** Errors reported from a launched platform's log. Enough to diagnose, not a dump. */
	private static final int MAX_LAUNCH_ERRORS = 8;

	/**
	 * The lines of a platform log, decoded leniently because it carries the launched platform's default
	 * encoding, which is not always UTF-8.
	 */
	private static List<String> logLines(Path log) throws IOException {
		var decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE)
				.onUnmappableCharacter(CodingErrorAction.REPLACE);
		String text = decoder.decode(ByteBuffer.wrap(Files.readAllBytes(log))).toString();
		return List.of(text.split("\r\n|\n|\r", -1));
	}

	/** Error entries from the log of the platform that was launched, newest last. */
	private static JsonArray launchedPlatformErrors(Run run) {
		JsonArray errors = new JsonArray();
		try {
			ILaunch launch = run.launch;
			var configuration = launch == null ? null : launch.getLaunchConfiguration();
			if (configuration == null) {
				return errors;
			}
			String location = configuration
					.getAttribute(IPDELauncherConstants.LOCATION, (String) null);
			if (location == null) {
				return errors;
			}
			location = VariablesPlugin.getDefault().getStringVariableManager()
					.performStringSubstitution(location);
			Path log = Path.of(location, ".metadata", ".log");
			if (!Files.isReadable(log)) {
				return errors;
			}
			List<String> collected = new ArrayList<>();
			String entry = null;
			for (String line : logLines(log)) {
				if (line.startsWith("!ENTRY") && line.contains(" 4 ")) {
					entry = line.substring("!ENTRY ".length());
				} else if (entry != null && line.startsWith("!MESSAGE")) {
					collected.add(entry + ": " + line.substring("!MESSAGE ".length()));
					entry = null;
				}
			}
			// the last ones: a failing start says so after pages of resolution noise
			collected.subList(Math.max(0, collected.size() - MAX_LAUNCH_ERRORS), collected.size()).forEach(errors::add);
		} catch (CoreException | IOException | RuntimeException e) {
			// the diagnosis is a bonus; failing to read it must not cost the answer
		}
		return errors;
	}

	/**
	 * Ends a run whose launch died or never reported, which would otherwise stay running and block every later run.
	 */
	static void watch(Run run, ILaunch launch, int staleAfterSeconds) {
		run.launch = launch;
		if (!run.running) {
			// abandoned while the launch was still coming up
			terminate(run);
			return;
		}
		Thread watchdog = new Thread(() -> {
			Deadline deadline = Deadline.inSeconds(staleAfterSeconds);
			int endedChecks = 0;
			while (run.running) {
				try {
					if (run.await(2)) {
						return;
					}
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return;
				}
				boolean anyResult;
				synchronized (run.cases) {
					anyResult = !run.cases.isEmpty();
				}
				if (launch != null && launch.isTerminated() && !anyResult && launch.getProcesses().length > 0) {
					// a process ran and died, and JDT announces that for some JUnit versions only
					stopped(run);
					return;
				}
				if (launch != null && launch.isTerminated() && !anyResult) {
					run.finish("cancelled",
							"The launch ended without producing any test event. It was most likely cancelled, at the 'Errors in Workspace' prompt or otherwise.");
					return;
				}
				// the end event normally arrives with the end of the process
				if (launch != null && launch.isTerminated() && ++endedChecks > 3) {
					run.finish("incomplete", ENDED_EARLY);
					return;
				}
				// once the test process answered, a first test may take as long as any other
				if (deadline.passed() && !anyResult && !run.connected) {
					// kill it: an abandoned plug-in launch is a second Eclipse holding memory and a port
					boolean killed = terminate(run);
					run.finish("abandoned",
							"No test event arrived within %d seconds, so the run was abandoned. %s"
									.formatted(staleAfterSeconds, killed ? "Its launch was terminated."
											: "Its launch could NOT be terminated and may still be running; check for an orphaned process."));
					return;
				}
			}
		}, "MCP test watchdog " + run.id());
		watchdog.setDaemon(true);
		watchdog.start();
	}

	/** Abandons a run and kills what it launched; false if the run had already finished by itself. */
	public static boolean abandon(Run run) {
		if (!run.running) {
			return false;
		}
		run.terminating = true;
		boolean killed = terminate(run);
		return run.finish("abandoned", killed ? "Abandoned on request; its launch was terminated."
				: "Abandoned on request, but its launch could NOT be terminated and may still be running.");
	}

	/** Terminates the launch and its processes. Reports whether anything is still alive. */
	private static boolean terminate(Run run) {
		ILaunch launch = run.launch;
		if (launch == null) {
			return false;
		}
		run.terminating = true;
		try {
			if (launch.canTerminate()) {
				launch.terminate();
			}
			for (IProcess process : launch.getProcesses()) {
				if (process.canTerminate()) {
					process.terminate();
				}
			}
		} catch (CoreException e) {
			return false;
		}
		return launch.isTerminated();
	}

	/** Whether a class is source in the test project or a project it references. */
	private static Predicate<String> ownClasses(IProject project) {
		List<IJavaProject> projects = new ArrayList<>();
		try {
			if (project != null) {
				RunTestsTool.launchProjects(project).stream().map(JavaCore::create).filter(IJavaProject::exists)
						.forEach(projects::add);
			}
		} catch (CoreException e) {
			// the trace then keeps only the throwing frames
		}
		Map<String, Boolean> known = new HashMap<>();
		return name -> known.computeIfAbsent(name.replaceFirst("\\$.*", ""), outer -> {
			try {
				for (IJavaProject each : projects) {
					IType type = each.findType(outer);
					if (type != null && !type.isBinary()) {
						return Boolean.TRUE;
					}
				}
			} catch (JavaModelException e) {
				// not a class of the workspace, then
			}
			return Boolean.FALSE;
		});
	}

	/** Reports the failures, and the passed cases when asked; {@code fullTrace} leaves their texts uncut. */
	public static JsonObject toJson(Run run, int maxResults, boolean includePassed, boolean fullTrace) {
		List<Case> cases;
		synchronized (run.cases) {
			cases = List.copyOf(run.cases);
		}
		int passed = 0;
		int failed = 0;
		int errors = 0;
		int ignored = 0;
		int unclassified = 0;
		List<Case> interesting = new ArrayList<>();
		for (Case testCase : cases) {
			switch (testCase.result()) {
			case "OK" -> passed++;
			case "FAILURE" -> failed++;
			case "ERROR" -> errors++;
			case "IGNORED" -> ignored++;
			// an unknown result is still counted, or errors vanish from the summary
			default -> unclassified++;
			}
			if (includePassed || !"OK".equals(testCase.result())) {
				interesting.add(testCase);
			}
		}
		int shown = Math.min(maxResults, interesting.size());
		// grouped, so a class name is spelled once however many of its cases are listed
		Map<String, JsonArray> byClass = new LinkedHashMap<>();
		Predicate<String> own = fullTrace ? null : ownClasses(run.project);
		for (Case testCase : interesting.subList(0, shown)) {
			JsonObject json = new JsonObject().put("method", testCase.methodName())
					.put("result", testCase.result())
					.put("seconds", Math.round(testCase.seconds() * 1000) / 1000.0);
			if (testCase.trace() != null) {
				String expected = testCase.expected();
				String actual = testCase.actual();
				json.put("trace", fullTrace ? testCase.trace() : FailureText.trace(testCase.trace(), own))
						.put("expected", fullTrace ? expected : FailureText.cut(expected, actual))
						.put("actual", fullTrace ? actual : FailureText.cut(actual, expected));
			}
			byClass.computeIfAbsent(String.valueOf(testCase.className()), name -> new JsonArray()).add(json);
		}
		JsonArray reported = new JsonArray();
		byClass.forEach((name, methods) -> reported.add(new JsonObject().put("class", name).put("methods", methods)));
		JsonObject counted = new JsonObject();
		if (unclassified > 0) {
			counted.put("unclassified", unclassified);
		}
		// state is the field read programmatically, so a run with no tests must not claim success
		if ("done".equals(run.state) && cases.isEmpty()) {
			counted.put("stateInconsistent",
					"State is done but no test was reported, which cannot both be true. Treat this as a run that did not happen.");
		}
		if (cases.isEmpty() && ("done".equals(run.state) || "failed".equals(run.state) && run.neverReported)) {
			// the launched platform knows why a workbench that failed to start reported no tests
			JsonArray launchErrors = launchedPlatformErrors(run);
			if (!launchErrors.isEmpty()) {
				counted.put("launchedPlatformErrors", launchErrors)
						// the shadowing explanation is only offered when its symptom is present
						.put("launchedPlatformNote", launchErrors.toString().contains("ClassNotFoundException")
								? "These come from the log of the platform that was launched, not from this IDE. A ClassNotFoundException in a bundle whose version ends in .qualifier is a workspace copy shadowing the installed bundle: it is on the launch's bundle list but has no compiled classes, and under the UI test application that stops the workbench from starting, which reports as no tests. Narrow the bundle set with workspacePlugins required, or build the workspace."
								: "These come from the log of the platform that was launched, not from this IDE. The launch started and then failed on its own terms, so the tests never ran; read them as the platform's account of why, not as a fault of the test bundle.");
			}
		}
		if (passed + failed + errors + ignored + unclassified != cases.size()) {
			counted.put("countsInconsistent",
					"The counters do not sum to total; trust the tests array.");
		}
		LaunchDialogs.Watch watch = run.dialogs;
		if (run.running && run.launch == null && watch != null) {
			List<LaunchDialogs.Dialog> holding = watch.confirm(maxResults);
			if (!holding.isEmpty() && run.launch == null) {
				counted.put("dialogOpen", Boolean.TRUE)
						.put("dialogs", LaunchDialogs.describe(holding))
						.put("dialogNote", LaunchDialogs.blockedBy(holding));
			}
		}
		return counted.put("runId", run.id)
				.put("scope", run.scope)
				.put("launchedAs", run.launchedAs)
				.put("state", run.state)
				.put("elapsedMillis", run.clock.millis())
				.put("total", cases.size())
				.put("passed", passed)
				.put("failed", failed)
				.put("errors", errors)
				.put("ignored", ignored)
				.put("truncated", interesting.size() > shown)
				.put("omitted", interesting.size() - shown)
				.put("message", run.message)
				.put("tests", reported);
	}
}
