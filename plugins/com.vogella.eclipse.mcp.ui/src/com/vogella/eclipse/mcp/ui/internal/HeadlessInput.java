package com.vogella.eclipse.mcp.ui.internal;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.eclipse.core.runtime.ILog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Display;

import com.vogella.eclipse.mcp.core.CallBudget;

/**
 * Pointer input for SWT's headless backend, which has no window system to post to: its
 * {@code RecordingInput} feeds the events to the display directly. Reached by name, so the bundle stays usable on
 * every other platform. The input methods run on the UI thread and answer {@code null} or why they failed; the ones
 * that wait are for a worker thread.
 */
public final class HeadlessInput {

	static final String METHOD = "headless";
	private static final String PACKAGE = "org.eclipse.swt.internal.headless.";
	private static final String RECORDING_INPUT = PACKAGE + "RecordingInput";

	/** For the frames a pause paints, which can take longer than the pause itself. */
	private static final long PAUSE_SLACK_MILLIS = 2_000;

	private static final long ARRIVAL_MILLIS = 10_000;

	private static final AtomicBoolean QUEUE_FAILURE_LOGGED = new AtomicBoolean();

	private HeadlessInput() {
	}

	/** Whether SWT runs on its headless backend. */
	public static boolean applies() {
		return METHOD.equals(SWT.getPlatform());
	}

	/** Moves the pointer to a display point. */
	public static String mouseMove(int x, int y) {
		return invoke("mouseMove", new Class<?>[] { int.class, int.class }, Integer.valueOf(x), Integer.valueOf(y));
	}

	/** Presses or releases a button where the pointer is. */
	static String mouseButton(int button, boolean down) {
		return invoke("mouseButton", new Class<?>[] { int.class, boolean.class }, Integer.valueOf(button),
				Boolean.valueOf(down));
	}

	/** Turns the wheel at the pointer, SWT's way round: positive lines scroll up, positive columns left. */
	static String wheel(boolean horizontal, int count) {
		return invoke(horizontal ? "horizontalWheel" : "wheel", new Class<?>[] { int.class }, Integer.valueOf(count));
	}

	/**
	 * Waits on the display thread while timers run and paint; with {@code swt.headless.clock=controlled} it steps the
	 * display clock to each deadline instead of sleeping, so the recording shows the whole pause at little wall time.
	 */
	static String pause(long millis) {
		return invoke("pause", new Class<?>[] { long.class }, Long.valueOf(millis));
	}

	/**
	 * Runs {@link #pause} on the UI thread from a worker, answering {@code null} once done or why it could not, so the
	 * caller can fall back to sleeping.
	 */
	static String pauseFromWorker(long millis) {
		return pauseFromWorker(millis, CallBudget.leftMillis());
	}

	/** The longest pause that leaves room in the call for the wait to outlast it. */
	static int longestPauseMillis() {
		return longestPauseMillis(CallBudget.leftMillis());
	}

	/** The same for a wait that has {@code left} milliseconds. */
	static int longestPauseMillis(long left) {
		return (int) Math.max(1, left - Math.min(PAUSE_SLACK_MILLIS, left / 10));
	}

	/** The same, waiting at most {@code maxWaitMillis} for a pause that is held up. */
	static String pauseFromWorker(long millis, long maxWaitMillis) {
		if (UiThread.onUiThread()) {
			return pause(millis);
		}
		if (!Workbenches.running()) {
			return UiThread.NO_WORKBENCH;
		}
		return await(Workbenches.display()::asyncExec, () -> pause(millis),
				Math.min(millis + PAUSE_SLACK_MILLIS, maxWaitMillis));
	}

	/**
	 * Hands the pause to the UI thread and waits a bounded time. A pause dispatches events, so one that opens a modal
	 * dialog returns only when that closes; a later pause then runs inside the dialog's event loop.
	 */
	public static String await(Consumer<Runnable> uiThread, Supplier<String> pause, long waitMillis) {
		CompletableFuture<String> pending = new CompletableFuture<>();
		// claimed by whichever comes first, the pause starting or the wait giving up
		AtomicBoolean claimed = new AtomicBoolean();
		uiThread.accept(() -> {
			if (!claimed.compareAndSet(false, true)) {
				return;
			}
			try {
				pending.complete(pause.get());
			} catch (Throwable e) {
				pending.completeExceptionally(e);
			}
		});
		try {
			return pending.get(waitMillis, TimeUnit.MILLISECONDS);
		} catch (TimeoutException e) {
			return claimed.compareAndSet(false, true)
					? "the UI thread did not start the pause within %d ms".formatted(Long.valueOf(waitMillis))
					: "the pause did not return within %d ms, as when a dialog opened during it"
							.formatted(Long.valueOf(waitMillis));
		} catch (InterruptedException | ExecutionException e) {
			claimed.set(true);
			return UiThread.failure(e);
		}
	}

	/**
	 * Queues work behind the input already posted to the display, which this backend dispatches one event per turn of the
	 * event loop while an {@code asyncExec} overtakes it. Answers false, without running it, where that is not possible.
	 */
	public static boolean afterPostedInput(Display display, Runnable work) {
		if (!applies()) {
			return false;
		}
		try {
			ClassLoader swt = SWT.class.getClassLoader();
			Method access = Class.forName(PACKAGE + "Headless", true, swt).getDeclaredMethod("requireAccess", Display.class);
			access.setAccessible(true);
			Class.forName(PACKAGE + "HeadlessAccess", true, swt).getMethod("post", Runnable.class)
					.invoke(access.invoke(null, display), work);
			return true;
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			if (QUEUE_FAILURE_LOGGED.compareAndSet(false, true)) {
				ILog.get().warn("Work cannot be queued behind posted input on this SWT, so waits can end before posted keys arrive", e);
			}
			return false;
		}
	}

	/**
	 * Waits, on a worker, until the UI has dispatched the input {@code marker} was queued behind; a dialog that input
	 * opens dispatches the marker itself.
	 */
	static boolean arrived(CompletableFuture<Void> marker) {
		try {
			marker.get(Math.min(CallBudget.leftMillis(), ARRIVAL_MILLIS), TimeUnit.MILLISECONDS);
			return true;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		} catch (ExecutionException | TimeoutException e) {
			return false;
		}
	}

	private static String invoke(String name, Class<?>[] types, Object... arguments) {
		try {
			Method method = Class.forName(RECORDING_INPUT, true, SWT.class.getClassLoader()).getMethod(name, types);
			method.invoke(null, arguments);
			return null;
		} catch (InvocationTargetException e) {
			Throwable cause = e.getCause();
			return "the headless backend refused %s: %s".formatted(name, cause == null ? e : cause);
		} catch (ReflectiveOperationException | LinkageError e) {
			return "this SWT has no %s.%s, which the headless backend needs for input".formatted(RECORDING_INPUT,
					name);
		}
	}
}
