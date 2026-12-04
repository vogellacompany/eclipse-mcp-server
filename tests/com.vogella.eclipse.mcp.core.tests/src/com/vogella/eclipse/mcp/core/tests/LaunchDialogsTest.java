package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.resources.IProject;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.ILaunchConfigurationType;
import org.eclipse.debug.core.ILaunchListener;
import org.eclipse.jdt.launching.IJavaLaunchConfigurationConstants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.LaunchDialogs;
import com.vogella.eclipse.mcp.core.McpToolResult;

/** Naming the dialog that keeps a launch from coming up, with a stand-in for the UI. */
class LaunchDialogsTest {

	private final List<LaunchDialogs.Dialog> open = new ArrayList<>();

	private final LaunchDialogs.Probe fake = maxDetails -> {
		synchronized (open) {
			return List.copyOf(open);
		}
	};

	private final LaunchDialogs.Probe previous = LaunchDialogs.set(fake);

	private final TestFixture fixture = new TestFixture();

	@AfterEach
	void restore() throws Exception {
		LaunchDialogs.set(previous);
		fixture.dispose();
	}

	private static LaunchDialogs.Dialog dialog(String title, String detail) {
		return new LaunchDialogs.Dialog(title, title, true, List.of("Continue", "Cancel"), List.of(detail), 1);
	}

	private void show(LaunchDialogs.Dialog shown) {
		synchronized (open) {
			open.add(shown);
		}
	}

	@Test
	void onlyADialogThatOpenedLaterAndStayedCounts() {
		show(dialog("Preferences", "General"));
		LaunchDialogs.Watch watch = LaunchDialogs.watch();
		show(dialog("Plug-in Validation", "a > Missing Constraint: Require-Bundle: b"));
		assertTrue(watch.poll(10).isEmpty(), "one look is not enough");
		assertEquals(List.of("Plug-in Validation"), watch.poll(10).stream().map(LaunchDialogs.Dialog::title).toList());
	}

	@Test
	void withoutAUiNothingIsFound() {
		LaunchDialogs.set(null);
		LaunchDialogs.Watch watch = LaunchDialogs.watch();
		assertFalse(watch.active());
		assertTrue(watch.confirm(10).isEmpty());
		assertTrue(LaunchDialogs.modal(10).isEmpty());
	}

	@Test
	void aLaunchHeldByADialogFailsNamingItAndItsRows() throws Exception {
		IProject project = fixture.createProject("mcp-launch-dialog");
		String name = "MCP held launch " + System.nanoTime();
		ILaunchConfigurationType type = DebugPlugin.getDefault().getLaunchManager()
				.getLaunchConfigurationType(IJavaLaunchConfigurationConstants.ID_JAVA_APPLICATION);
		var configuration = type.newInstance(project, name);
		configuration.setAttribute(IJavaLaunchConfigurationConstants.ATTR_PROJECT_NAME, project.getName());
		configuration.setAttribute(IJavaLaunchConfigurationConstants.ATTR_MAIN_TYPE_NAME, "sample.Missing");
		configuration.doSave();
		CountDownLatch answered = new CountDownLatch(1);
		CountDownLatch removed = new CountDownLatch(1);
		// listeners run on the launching thread, so this holds the launch the way a modal dialog does
		ILaunchListener holder = new ILaunchListener() {
			@Override
			public void launchAdded(ILaunch launch) {
				if (launch.getLaunchConfiguration() != null
						&& name.equals(launch.getLaunchConfiguration().getName())) {
					show(dialog("Plug-in Validation", "a > Missing Constraint: Require-Bundle: b"));
					try {
						answered.await(60, TimeUnit.SECONDS);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
					removed.countDown();
				}
			}

			@Override
			public void launchChanged(ILaunch launch) {
			}

			@Override
			public void launchRemoved(ILaunch launch) {
			}
		};
		var manager = DebugPlugin.getDefault().getLaunchManager();
		manager.addLaunchListener(holder);
		try {
			McpToolResult result = TestFixture.call("eclipse_debug_launch",
					Map.of("configuration", name, "mode", "run"));
			assertTrue(result.isError(), result.text());
			assertTrue(result.text().contains("'Plug-in Validation'"), result.text());
			assertTrue(result.text().contains("Missing Constraint: Require-Bundle: b"), result.text());
		} finally {
			answered.countDown();
			removed.await(10, TimeUnit.SECONDS);
			manager.removeLaunchListener(holder);
			for (ILaunch launch : manager.getLaunches()) {
				if (launch.getLaunchConfiguration() != null
						&& name.equals(launch.getLaunchConfiguration().getName())) {
					if (launch.canTerminate()) {
						launch.terminate();
					}
					manager.removeLaunch(launch);
				}
			}
		}
	}
}
