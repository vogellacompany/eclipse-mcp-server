package com.vogella.eclipse.mcp.server.internal;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.eclipse.core.runtime.ILog;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCResponse.JSONRPCError;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.McpSchema.ClientCapabilities;
import io.modelcontextprotocol.modern.McpSchema.Result;
import io.modelcontextprotocol.modern.McpSchema.ResultType;
import io.modelcontextprotocol.modern.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.modern.server.McpAsyncResponse;
import io.modelcontextprotocol.modern.server.McpFeature;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * The Tasks extension (io.modelcontextprotocol/tasks) around the tools feature: a
 * {@code tools/call} from a client that declares the extension and that has not finished
 * after {@code taskAfter} is answered with a task handle instead, which the client polls
 * with {@code tasks/get} while the call keeps running. Every other request, and every call
 * that finishes in time, is answered as without the extension.
 */
public final class TasksFeature implements McpFeature {

	public static final String EXTENSION = "io.modelcontextprotocol/tasks"; //$NON-NLS-1$

	static final String GET = "tasks/get"; //$NON-NLS-1$

	static final String UPDATE = "tasks/update"; //$NON-NLS-1$

	static final String CANCEL = "tasks/cancel"; //$NON-NLS-1$

	/** How long the server keeps a task from its creation. */
	static final Duration TTL = Duration.ofHours(1);

	static final long POLL_INTERVAL_MILLIS = 1_000;

	private static final String WORKING = "working"; //$NON-NLS-1$

	private static final String COMPLETED = "completed"; //$NON-NLS-1$

	private static final String FAILED = "failed"; //$NON-NLS-1$

	private static final String CANCELLED = "cancelled"; //$NON-NLS-1$

	/** One running or finished call. Its state changes once, from working to a terminal status. */
	private static final class Task {

		final String id = UUID.randomUUID().toString();

		final Instant created = Instant.now();

		final String tool;

		volatile CompletableFuture<?> work;

		volatile Instant updated = created;

		volatile String status = WORKING;

		volatile String statusMessage;

		volatile Map<String, Object> result;

		volatile Map<String, Object> error;

		Task(String tool) {
			this.tool = tool;
		}

		synchronized boolean finish(String terminal, String message, Map<String, Object> answer,
				Map<String, Object> failure) {
			if (!WORKING.equals(status)) {
				return false;
			}
			result = answer;
			error = failure;
			statusMessage = message;
			updated = Instant.now();
			status = terminal;
			return true;
		}

		boolean expired(Instant now) {
			return created.plus(TTL).isBefore(now);
		}
	}

	private final McpFeature tools;

	private final McpJsonMapper jsonMapper;

	private final Duration taskAfter;

	private final Map<String, Task> tasks = new ConcurrentHashMap<>();

	/** Wraps {@code tools}, the SDK's tools feature, and makes a call a task once it ran {@code taskAfter}. */
	public TasksFeature(McpFeature tools, McpJsonMapper jsonMapper, Duration taskAfter) {
		this.tools = tools;
		this.jsonMapper = jsonMapper;
		this.taskAfter = taskAfter;
	}

	@Override
	public Set<String> methods() {
		Set<String> methods = new HashSet<>(tools.methods());
		methods.addAll(Set.of(GET, UPDATE, CANCEL));
		return methods;
	}

	@Override
	public Set<String> inputRequiredMethods() {
		return tools.inputRequiredMethods();
	}

	@Override
	public void capabilities(ServerCapabilities.Builder builder) {
		tools.capabilities(builder);
		builder.extension(EXTENSION, Map.of());
	}

	@Override
	public Mono<? extends McpAsyncResponse<? extends Result>> handle(McpRequestContext ctx, Object params) {
		String method = ctx.method();
		if (!Set.of(GET, UPDATE, CANCEL).contains(method)) {
			return McpSchema.METHOD_TOOLS_CALL.equals(method) && declares(ctx) && !ctx.isRetry() ? call(ctx, params)
					: tools.handle(ctx, params);
		}
		return Mono.fromSupplier(() -> {
			if (!declares(ctx)) {
				throw McpException.missingClientCapability(
						ClientCapabilities.builder().extensions(Map.of(EXTENSION, Map.of())).build());
			}
			purge();
			Task task = params instanceof Map<?, ?> map && map.get("taskId") instanceof String id ? tasks.get(id) : null; //$NON-NLS-1$
			if (task == null) {
				throw McpException.invalidParams("Unknown or expired task"); //$NON-NLS-1$
			}
			return switch (method) {
				case GET -> McpAsyncResponse.result(state(task, ResultType.COMPLETE));
				case CANCEL -> {
					CompletableFuture<?> work = task.work;
					if (task.finish(CANCELLED, "Cancelled by the client", null, null) && work != null) { //$NON-NLS-1$
						// interrupts the call, whose tool monitor is then cancelled
						work.cancel(true);
					}
					yield McpAsyncResponse.result(new ExtensionResults.Acknowledged());
				}
				// no task of this server ever asks for input, so there is nothing to answer
				default -> McpAsyncResponse.result(new ExtensionResults.Acknowledged());
			};
		});
	}

