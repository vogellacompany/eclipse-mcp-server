package com.vogella.eclipse.mcp.server.internal;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.runtime.Platform;
import org.eclipse.osgi.service.datalocation.Location;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.FileLocations;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolAnnotations;
import com.vogella.eclipse.mcp.core.McpToolRegistry;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.server.McpPreferences;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ImageContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations;

/**
 * Presents an {@link IMcpTool} as an MCP tool of either protocol generation, under a hard call timeout.
 */
public final class McpToolAdapter {

	/** Set once the tool body has returned, which {@code Future.isDone} cannot tell after a cancel. */
	private static final class Running {
		static final int QUEUED = 0, RUNNING = 1, DONE = 2;

		/** Claimed by the worker on start and by {@link #abandon} for a call that never started, never both. */
		final AtomicInteger state = new AtomicInteger(QUEUED);
	}

	/** Bounds a cause chain that loops. */
	private static final int MAX_CAUSES = 20;

	/** Resolved while the installation can still load the classes this needs. */
	private static final Path INSTALLATION = installation();

	/** Calls that outlived their timeout and whose tool body has not returned yet. */
	private static final Map<String, Running> ABANDONED = new LinkedHashMap<>();

	/** The tools that free the slots stuck calls hold, which therefore run even when every slot is taken. */
	private static final Set<String> RECOVERY_TOOLS = Set.of("eclipse_restart", "eclipse_exit"); //$NON-NLS-1$ //$NON-NLS-2$

	/**
	 * The one recovery call that may run beside full slots at a time. A recovery call that outlives its timeout gives
	 * it back, or a hung restart would keep out every later restart and exit, so each retry after a timeout may leave
	 * one more abandoned thread behind.
	 */
	private static final Semaphore RECOVERY_SLOT = new Semaphore(1);

	/** Tools a client that defers tool schemas should load up front, saving it a search round trip. */
	private static final Set<String> ALWAYS_LOADED = Set.of("eclipse_find_references", "eclipse_get_problems", //$NON-NLS-1$ //$NON-NLS-2$
			"eclipse_run_tests"); //$NON-NLS-1$

	private McpToolAdapter() {
	}

	private static Map<String, Object> meta(IMcpTool tool) {
		return ALWAYS_LOADED.contains(tool.getName()) ? Map.of("anthropic/alwaysLoad", Boolean.TRUE) : null; //$NON-NLS-1$
	}

	/** The annotations of the registered tool of this name; a read tool leaves out the hints it implies. */
	private static McpToolAnnotations annotations(IMcpTool tool) {
		return McpToolRegistry.getInstance().getAnnotations(tool.getName()).orElse(null);
	}

	private static ToolAnnotations sessionAnnotations(IMcpTool tool) {
		McpToolAnnotations declared = annotations(tool);
		if (declared == null) {
			return null;
		}
		ToolAnnotations.Builder builder = ToolAnnotations.builder().readOnlyHint(Boolean.valueOf(declared.readOnly()))
				.openWorldHint(Boolean.valueOf(declared.openWorld()));
		if (!declared.readOnly()) {
			builder.destructiveHint(Boolean.valueOf(declared.destructive()))
					.idempotentHint(Boolean.valueOf(declared.idempotent()));
		}
		return builder.build();
	}

	private static io.modelcontextprotocol.modern.McpSchema.ToolAnnotations statelessAnnotations(IMcpTool tool) {
		McpToolAnnotations declared = annotations(tool);
		if (declared == null) {
			return null;
		}
		var builder = io.modelcontextprotocol.modern.McpSchema.ToolAnnotations.builder()
				.readOnlyHint(Boolean.valueOf(declared.readOnly())).openWorldHint(Boolean.valueOf(declared.openWorld()));
		if (!declared.readOnly()) {
			builder.destructiveHint(Boolean.valueOf(declared.destructive()))
					.idempotentHint(Boolean.valueOf(declared.idempotent()));
		}
		return builder.build();
	}

	public static SyncToolSpecification toSpecification(IMcpTool tool, McpJsonMapper jsonMapper,
			ExecutorService executor) {
		return toSpecification(tool, jsonMapper, executor, INSTALLATION);
	}

	/** As {@link #toSpecification(IMcpTool, McpJsonMapper, ExecutorService)}, for an installation given by the caller. */
	public static SyncToolSpecification toSpecification(IMcpTool tool, McpJsonMapper jsonMapper,
			ExecutorService executor, Path installation) {
		Tool descriptor = Tool.builder().name(tool.getName()).description(tool.getDescription())
				.inputSchema(jsonMapper, tool.getInputSchema()).annotations(sessionAnnotations(tool)).meta(meta(tool))
				.build();
		return SyncToolSpecification.builder().tool(descriptor)
				.callHandler((exchange, request) -> toSessionResult(call(tool, request.arguments(), executor, installation)))
				.build();
	}

