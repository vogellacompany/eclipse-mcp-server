package com.vogella.eclipse.mcp.ui.internal;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

import org.eclipse.core.runtime.ILog;
import org.eclipse.swt.SWTException;
import org.eclipse.swt.widgets.Display;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.Deadline;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.UiDispatch;
import com.vogella.eclipse.mcp.core.UiDispatch.StillRunning;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Runs work on the UI thread on behalf of a tool call.
 * <p>
 * Always {@code asyncExec} and never {@code syncExec}: the call arrives on a
 * Jetty worker thread, and a busy or blocked UI must not take that thread with
 * it. The timeout is what turns a frozen IDE into an answer instead of a
 * request that never returns.
 */
public final class UiThread {

	static final String NO_WORKBENCH = "There is no running workbench.";

	/** The answer for a wait that gave up, which also says the work will not run later. */
	public static final String TIMED_OUT = "The Eclipse UI did not process the request within %d seconds. The request was withdrawn and will not run later, so retry it once the UI is responsive; a thread dump of the IDE, from jstack or jcmd, shows what it is doing. The wait is 'UI thread wait' (uiWaitSeconds) in Preferences > General > MCP Server, capped by the tool call timeout.";

	/** The answer for a wait that gave up on work that had already started. */
	public static final String STILL_RUNNING = "The Eclipse UI started the request but did not finish it within %d seconds. It was NOT withdrawn and is still running, behind a dialog it opened or because it is slow, so do not repeat it. Look for a dialog with eclipse_list_ui_targets, and check what the request changed before doing anything else.";

	private UiThread() {
	}

	/** The error text for a withdrawn request, a JSON object so a client can tell a safe retry apart without parsing prose. */
	public static String withdrawn(long waitedSeconds) {
		return new JsonObject().put("withdrawn", Boolean.TRUE)
				.put("waitedSeconds", Long.valueOf(waitedSeconds))
				.put("message", TIMED_OUT.formatted(Long.valueOf(waitedSeconds))).toString();
	}

	/**
	 * Whether this call is already on the UI thread.
	 * <p>
	 * Queueing from there and then waiting on the future would block the very
	 * thread that has to run it, so every entry point runs the work inline
	 * instead. This is what lets one tool call several others in a single
	 * asyncExec, which is the only way a transient state such as a content assist
	 * popup survives between them.
	 */
	static boolean onUiThread() {
		return Workbenches.running() && Workbenches.display() == Display.getCurrent();
	}

	/**
	 * Runs work on the UI thread after a wall-clock delay. Unlike {@code Display.timerExec} it does not wait on the
	 * display clock, which SWT's headless backend with {@code swt.headless.clock=controlled} only advances on request.
	 */
	static void later(Display display, long millis, Runnable work) {
		CompletableFuture.delayedExecutor(millis, TimeUnit.MILLISECONDS).execute(() -> {
			try {
				display.asyncExec(work);
			} catch (SWTException e) {
				// the display was disposed during the delay, which ends whatever the work was for
			}
		});
	}

	/**
	 * Queues work on the UI thread, or runs it here when this already is the UI
	 * thread.
	 * <p>
	 * The tools that keep a future of their own call this rather than asyncExec:
	 * queueing from the UI thread and then waiting on the future blocks the thread
	 * that would run it, which is what a step of an atomic script does when it
	 * calls another tool.
	 */
	static void exec(Runnable work) {
		if (onUiThread()) {
			work.run();
		} else {
			Workbenches.display().asyncExec(work);
		}
	}

	/** Runs the work here and now, turning a failure into the same shape a wait produces. */
	private static Outcome inline(Supplier<JsonObject> work) {
		try {
			return new Outcome(work.get(), null, null);
		} catch (Throwable e) {
			return new Outcome(null, Workbenches.describe(e), null);
		}
	}

	/**
	 * What the UI thread answered, or why it did not. Exactly one of value and error is set;
	 * {@code withdrawnAfter} is the wait in seconds when the error is a request given up before it ran.
	 */
	public record Outcome(JsonObject value, String error, Integer withdrawnAfter) {

