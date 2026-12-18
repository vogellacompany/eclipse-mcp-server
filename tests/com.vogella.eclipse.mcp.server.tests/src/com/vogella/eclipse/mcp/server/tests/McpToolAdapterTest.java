package com.vogella.eclipse.mcp.server.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.preferences.InstanceScope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.osgi.service.prefs.BackingStoreException;
import org.osgi.service.prefs.Preferences;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.server.McpPreferences;
import com.vogella.eclipse.mcp.server.internal.BoundedCallExecutor;
import com.vogella.eclipse.mcp.server.internal.McpToolAdapter;

import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;

/**
 * The call timeout of the adapter and its account of calls that outlive it.
 */
class McpToolAdapterTest {

	/** Ignores cancellation until released, like a tool blocked on a lock. */
	private static final class StuckTool implements IMcpTool {

		final CountDownLatch release = new CountDownLatch(1);

		final CountDownLatch started = new CountDownLatch(1);

		private final String name;

		StuckTool() {
			this("stuck_tool");
		}

		StuckTool(String name) {
			this.name = name;
		}

		@Override
		public String getName() {
			return name;
		}

		@Override
		public String getDescription() {
			return "Blocks until released.";
		}

		@Override
		public String getInputSchema() {
			return "{\"type\":\"object\",\"properties\":{}}";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			started.countDown();
			while (true) {
				try {
					release.await();
					return McpToolResult.of("{}");
				} catch (InterruptedException e) {
					// keeps running, which is what an abandoned call does
				}
			}
		}
	}

	@Test
	void aClassThatCannotBeLoadedNamesADeletedInstallation(@TempDir Path directory) {
		Path deleted = directory.resolve("deleted");
		Throwable failure = new IllegalStateException(new NoClassDefFoundError("a/B"));
		String note = McpToolAdapter.missingInstallation(failure, deleted);
		assertTrue(note.contains(deleted.toString()) && note.contains("no longer exists"), note);
		assertEquals("", McpToolAdapter.missingInstallation(failure, directory));
		assertEquals("", McpToolAdapter.missingInstallation(new IllegalStateException("other"), deleted));
	}

	@Test
	void aMissingClassReportedAsAnExceptionAlsoNamesADeletedInstallation(@TempDir Path directory) {
		Throwable failure = new RuntimeException(new ClassNotFoundException("a.B"));
		assertTrue(McpToolAdapter.missingInstallation(failure, directory.resolve("deleted")).contains("no longer exists"));
	}

	@Test
	void aCauseChainThatLoopsEnds(@TempDir Path directory) {
		Exception first = new IllegalStateException("first");
		Exception second = new IllegalStateException("second", first);
		first.initCause(second);
		assertEquals("", McpToolAdapter.missingInstallation(first, directory.resolve("deleted")));
	}

	@Test
	void aToolThatCannotLoadAClassAnswersWithTheDeletedInstallation(@TempDir Path directory) {
		Path deleted = directory.resolve("deleted");
		assertTrue(callUnlinked(deleted).contains("no longer exists on disk"), callUnlinked(deleted));
		String text = callUnlinked(directory);
		assertTrue(text.contains("'unlinked_tool' failed: a/B") && !text.contains("no longer exists"), text);
	}