	/** The tool for the stateless server of protocol revision 2026-07-28 and later. */
	public static McpSyncTool toStatelessTool(IMcpTool tool, McpJsonMapper jsonMapper, ExecutorService executor) {
		return toStatelessTool(tool, jsonMapper, executor, INSTALLATION);
	}

	/** As {@link #toStatelessTool(IMcpTool, McpJsonMapper, ExecutorService)}, for an installation given by the caller. */
	public static McpSyncTool toStatelessTool(IMcpTool tool, McpJsonMapper jsonMapper, ExecutorService executor,
			Path installation) {
		var descriptor = io.modelcontextprotocol.modern.McpSchema.Tool
				.builder(tool.getName(), jsonMapper, tool.getInputSchema()).description(tool.getDescription())
				.annotations(statelessAnnotations(tool)).meta(meta(tool)).build();
		return McpSyncTool.of(descriptor, (context, request) -> McpSyncResponse
				.result(toStatelessResult(call(tool, request.arguments(), executor, installation))));
	}

	private static CallToolResult toSessionResult(McpToolResult result) {
		CallToolResult.Builder answer = CallToolResult.builder().addTextContent(result.text())
				.isError(Boolean.valueOf(result.isError()));
		for (McpToolResult.Image image : result.images()) {
			answer.addContent(new ImageContent(null, Base64.getEncoder().encodeToString(image.data()), image.mimeType()));
		}
		return answer.build();
	}

	private static io.modelcontextprotocol.modern.McpSchema.CallToolResult toStatelessResult(McpToolResult result) {
		var answer = io.modelcontextprotocol.modern.McpSchema.CallToolResult.builder()
				.addContent(io.modelcontextprotocol.modern.McpSchema.TextContent.builder(result.text()).build())
				.isError(result.isError());
		for (McpToolResult.Image image : result.images()) {
			answer.addContent(io.modelcontextprotocol.modern.McpSchema.ImageContent
					.builder(Base64.getEncoder().encodeToString(image.data()), image.mimeType()).build());
		}
		return answer.build();
	}

	private static McpToolResult call(IMcpTool tool, Map<String, Object> arguments, ExecutorService executor,
			Path installation) {
		// read per call, so that changing the preference takes effect without a restart
		Duration timeout = McpPreferences.getCallTimeout();
		NullProgressMonitor monitor = new NullProgressMonitor();
		Running running = new Running();
		Callable<McpToolResult> work = () -> {
			if (!running.state.compareAndSet(Running.QUEUED, Running.RUNNING)) {
				return null;
			}
			CallBudget.enter(timeout.toSeconds());
			try {
				return tool.call(arguments == null ? Map.of() : arguments, monitor);
			} finally {
				CallBudget.leave();
				running.state.set(Running.DONE);
			}
		};
		Future<McpToolResult> pending;
		Runnable freeRecoverySlot = () -> {
			// not a recovery call
		};
		try {
			pending = executor.submit(work);
		} catch (RejectedExecutionException e) {
			if (executor.isShutdown()) {
				return McpToolResult.error("The server is stopping, so '%s' was not started.".formatted(tool.getName())); //$NON-NLS-1$
			}
			// the calls that fill every slot must not keep out the restart that frees them, but only one such call runs
			if (!RECOVERY_TOOLS.contains(tool.getName()) || !RECOVERY_SLOT.tryAcquire()) {
				return McpToolResult.error(busy(tool.getName(), executor));
			}
			AtomicBoolean held = new AtomicBoolean(true);
			Runnable free = () -> {
				if (held.compareAndSet(true, false)) {
					RECOVERY_SLOT.release();
				}
			};
			freeRecoverySlot = free;
			FutureTask<McpToolResult> task = new FutureTask<>(work);
			Thread thread = new Thread(() -> {
				try {
					task.run();
				} finally {
					free.run();
				}
			}, "MCP recovery call"); //$NON-NLS-1$
			thread.setDaemon(true);
			try {
				thread.start();
			} catch (RuntimeException | Error failure) {
				// out of native threads, the state this path exists for, must not keep the slot forever
				free.run();
				return McpToolResult.error("'%s' could not be started: %s".formatted(tool.getName(), describe(failure))); //$NON-NLS-1$
			}
			pending = task;
		}
		try {
			return pending.get(timeout.toSeconds(), TimeUnit.SECONDS);
		} catch (TimeoutException e) {
			// the monitor stops a cooperative tool; cancel(true) only interrupts, so a blocked
			// tool keeps its thread and must be reported through abandon
			monitor.setCanceled(true);
			pending.cancel(true);
			freeRecoverySlot.run();
			int abandoned = abandon(tool.getName(), running);
			return McpToolResult.error(
					"The tool '%s' did not finish within %d seconds. Raise the timeout in Preferences > General > MCP Server if the operation is expected to take longer.%s" //$NON-NLS-1$
							.formatted(tool.getName(), timeout.toSeconds(), abandoned <= 1 ? "" //$NON-NLS-1$
									: " %d calls are now abandoned and still running in this IDE; they hold locks that block builds and refreshes, so a restart is worth considering." //$NON-NLS-1$
											.formatted(Integer.valueOf(abandoned))));
		} catch (InterruptedException e) {
			// a cancelled task interrupts its call, which has to stop a cooperative tool as a timeout does
			monitor.setCanceled(true);
			pending.cancel(true);
			freeRecoverySlot.run();
			Thread.currentThread().interrupt();
			return McpToolResult.error("The call to '%s' was interrupted.".formatted(tool.getName())); //$NON-NLS-1$
		} catch (ExecutionException e) {
			Throwable cause = e.getCause() == null ? e : e.getCause();
			ILog.get().error("The MCP tool '%s' failed".formatted(tool.getName()), cause); //$NON-NLS-1$
			return McpToolResult.error("The tool '%s' failed: %s%s".formatted(tool.getName(), describe(cause), //$NON-NLS-1$
					missingInstallation(cause, installation)));
		}
	}