		/** The error as a tool result, a JSON object carrying {@code withdrawn} when the request never ran. */
		public McpToolResult errorResult() {
			return McpToolResult.error(withdrawnAfter != null ? withdrawn(withdrawnAfter.intValue()) : error);
		}
	}

	/**
	 * What a capped wait came to when a timeout is part of the answer rather than
	 * an error. {@code value} and {@code error} are mutually exclusive, and both are
	 * unset when {@code timedOut} is set.
	 */
	public record TimedOutcome(JsonObject value, boolean timedOut, String error) {
	}

	/**
	 * Work for the UI thread that either runs or is withdrawn, never both.
	 * <p>
	 * It catches {@link Throwable} and not {@link RuntimeException}: SWT reports an
	 * exhausted handle table as {@code SWTError}, and an {@code Error} that only
	 * escaped into the event loop would leave the caller waiting out its timeout and
	 * then blaming a frozen UI.
	 */
	public static final class Request<T> extends CompletableFuture<T> implements Runnable {

		private final Callable<T> work;

		/** Claimed by whichever comes first, the work starting or the wait giving up. */
		private final AtomicBoolean claimed = new AtomicBoolean();

		public Request(Callable<T> work) {
			this.work = work;
		}

		@Override
		public void run() {
			if (!claimed.compareAndSet(false, true)) {
				return;
			}
			try {
				complete(work.call());
			} catch (Throwable e) {
				completeExceptionally(e);
			}
		}

		/** Gives up on work that has not started; answers false when it runs or has run. */
		public boolean withdraw() {
			return claimed.compareAndSet(false, true) && cancel(false);
		}

		/** Waits for the answer and withdraws the work when it does not come; {@link StillRunning} when it had started. */
		public T await(long millis) throws TimeoutException, InterruptedException, ExecutionException {
			try {
				return get(millis, TimeUnit.MILLISECONDS);
			} catch (TimeoutException e) {
				if (withdraw()) {
					throw e;
				}
				if (isDone()) {
					return get();
				}
				logLateFailure(this, "had answered that it was still running");
				throw new StillRunning();
			} catch (InterruptedException e) {
				withdraw();
				throw e;
			}
		}
	}

	/** Queues the work, or runs it here on the UI thread; {@code null} when there is no workbench to queue it on. */
	static <T> Request<T> submit(Callable<T> work) {
		if (Workbenches.display() == null) {
			return null;
		}
		Request<T> request = new Request<>(work);
		exec(request);
		return request;
	}

	/** The message for a wait that ended in neither an answer nor a timeout. */
	public static String failure(Exception e) {
		if (e instanceof InterruptedException) {
			Thread.currentThread().interrupt();
			return "The request was interrupted.";
		}
		return Workbenches.describe(e.getCause() == null ? e : e.getCause());
	}

	/**
	 * The same, for a tool whose timeout is an answer rather than a failure. The
	 * future is left uncancelled, because the work keeps running and cancelling
	 * would only drop the record of what it went on to do. Unlike {@link #run},
	 * a timed request that has not started yet still runs later, which is what
	 * the answer of eclipse_run_workbench_command says.
	 */
	public static TimedOutcome timed(long timeoutSeconds, Supplier<JsonObject> work) {
		return timed(timeoutSeconds, work, null, null);
	}

	/** The same, answering early with what {@code onDialog} makes of a dialog the work is still running inside. */
	static TimedOutcome timed(long timeoutSeconds, Supplier<JsonObject> work, DialogWatch watch,
			Function<DialogWatch.Seen, JsonObject> onDialog) {
		if (onUiThread()) {
			Outcome outcome = inline(work);
			return new TimedOutcome(outcome.value(), false, outcome.error());
		}
		Request<JsonObject> pending = submit(work::get);
		if (pending == null) {
			return new TimedOutcome(null, false, NO_WORKBENCH);
		}
		return awaitTimed(pending, timeoutSeconds, watch, onDialog);
	}