	private static String callUnlinked(Path installation) {
		IMcpTool tool = new IMcpTool() {
			@Override
			public String getName() {
				return "unlinked_tool";
			}

			@Override
			public String getDescription() {
				return "Fails to load a class.";
			}

			@Override
			public String getInputSchema() {
				return "{\"type\":\"object\",\"properties\":{}}";
			}

			@Override
			public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
				throw new NoClassDefFoundError("a/B");
			}
		};
		ExecutorService tools = Executors.newCachedThreadPool();
		try {
			var specification = McpToolAdapter.toSpecification(tool, new JacksonMcpJsonMapperSupplier().get(), tools,
					installation);
			CallToolResult result = specification.callHandler().apply(null, new CallToolRequest("unlinked_tool", Map.of()));
			assertEquals(Boolean.TRUE, result.isError());
			return ((TextContent) result.content().get(0)).text();
		} finally {
			tools.shutdownNow();
		}
	}

	@Test
	void refusesACallAsBusyWhenEveryThreadIsTaken() throws Exception {
		StuckTool tool = new StuckTool();
		BoundedCallExecutor tools = new BoundedCallExecutor(1);
		ExecutorService callers = Executors.newSingleThreadExecutor();
		try {
			var specification = McpToolAdapter.toSpecification(tool, new JacksonMcpJsonMapperSupplier().get(), tools);
			var request = new CallToolRequest("stuck_tool", Map.of());
			Future<CallToolResult> first = callers.submit(() -> specification.callHandler().apply(null, request));
			awaitRunning(tools, 1);
			CallToolResult second = specification.callHandler().apply(null, request);
			assertEquals(Boolean.TRUE, second.isError());
			String text = ((TextContent) second.content().get(0)).text();
			assertTrue(text.contains("The server is busy: a tool call is already running"), text);
			tool.release.countDown();
			assertEquals(Boolean.FALSE, first.get().isError());
			awaitRunning(tools, 0);
			CallToolResult third = specification.callHandler().apply(null, request);
			assertEquals(Boolean.FALSE, third.isError(), "a finished call frees its slot");
		} finally {
			tool.release.countDown();
			callers.shutdownNow();
			tools.shutdownNow();
		}
	}

	@Test
	void oneRecoveryCallGetsThroughAFullPoolAndGivesWayOnceAbandoned() throws Exception {
		Preferences node = InstanceScope.INSTANCE.getNode(McpPreferences.QUALIFIER);
		String previous = node.get(McpPreferences.KEY_CALL_TIMEOUT_SECONDS, null);
		StuckTool stuck = new StuckTool();
		StuckTool exit = new StuckTool("eclipse_exit");
		StuckTool laterExit = new StuckTool("eclipse_exit");
		BoundedCallExecutor tools = new BoundedCallExecutor(1);
		ExecutorService callers = Executors.newCachedThreadPool();
		try {
			node.putInt(McpPreferences.KEY_CALL_TIMEOUT_SECONDS, McpPreferences.MIN_CALL_TIMEOUT_SECONDS);
			var mapper = new JacksonMcpJsonMapperSupplier().get();
			var fill = McpToolAdapter.toSpecification(stuck, mapper, tools);
			callers.submit(() -> fill.callHandler().apply(null, new CallToolRequest("stuck_tool", Map.of())));
			awaitRunning(tools, 1);

			var exitRequest = new CallToolRequest("eclipse_exit", Map.of());
			var recovery = McpToolAdapter.toSpecification(exit, mapper, tools);
			Future<CallToolResult> first = callers.submit(() -> recovery.callHandler().apply(null, exitRequest));
			assertTrue(exit.started.await(5, TimeUnit.SECONDS), "a recovery call runs although every slot is taken");
			CallToolResult second = recovery.callHandler().apply(null, exitRequest);
			assertTrue(((TextContent) second.content().get(0)).text().contains("The server is busy"),
					"only one recovery call runs beside full slots");

			assertTrue(((TextContent) first.get().content().get(0)).text().contains("did not finish"));
			var later = McpToolAdapter.toSpecification(laterExit, mapper, tools);
			callers.submit(() -> later.callHandler().apply(null, exitRequest));
			assertTrue(laterExit.started.await(5, TimeUnit.SECONDS),
					"a recovery call that outlived its timeout does not keep out the next one");
		} finally {
			stuck.release.countDown();
			exit.release.countDown();
			laterExit.release.countDown();
			restore(node, previous);
			callers.shutdownNow();
			tools.shutdownNow();
		}
	}

	@Test
	void aFinishedRecoveryCallLetsTheNextOneInAtOnceAndAStopCancelsIt() throws Exception {
		BoundedCallExecutor tools = new BoundedCallExecutor(1);
		try {
			for (int i = 0; i < 200; i++) {
				Future<String> quick = tools.submitBeside(() -> "done");
				assertTrue(quick != null, "the place is free once the result is visible");
				assertEquals("done", quick.get(5, TimeUnit.SECONDS));
			}
		} finally {
			tools.shutdownNow();
		}
		BoundedCallExecutor stopping = new BoundedCallExecutor(1);
		CountDownLatch release = new CountDownLatch(1);
		Future<Boolean> stuck = stopping.submitBeside(() -> release.await(5, TimeUnit.SECONDS));
		assertEquals(null, stopping.submitBeside(() -> Boolean.TRUE), "only one call runs beside the slots");
		stopping.shutdownNow();
		assertTrue(stuck.isCancelled(), "stopping the executor cancels the call beside the slots");
		assertEquals(null, stopping.submitBeside(() -> Boolean.TRUE), "a stopped executor starts nothing");
	}

	@Test
	void aStoppedServerSaysSoInsteadOfBusy() {
		BoundedCallExecutor tools = new BoundedCallExecutor(1);
		tools.shutdownNow();
		var specification = McpToolAdapter.toSpecification(new StuckTool(), new JacksonMcpJsonMapperSupplier().get(), tools);
		CallToolResult result = specification.callHandler().apply(null, new CallToolRequest("stuck_tool", Map.of()));
		assertEquals(Boolean.TRUE, result.isError());
		String text = ((TextContent) result.content().get(0)).text();
		assertTrue(text.contains("The server is stopping"), text);
	}

	/** Waits a few seconds at most, so a slot that is never taken or freed fails the test instead of hanging it. */
	private static void awaitRunning(BoundedCallExecutor tools, int running) throws InterruptedException {
		long deadline = System.nanoTime() + 5_000_000_000L;
		while (tools.running() != running && System.nanoTime() < deadline) {
			Thread.sleep(10);
		}
		assertEquals(running, tools.running());
	}

	@Test
	void readsTheCallLimitFromThePropertyAndKeepsAtLeastOne() {
		String previous = System.getProperty(McpPreferences.MAX_CONCURRENT_CALLS_PROPERTY);
		try {
			System.setProperty(McpPreferences.MAX_CONCURRENT_CALLS_PROPERTY, "5");
			assertEquals(5, McpPreferences.getMaxConcurrentCalls());
			System.setProperty(McpPreferences.MAX_CONCURRENT_CALLS_PROPERTY, "0");
			assertEquals(1, McpPreferences.getMaxConcurrentCalls());
			System.clearProperty(McpPreferences.MAX_CONCURRENT_CALLS_PROPERTY);
			int fromPreference = McpPreferences.getMaxConcurrentCalls();
			System.setProperty(McpPreferences.MAX_CONCURRENT_CALLS_PROPERTY, "32x");
			assertEquals(fromPreference, McpPreferences.getMaxConcurrentCalls(), "a malformed value falls back");
		} finally {
			if (previous == null) {
				System.clearProperty(McpPreferences.MAX_CONCURRENT_CALLS_PROPERTY);
			} else {
				System.setProperty(McpPreferences.MAX_CONCURRENT_CALLS_PROPERTY, previous);
			}
		}
	}

	@Test
	void countsEveryCallThatKeepsRunningAfterItsTimeout() throws Exception {
		Preferences node = InstanceScope.INSTANCE.getNode(McpPreferences.QUALIFIER);
		String previous = node.get(McpPreferences.KEY_CALL_TIMEOUT_SECONDS, null);
		StuckTool tool = new StuckTool();
		ExecutorService tools = Executors.newCachedThreadPool();
		ExecutorService callers = Executors.newFixedThreadPool(2);
		try {
			node.putInt(McpPreferences.KEY_CALL_TIMEOUT_SECONDS, McpPreferences.MIN_CALL_TIMEOUT_SECONDS);
			var specification = McpToolAdapter.toSpecification(tool, new JacksonMcpJsonMapperSupplier().get(), tools);
			var request = new CallToolRequest("stuck_tool", Map.of());
			Future<CallToolResult> first = callers.submit(() -> specification.callHandler().apply(null, request));
			Future<CallToolResult> second = callers.submit(() -> specification.callHandler().apply(null, request));
			String one = ((TextContent) first.get().content().get(0)).text();
			String two = ((TextContent) second.get().content().get(0)).text();
			assertTrue(one.contains("did not finish") && two.contains("did not finish"), one + " / " + two);
			assertTrue(one.contains(" calls are now abandoned") || two.contains(" calls are now abandoned"),
					"the second abandoned call should be counted with the first: " + one + " / " + two);
			assertEquals(Boolean.TRUE, first.get().isError());
		} finally {
			tool.release.countDown();
			restore(node, previous);
			callers.shutdownNow();
			tools.shutdownNow();
		}
	}

	private static void restore(Preferences node, String previous) throws BackingStoreException {
		if (previous == null) {
			node.remove(McpPreferences.KEY_CALL_TIMEOUT_SECONDS);
		} else {
			node.put(McpPreferences.KEY_CALL_TIMEOUT_SECONDS, previous);
		}
		node.flush();
	}
}
