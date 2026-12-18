package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.eclipse.debug.core.DebugEvent;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.ILaunchManager;
import org.eclipse.debug.core.Launch;
import org.eclipse.debug.core.model.IProcess;
import org.eclipse.debug.core.model.IStreamsProxy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.json.Json;
import com.vogella.eclipse.mcp.debug.internal.DebugSessionRegistry;

/**
 * Overlapping launches of one configuration must not overwrite each other's pending session.
 */
class DebugSessionRegistryTest {

	private final DebugSessionRegistry registry = DebugSessionRegistry.getInstance();

	private final List<DebugSessionRegistry.Session> created = new ArrayList<>();

	@AfterEach
	void resolveCreated() {
		for (DebugSessionRegistry.Session session : created) {
			registry.fail(session, "test cleanup");
		}
	}

	private DebugSessionRegistry.Session prepare(String name) {
		DebugSessionRegistry.Session session = registry.prepare(name);
		if (session != null) {
			created.add(session);
		}
		return session;
	}

	@Test
	void aSecondPrepareIsRefusedUntilTheFirstAttaches() {
		String name = "mcp overlapping attach " + System.nanoTime();
		DebugSessionRegistry.Session first = prepare(name);
		assertNotNull(first);

		assertNull(prepare(name), "a launch of this configuration is already starting");

		registry.attachLaunched(first, new Launch(null, ILaunchManager.DEBUG_MODE, null));
		assertNotNull(prepare(name), "the name is free again once the first launch attached");
	}

	@Test
	void aSecondPrepareIsAcceptedAgainAfterTheFirstFailed() {
		String name = "mcp overlapping fail " + System.nanoTime();
		DebugSessionRegistry.Session first = prepare(name);
		assertNotNull(first);

		assertNull(prepare(name), "a launch of this configuration is already starting");

		registry.fail(first, "the VM was not found");
		assertNotNull(prepare(name), "the name is free again once the first launch failed");
	}

	@Test
	void aLaunchRemovedWithoutAProcessIsTerminated() throws Exception {
		registry.all();
		ILaunchManager manager = DebugPlugin.getDefault().getLaunchManager();
		Launch launch = new Launch(null, ILaunchManager.DEBUG_MODE, null);
		manager.addLaunch(launch);
		DebugSessionRegistry.Session session;
		try {
			session = registry.all().stream().filter(candidate -> candidate.launch() == launch).findFirst()
					.orElseThrow();
			assertFalse(session.terminated(), "a launch still in the launch manager may yet start");
		} finally {
			manager.removeLaunch(launch);
		}
		assertReportedTerminated(session);
	}

	@Test
	void aCancelledLaunchThatNeverReachedTheListenerIsTerminated() throws Exception {
		DebugSessionRegistry.Session session = prepare("mcp cancelled " + System.nanoTime());

		registry.attachLaunched(session, new Launch(null, ILaunchManager.RUN_MODE, null));

		assertReportedTerminated(session);
	}

	private static void assertReportedTerminated(DebugSessionRegistry.Session session) throws Exception {
		Map<?, ?> status = (Map<?, ?>) Json
				.parse(TestFixture.call("eclipse_debug_status", Map.of("sessionId", session.id())).text());
		Map<?, ?> reported = (Map<?, ?>) ((List<?>) status.get("sessions")).get(0);
		assertEquals(Boolean.TRUE, reported.get("terminated"), reported.toString());
		assertNotNull(reported.get("failure"), reported.toString());
	}

	@Test
	void theStartingSessionIsNamedUntilItResolves() {
		String name = "mcp overlapping starting " + System.nanoTime();
		DebugSessionRegistry.Session first = prepare(name);

		assertSame(first, registry.starting(name), "the refusal names the session that blocks it");

		registry.fail(first, "the VM was not found");
		assertNull(registry.starting(name));
	}

	@Test
	void terminatingWakesOnTheTerminateEvent() {
		DebugSessionRegistry.Session session = prepare("mcp terminate wait " + System.nanoTime());
		FakeProcess process = attachWithProcess(session);

		long start = System.nanoTime();
		assertTrue(DebugSessionRegistry.terminateAndWait(session, 10));
		long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

		assertTrue(process.isTerminated());
		assertTrue(millis < 450, "woken by the event rather than the 500 ms poll, took " + millis + " ms");
	}

	@Test
	void aLaunchThatAttachesDuringTheWaitIsTerminatedToo() throws Exception {
		DebugSessionRegistry.Session session = prepare("mcp terminate starting " + System.nanoTime());
		FakeProcess[] attached = new FakeProcess[1];
		Thread attacher = new Thread(() -> {
			try {
				Thread.sleep(200);
			} catch (InterruptedException e) {
				return;
			}
			attached[0] = attachWithProcess(session);
		});
		attacher.start();

		assertTrue(DebugSessionRegistry.terminateAndWait(session, 10));
		attacher.join();

		assertTrue(attached[0].isTerminated(), "the launch that attached late was not left running");
	}

	@Test
	void aSessionThatNeverRegistersIsNotReportedGone() {
		DebugSessionRegistry.Session session = prepare("mcp terminate never " + System.nanoTime());

		assertFalse(DebugSessionRegistry.terminateAndWait(session, 1));
	}

	private FakeProcess attachWithProcess(DebugSessionRegistry.Session session) {
		Launch launch = new Launch(null, ILaunchManager.RUN_MODE, null);
		FakeProcess process = new FakeProcess(launch);
		launch.addProcess(process);
		registry.attachLaunched(session, launch);
		return process;
	}

	/** A process that ends shortly after it is asked to and announces it with a TERMINATE event. */
	private static final class FakeProcess implements IProcess {

		private final ILaunch launch;

		private volatile boolean terminated;

		FakeProcess(ILaunch launch) {
			this.launch = launch;
		}

		@Override
		public boolean canTerminate() {
			return !terminated;
		}

		@Override
		public boolean isTerminated() {
			return terminated;
		}

		@Override
		public void terminate() {
			Thread ender = new Thread(() -> {
				try {
					Thread.sleep(50);
				} catch (InterruptedException e) {
					return;
				}
				terminated = true;
				DebugPlugin.getDefault().fireDebugEventSet(new DebugEvent[] { new DebugEvent(this, DebugEvent.TERMINATE) });
			});
			ender.setDaemon(true);
			ender.start();
		}

		@Override
		public String getLabel() {
			return "fake"; //$NON-NLS-1$
		}

		@Override
		public ILaunch getLaunch() {
			return launch;
		}

		@Override
		public IStreamsProxy getStreamsProxy() {
			return null;
		}

		@Override
		public void setAttribute(String key, String value) {
		}

		@Override
		public String getAttribute(String key) {
			return null;
		}

		@Override
		public int getExitValue() {
			return 0;
		}

		@Override
		public <T> T getAdapter(Class<T> adapter) {
			return null;
		}
	}
}
