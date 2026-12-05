package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.ILaunchManager;
import org.eclipse.debug.core.Launch;
import org.eclipse.debug.core.model.IProcess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.vogella.eclipse.mcp.core.FileLocations;
import com.vogella.eclipse.mcp.core.McpToolResult;

/**
 * Drives {@code eclipse_list_launched_shells} against a child JVM with stand-in SWT classes, so no display is needed.
 */
class ListLaunchedShellsToolTest {

	private static final String TOOL = "eclipse_list_launched_shells";

	private static final String FAKE_APP = """
			package org.eclipse.swt.widgets;

			import java.util.concurrent.BlockingQueue;
			import java.util.concurrent.LinkedBlockingQueue;

			public class FakeApp {
				public static void main(String[] args) throws Exception {
					Display display = new Display();
					System.out.println("ready");
					if (args.length > 0) {
						Thread.sleep(120_000);
					}
					while (true) {
						display.queue.take().run();
					}
				}
			}

			public class Display {
				static Display instance;
				final Thread thread = Thread.currentThread();
				final BlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
				Display() { instance = this; }
				public static Display findDisplay(Thread t) { return t == instance.thread ? instance : null; }
				public boolean isDisposed() { return false; }
				public Thread getThread() { return thread; }
				public void asyncExec(Runnable r) { queue.add(r); }
				public Shell getActiveShell() { return null; }
				public Shell[] getShells() { return new Shell[] { new Shell() }; }
			}

			public class Shell {
				public String getText() { return "Fake: shell = 1"; }
				public boolean isVisible() { return true; }
				public int getStyle() { return 1 << 16; }
				public Bounds getBounds() { return new Bounds(); }
			}

			public class Bounds {
				public int x = 1, y = 2, width = 300, height = 200;
			}
			""";

	@TempDir
	Path directory;

	private ILaunch launch;

	private Process child;

	@AfterEach
	void tearDown() {
		if (child != null) {
			child.destroyForcibly();
		}
		if (launch != null) {
			DebugPlugin.getDefault().getLaunchManager().removeLaunch(launch);
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void listsTheShellsOfALaunchedJvm() throws Exception {
		start();
		Map<String, Object> result = TestFixture.callAndParse(TOOL, Map.of("pid", Long.valueOf(child.pid())));
		assertEquals(Boolean.TRUE, result.get("swtLoaded"), result.toString());
		Map<String, Object> display = ((List<Map<String, Object>>) result.get("displays")).get(0);
		assertEquals(Boolean.TRUE, display.get("responding"), result.toString());
		Map<String, Object> shell = ((List<Map<String, Object>>) display.get("shells")).get(0);
		assertEquals("Fake: shell = 1", shell.get("title"));
		assertEquals(Boolean.TRUE, shell.get("modal"));
		assertEquals(300, ((Number) ((Map<String, Object>) shell.get("bounds")).get("width")).intValue());
	}

	@Test
	@SuppressWarnings("unchecked")
	void reportsAUiThreadThatDoesNotAnswer() throws Exception {
		start("hang");
		Map<String, Object> result = TestFixture.callAndParse(TOOL,
				Map.of("pid", Long.valueOf(child.pid()), "uiTimeoutSeconds", Integer.valueOf(1)));
		Map<String, Object> display = ((List<Map<String, Object>>) result.get("displays")).get(0);
		assertEquals(Boolean.FALSE, display.get("responding"), result.toString());
		assertTrue(String.valueOf(display.get("stack")).contains("FakeApp"), result.toString());
	}

	@Test
	void refusesAPidItDidNotLaunch() throws Exception {
		McpToolResult result = TestFixture.call(TOOL,
				Map.of("pid", Long.valueOf(ProcessHandle.current().pid())));
		assertTrue(result.isError(), result.text());
	}

	private void start(String... arguments) throws Exception {
		// the source launcher wants the path to match the package
		Path sources = Files.createDirectories(directory.resolve("org/eclipse/swt/widgets"));
		Path source = Files.writeString(sources.resolve("FakeApp.java"), FAKE_APP);
		Path java = Path.of(System.getProperty("java.home"), "bin", FileLocations.isWindows() ? "java.exe" : "java");
		ProcessBuilder builder = new ProcessBuilder(java.toString(), source.toString());
		builder.command().addAll(List.of(arguments));
		child = builder.redirectErrorStream(true).start();
		// read before the launch takes over the streams
		BufferedReader out = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8));
		awaitReady(out);
		ILaunchManager manager = DebugPlugin.getDefault().getLaunchManager();
		launch = new Launch(null, ILaunchManager.RUN_MODE, null);
		DebugPlugin.newProcess(launch, child, "fake", Map.of(IProcess.ATTR_PROCESS_TYPE, "java"));
		manager.addLaunch(launch);
	}

	private static void awaitReady(BufferedReader out) throws IOException {
		String line;
		while ((line = out.readLine()) != null) {
			if (line.equals("ready")) {
				return;
			}
		}
		throw new AssertionError("The child JVM ended before it was ready");
	}
}