	/** The wait of a timed request, separate so that it can be exercised without a workbench. */
	public static TimedOutcome awaitTimed(CompletableFuture<JsonObject> pending, long timeoutSeconds, DialogWatch watch,
			Function<DialogWatch.Seen, JsonObject> onDialog) {
		Deadline deadline = Deadline.inSeconds(timeoutSeconds);
		try {
			DialogWatch.Seen dialog = watch == null ? null : watch.await(pending, deadline);
			if (dialog != null) {
				logLateFailure(pending, "had answered that the dialog '%s' was open".formatted(dialog.title()));
				return new TimedOutcome(onDialog.apply(dialog), false, null);
			}
			return new TimedOutcome(
					pending.get(deadline.leftMillis(), TimeUnit.MILLISECONDS), false, null);
		} catch (TimeoutException e) {
			return new TimedOutcome(null, true, null);
		} catch (InterruptedException | ExecutionException e) {
			return new TimedOutcome(null, false, failure(e));
		}
	}

	private static void logLateFailure(CompletableFuture<?> pending, String answered) {
		pending.whenComplete((value, error) -> {
			if (error != null) {
				ILog.get().error("A UI request failed after its call %s.".formatted(answered), error);
			}
		});
	}

	/**
	 * Tools outside the UI bundle reach the UI thread through this executor. It
	 * runs inline without a workbench, so a headless run behaves as if nothing
	 * were registered.
	 */
	static final UiDispatch.Executor EXECUTOR = new UiDispatch.Executor() {
		@Override
		public <T> T call(Callable<T> work, int timeoutSeconds) throws Exception {
			if (!Workbenches.running() || onUiThread()) {
				return work.call();
			}
			try {
				return submit(work).await(CallBudget.uiWaitSeconds(timeoutSeconds) * 1000L);
			} catch (ExecutionException e) {
				throw e.getCause() instanceof Exception cause ? cause : e;
			}
		}
	};

	public static McpToolResult call(long timeoutSeconds, Supplier<JsonObject> work) {
		Outcome outcome = run(timeoutSeconds, work);
		return outcome.error() == null ? McpToolResult.of(outcome.value().toString()) : outcome.errorResult();
	}

	/**
	 * The same, for a caller that is not answering a tool call of its own and has
	 * to fold the failure into an answer somebody else is writing.
	 */
	static Outcome run(long timeoutSeconds, Supplier<JsonObject> work) {
		return run(timeoutSeconds, work, null, null);
	}

	/**
	 * The same, answering with what {@code onDialog} makes of a dialog the work opened and is
	 * still running inside, since the work only returns once somebody closes it.
	 */
	static Outcome run(long timeoutSeconds, Supplier<JsonObject> work, DialogWatch watch,
			Function<DialogWatch.Seen, JsonObject> onDialog) {
		if (onUiThread()) {
			return inline(work);
		}
		Request<JsonObject> pending = submit(work::get);
		if (pending == null) {
			return new Outcome(null, NO_WORKBENCH, null);
		}
		int wait = CallBudget.uiWaitSeconds(timeoutSeconds);
		Deadline deadline = Deadline.inSeconds(wait);
		try {
			DialogWatch.Seen dialog = watch == null ? null : watch.await(pending, deadline);
			if (dialog != null) {
				logLateFailure(pending, "had answered that the dialog '%s' was open".formatted(dialog.title()));
				return new Outcome(onDialog.apply(dialog), null, null);
			}
			return new Outcome(pending.await(deadline.leftMillis()), null, null);
		} catch (StillRunning e) {
			return new Outcome(null, STILL_RUNNING.formatted(Integer.valueOf(wait)), null);
		} catch (TimeoutException e) {
			return new Outcome(null, TIMED_OUT.formatted(Integer.valueOf(wait)), Integer.valueOf(wait));
		} catch (InterruptedException | ExecutionException e) {
			pending.withdraw();
			return new Outcome(null, failure(e), null);
		}
	}
}
