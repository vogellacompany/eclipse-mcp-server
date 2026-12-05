package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunchManager;
import org.eclipse.debug.core.Launch;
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
}
