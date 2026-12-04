package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.variables.IStringVariableManager;
import org.eclipse.core.variables.IValueVariable;
import org.eclipse.core.variables.VariablesPlugin;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunchConfigurationWorkingCopy;
import org.eclipse.debug.core.ILaunchManager;
import org.eclipse.debug.core.Launch;
import org.eclipse.jdt.launching.IJavaLaunchConfigurationConstants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.json.Json;
import com.vogella.eclipse.mcp.debug.internal.DebugSessionRegistry;
import com.vogella.eclipse.mcp.debug.internal.GetLaunchOutputTool;

class LaunchedApplicationLogTest {

	private static final String LOG = """
			!SESSION 2026-08-20 09:00:00.000 -----------------------------------------------
			!ENTRY org.example.app 4 0 2026-08-20 09:00:01.000
			!MESSAGE earlier run
			!SESSION 2026-08-20 10:00:00.500 -----------------------------------------------
			!ENTRY org.example.app 4 0 2026-08-20 10:00:01.000
			!MESSAGE first of this run
			!STACK 0
			java.lang.IllegalStateException: boom
			\tat org.example.App.start(App.java:1)
			!ENTRY org.example.app 2 0 2026-08-20 10:00:02.000
			!MESSAGE second of this run
			!SESSION 2026-08-20 11:00:00.000 -----------------------------------------------
			!ENTRY org.example.app 4 0 2026-08-20 11:00:01.000
			!MESSAGE later run
			""";

	@TempDir
	Path folder;

	private final DebugSessionRegistry registry = DebugSessionRegistry.getInstance();

	private DebugSessionRegistry.Session session;

	@AfterEach
	void resolve() {
		if (session != null) {
			registry.fail(session, "test cleanup");
		}
	}

	@Test
	void returnsOnlyTheEntriesOfThisLaunchNewestFirst() throws Exception {
		writeLog(folder.resolve("ws"), ".log", LOG);

		Map<?, ?> log = log(Map.of("location", folder.resolve("ws").toString()), Map.of());

		assertEquals(List.of("second of this run", "first of this run"), messages(log));
	}

	@Test
	void allRunsAndMaxResultsAreHonoured() throws Exception {
		writeLog(folder.resolve("ws"), ".log", LOG);

		Map<?, ?> log = log(Map.of("location", folder.resolve("ws").toString()),
				Map.of("logAllRuns", Boolean.TRUE, "maxResults", Integer.valueOf(1)));

		assertEquals(List.of("later run"), messages(log));
		assertEquals(4, ((Number) log.get("total")).intValue());
		assertEquals(Boolean.TRUE, log.get("truncated"));
	}

	@Test
	void readsRotatedBackupsAndFiltersByPattern() throws Exception {
		writeLog(folder.resolve("ws"), ".bak_0.log", LOG);
		writeLog(folder.resolve("ws"), ".log", """
				!SESSION 2026-08-20 10:00:03.000 -----------------------------------------------
				!ENTRY org.example.app 4 0 2026-08-20 10:00:03.000
				!MESSAGE after rotation boom
				""");

		Map<?, ?> log = log(Map.of("location", folder.resolve("ws").toString()), Map.of("pattern", "boom"));

		assertEquals(List.of("after rotation boom", "first of this run"), messages(log));
	}

	@Test
	void aDataArgumentWithAVariableWinsOverThePdeLocation() throws Exception {
		writeLog(folder.resolve("from data"), ".log", LOG);
		IStringVariableManager variables = VariablesPlugin.getDefault().getStringVariableManager();
		IValueVariable variable = variables.newValueVariable("mcp_test_dir_" + System.nanoTime(), "test", true,
				folder.toString());
		variables.addVariables(new IValueVariable[] { variable });
		try {
			Map<?, ?> log = log(Map.of("location", folder.resolve("other").toString(),
					IJavaLaunchConfigurationConstants.ATTR_PROGRAM_ARGUMENTS,
					"-consoleLog -data \"${" + variable.getName() + "}/from data\""), Map.of());

			assertEquals(folder.resolve("from data").toString(), log.get("workspace"));
			assertEquals(2, messages(log).size());
		} finally {
			variables.removeVariables(new IValueVariable[] { variable });
		}
	}

	@Test
	void saysWhyThereIsNoWorkspace() throws Exception {
		Map<?, ?> log = log(Map.of(IJavaLaunchConfigurationConstants.ATTR_PROGRAM_ARGUMENTS, "-data @none"),
				Map.of());

		assertNull(log.get("entries"));
		assertTrue(log.get("note").toString().contains("names no workspace"), log.toString());
	}

	@Test
	void neverSubstitutesAPromptVariable() throws Exception {
		Map<?, ?> log = log(Map.of("location", "${folder_prompt}/ws"), Map.of());

		assertTrue(log.get("note").toString().startsWith("Cannot resolve"), log.toString());
	}

	@Test
	void aMissingLogFileIsReported() throws Exception {
		Map<?, ?> log = log(Map.of("location", folder.resolve("empty").toString()), Map.of());

		assertEquals(0, ((Number) log.get("total")).intValue());
		assertTrue(log.get("note").toString().startsWith("There is no log file"), log.toString());
	}

	private static void writeLog(Path workspace, String name, String content) throws Exception {
		Path metadata = Files.createDirectories(workspace.resolve(".metadata"));
		Files.writeString(metadata.resolve(name), content);
	}

	/** Calls the tool on a launch that ran from 10:00:00 to 10:00:05. */
	private Map<?, ?> log(Map<String, String> attributes, Map<String, Object> arguments) throws Exception {
		String name = "mcp launched log " + System.nanoTime();
		ILaunchConfigurationWorkingCopy configuration = DebugPlugin.getDefault().getLaunchManager()
				.getLaunchConfigurationType(IJavaLaunchConfigurationConstants.ID_JAVA_APPLICATION)
				.newInstance(null, name);
		attributes.forEach(configuration::setAttribute);
		Launch launch = new Launch(configuration, ILaunchManager.RUN_MODE, null);
		launch.setAttribute(DebugPlugin.ATTR_LAUNCH_TIMESTAMP, millis("2026-08-20T10:00:00"));
		launch.setAttribute(DebugPlugin.ATTR_TERMINATE_TIMESTAMP, millis("2026-08-20T10:00:05"));
		session = registry.prepare(name);
		registry.attachLaunched(session, launch);

		IMcpTool tool = new GetLaunchOutputTool();
		Map<String, Object> all = new LinkedHashMap<>(arguments);
		all.put("sessionId", session.id());
		all.put("includeLog", Boolean.TRUE);
		Map<?, ?> answer = (Map<?, ?>) Json.parse(tool.call(all, new NullProgressMonitor()).text());
		return (Map<?, ?>) answer.get("log");
	}

	private static String millis(String time) {
		Instant instant = LocalDateTime.parse(time).atZone(ZoneId.systemDefault()).toInstant();
		return Long.toString(instant.toEpochMilli());
	}

	private static List<Object> messages(Map<?, ?> log) {
		return ((List<?>) log.get("entries")).stream().map(entry -> (Object) ((Map<?, ?>) entry).get("message"))
				.toList();
	}
}