	/**
	 * Says that the installation is gone when a class could not be loaded, which
	 * otherwise reads as a missing dependency.
	 */
	public static String missingInstallation(Throwable failure, Path installation) {
		// notExists: a directory that merely cannot be checked is not reported as deleted
		if (installation == null || !Files.notExists(installation)) {
			return ""; //$NON-NLS-1$
		}
		Throwable current = failure;
		for (int depth = 0; current != null && depth < MAX_CAUSES; depth++, current = current.getCause()) {
			if (current instanceof LinkageError || current instanceof ClassNotFoundException) {
				return " The installation this IDE was started from, %s, no longer exists on disk, so it cannot load any class it has not loaded yet. Restart the IDE from an existing installation." //$NON-NLS-1$
						.formatted(installation);
			}
		}
		return ""; //$NON-NLS-1$
	}

	private static Path installation() {
		try {
			Location location = Platform.getInstallLocation();
			return location == null ? null : FileLocations.pathOf(location.getURL());
		} catch (RuntimeException | LinkageError e) {
			return null;
		}
	}

	/**
	 * Some exceptions carry no message, and "failed: null" tells a caller nothing.
	 * Name the type and where it came from instead, and chase the cause chain.
	 */
	private static String describe(Throwable throwable) {
		StringBuilder text = new StringBuilder();
		for (Throwable current = throwable; current != null && text.length() < 500; current = current.getCause()) {
			if (text.length() > 0) {
				text.append(" caused by "); //$NON-NLS-1$
			}
			text.append(current.getMessage() == null || current.getMessage().isBlank()
					? current.getClass().getName()
							+ (current.getStackTrace().length == 0 ? "" : " at " + current.getStackTrace()[0]) //$NON-NLS-1$ //$NON-NLS-2$
					: current.getMessage());
			if (current.getCause() == current) {
				break;
			}
		}
		return text.toString();
	}

	/** Why a call was refused: every slot for tool calls is taken. */
	private static synchronized String busy(String name, ExecutorService executor) {
		ABANDONED.entrySet().removeIf(entry -> entry.getValue().state.get() == Running.DONE);
		int abandoned = ABANDONED.size();
		// the executor's own limit, since the preference may have changed since the server started
		// the limit, not a count read again after the refusal, which a call ending meanwhile would make look below it
		String load = executor instanceof BoundedCallExecutor bounded
				? (bounded.limit() == 1 ? "a tool call is already running, the most it runs at once" //$NON-NLS-1$
						: "%d tool calls are already running, the most it runs at once".formatted(Integer.valueOf(bounded.limit()))) //$NON-NLS-1$
				: "it runs as many tool calls as it can"; //$NON-NLS-1$
		return "The server is busy: %s, so '%s' was not started. Call again once one has finished.%s" //$NON-NLS-1$
				.formatted(load, name, abandoned == 0 ? "" //$NON-NLS-1$
						: " %d of them outlived their timeout and still hold locks; a restart of the IDE frees them." //$NON-NLS-1$
								.formatted(Integer.valueOf(abandoned)));
	}

	/**
	 * Remembers a call that outlived its timeout, and reports how many are still
	 * running. Nothing can kill a thread stuck in native code, so the containment
	 * available is to stop the leak being invisible.
	 */
	private static synchronized int abandon(String name, Running running) {
		ABANDONED.entrySet().removeIf(entry -> entry.getValue().state.get() == Running.DONE);
		// claimed before the worker started, so it never will, or finished just after the timeout
		if (running.state.compareAndSet(Running.QUEUED, Running.DONE) || running.state.get() == Running.DONE) {
			return ABANDONED.size();
		}
		ABANDONED.put(name + "@" + System.nanoTime(), running); //$NON-NLS-1$
		if (ABANDONED.size() > 1) {
			ILog.get().warn("%d MCP tool calls are abandoned and still running: %s" //$NON-NLS-1$
					.formatted(Integer.valueOf(ABANDONED.size()), ABANDONED.keySet()));
		}
		return ABANDONED.size();
	}
}