	/** Runs the call off the request thread and answers with its result or, once it runs long, a task. */
	private Mono<McpAsyncResponse<? extends Result>> call(McpRequestContext ctx, Object params) {
		String tool = params instanceof Map<?, ?> map && map.get("name") instanceof String name ? name : "?"; //$NON-NLS-1$ //$NON-NLS-2$
		CompletableFuture<McpAsyncResponse<? extends Result>> work = tools.handle(ctx, params)
				.<McpAsyncResponse<? extends Result>>map(response -> response)
				.subscribeOn(Schedulers.boundedElastic()).toFuture();
		return Mono.fromFuture(work, true).timeout(taskAfter, Mono.fromSupplier(task(tool, work)));
	}

	private Supplier<McpAsyncResponse<? extends Result>> task(String tool, CompletableFuture<McpAsyncResponse<? extends Result>> work) {
		return () -> {
			purge();
			Task task = new Task(tool);
			task.work = work;
			tasks.put(task.id, task);
			work.whenComplete((response, failure) -> complete(task, response, failure));
			return McpAsyncResponse.result(state(task, ExtensionResults.TASK));
		};
	}

	private void complete(Task task, McpAsyncResponse<? extends Result> response, Throwable failure) {
		Throwable cause = failure instanceof java.util.concurrent.CompletionException && failure.getCause() != null
				? failure.getCause()
				: failure;
		if (cause instanceof java.util.concurrent.CancellationException) {
			task.finish(CANCELLED, null, null, null);
		} else if (cause instanceof McpException mcp) {
			task.finish(FAILED, mcp.getMessage(), null, error(mcp.error()));
		} else if (cause != null) {
			ILog.get().error("The task for a call to '%s' failed".formatted(task.tool), cause); //$NON-NLS-1$
			task.finish(FAILED, "Internal error", null, //$NON-NLS-1$
					error(new JSONRPCError(McpSchema.ErrorCodes.INTERNAL_ERROR, "Internal error", null))); //$NON-NLS-1$
		} else if (response instanceof McpAsyncResponse.Result<? extends Result> answer) {
			task.finish(COMPLETED, null, jsonMapper.convertValue(answer.result(), MAP), null);
		} else {
			// a streaming answer needs the request's stream, which a task no longer has
			task.finish(FAILED, "The tool answered with a stream, which a task cannot carry", null, //$NON-NLS-1$
					error(new JSONRPCError(McpSchema.ErrorCodes.INTERNAL_ERROR, "Internal error", null))); //$NON-NLS-1$
		}
	}

	private static final io.modelcontextprotocol.json.TypeRef<Map<String, Object>> MAP = new io.modelcontextprotocol.json.TypeRef<>() {
	};

	private Map<String, Object> error(JSONRPCError error) {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("code", error.code()); //$NON-NLS-1$
		map.put("message", error.message()); //$NON-NLS-1$
		if (error.data() != null) {
			map.put("data", jsonMapper.convertValue(error.data(), Object.class)); //$NON-NLS-1$
		}
		return map;
	}

	private static ExtensionResults.TaskState state(Task task, String resultType) {
		boolean poll = WORKING.equals(task.status);
		return new ExtensionResults.TaskState(resultType, task.id, task.status, task.statusMessage,
				task.created.toString(), task.updated.toString(), Long.valueOf(TTL.toMillis()),
				poll ? Long.valueOf(POLL_INTERVAL_MILLIS) : null, task.result, task.error, null);
	}

	private static boolean declares(McpRequestContext ctx) {
		ClientCapabilities capabilities = ctx.clientCapabilities();
		return capabilities != null && capabilities.extensions() != null
				&& capabilities.extensions().containsKey(EXTENSION);
	}

	/** Forgets tasks past their time to live, cancelling one that is somehow still running. */
	private void purge() {
		Instant now = Instant.now();
		tasks.values().removeIf(task -> {
			if (!task.expired(now)) {
				return false;
			}
			CompletableFuture<?> work = task.work;
			if (work != null) {
				work.cancel(true);
			}
			return true;
		});
	}

	/** Cancels every running task, for a server that stops. */
	public void close() {
		tasks.values().forEach(task -> {
			CompletableFuture<?> work = task.work;
			if (work != null) {
				work.cancel(true);
			}
		});
		tasks.clear();
	}
}
