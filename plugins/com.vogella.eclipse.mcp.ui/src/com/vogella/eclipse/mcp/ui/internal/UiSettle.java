package com.vogella.eclipse.mcp.ui.internal;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.Deadline;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Waits until the UI looks to have stopped working, and says what it could not
 * see while deciding that.
 * <p>
 * THIS IS A HEURISTIC AND THE ANSWER SAYS SO. Three things are observed: work
 * queued with {@code asyncExec}, which a fence posted to the Display proves has
 * drained; the job manager, which reports what is running, waiting or sleeping;
 * and the text editors' reconcilers, through {@link Reconcilers}, which is the
 * only one of the three that is not public API.
 * <p>
 * The reconciler is there because it was the case that hurt most: it starts as a
 * job and hands over to a plain daemon thread, so it is invisible to the other
 * two, and semantic highlighting landed after everything observable had gone
 * quiet. Reading it costs a reflective reach into internals that can change in
 * any release, which is why an unreadable reconciler counts as busy rather than
 * idle.
 * <p>
 * What remains unobservable is any OTHER plain background thread, and work that
 * has not been scheduled yet.
 * <p>
 * A dialog that opens during the wait, such as a trust prompt a provisioning job
 * waits on, ends the wait at once: the job cannot finish until someone answers it.
 * <p>
 * So this reduces flakiness and cannot remove it. A caller that needs to be
 * right asserts the thing it cares about, the way a content assist scenario
 * checks that the proposal rows are there rather than waiting for them to be.
 * <p>
 * The wait is bounded by the server's call timeout and stops when the call is
 * cancelled, so an abandoned call does not keep posting fences.
 */
final class UiSettle {

	/** Long enough that a busy UI thread is visible, short enough not to dominate a pass. */
	private static final long FENCE_BUDGET_MILLIS = 250;

	private UiSettle() {
	}

	/**
	 * Runs rounds of fence-then-check until {@code quietPasses} consecutive ones
	 * find nothing, or the budget runs out.
	 *
	 * @param quietPasses how many consecutive quiet rounds count as settled
	 * @param timeoutMillis the whole budget, after which it answers unsettled
	 * @param pauseMillis how long to wait between rounds, which is what gives
	 *        work scheduled with a small delay a chance to appear
	 * @param monitor cancelled when the caller gave up, may be {@code null}
	 */
	static JsonObject settle(int quietPasses, long timeoutMillis, long pauseMillis, IProgressMonitor monitor) {
		if (UiThread.onUiThread()) {
			// a fence posted from the UI thread runs on the waiting thread and proves nothing
			return new JsonObject().put("settled", Boolean.FALSE)
					.put("reason",
							"This call is already on the UI thread, as when a batch of tools runs in one UI turn. Nothing can drain the display queue from inside it, because the runnables waiting there are behind this one. Settle before the batch starts.");
		}
		Display display = Workbenches.display();
		long requested = timeoutMillis;
		// the server aborts the call at its timeout and the loop would carry on
		// without anyone to answer, posting fences into an IDE nobody is waiting on
		timeoutMillis = Math.min(timeoutMillis, CallBudget.maxWaitSeconds() * 1000L);
		String clamped = timeoutMillis < requested
				? "Waited %d of the %d seconds asked for, because the server aborts any call that outlasts its %d second tool call timeout, which is set in Preferences > General > MCP Server. Call again to keep waiting."
						.formatted(Long.valueOf(timeoutMillis / 1000), Long.valueOf(requested / 1000),
								Integer.valueOf(CallBudget.callTimeoutSeconds()))
				: null;
		Deadline deadline = Deadline.inMillis(timeoutMillis);
		long started = Deadline.now();
		int rounds = 0;
		int consecutive = 0;
		long slowestFence = 0;
		long slowestProbe = 0;
		JsonObject jobs = null;
		Reconcilers.State reconcilers = null;
		Baseline baseline = new Baseline();
		Object candidate = null;
		JsonArray dialogs = null;
		while (!deadline.passed()) {
			if (monitor != null && monitor.isCanceled()) {
				return answer(false, rounds, consecutive, started, slowestFence, slowestProbe, jobs, reconcilers,
						"The call was cancelled before the UI settled.", clamped, dialogs, null);
			}
			rounds++;
			// one hop: the fence proves the queue drained, and the reconcilers can only be read on the UI thread
			Fenced fenced = fence(display, deadline.leftMillis(), baseline);
			long fence = fenced.millis();
			reconcilers = fenced.reconcilers();
			if (fenced.dialogs() != null) {
				dialogs = fenced.dialogs();
			}
			slowestFence = Math.max(slowestFence, Math.max(fence, 0));
			long probe = reconcilers == null ? 0 : reconcilers.probeMillis();
			slowestProbe = Math.max(slowestProbe, probe);
			jobs = jobSnapshot();
			boolean uiBusy = fence < 0 || fence > FENCE_BUDGET_MILLIS;
			boolean jobsBusy = Boolean.TRUE.equals(jobs.remove("busy"));
			boolean reconciling = reconcilers != null && reconcilers.isBusy();
			if (uiBusy || jobsBusy || reconciling) {
				consecutive = 0;
				// seen on two rounds in a row, so a dialog flashing past does not end the wait
				DialogWatch.Seen opened = fenced.opened();
				if (opened != null && opened.key().equals(candidate)) {
					return answer(false, rounds, consecutive, started, slowestFence, slowestProbe, jobs, reconcilers,
							"The dialog '%s' opened during the wait and is likely what the busy work waits on; answer it with eclipse_dismiss_dialog and settle again."
									.formatted(opened.title()),
							clamped, dialogs, opened);
				}
				candidate = opened == null ? null : opened.key();
			} else {
				consecutive++;
				if (consecutive >= quietPasses) {
					return answer(true, rounds, consecutive, started, slowestFence, slowestProbe, jobs, reconcilers,
							null, clamped, dialogs, null);
				}
			}
			// never let the probes take more of the UI thread than the pauses leave
			// free: a slow probe stretches the pause rather than the freeze
			sleep(Math.max(pauseMillis, probe), deadline);
		}
		return answer(false, rounds, consecutive, started, slowestFence, slowestProbe, jobs, reconcilers,
				"The budget ran out with %d of the %d consecutive quiet rounds needed. Something kept the UI thread or the job manager busy; jobs below is what it looked like at the end, and a dialog under modalDialogs may be what a job waits on."
						.formatted(Integer.valueOf(consecutive), Integer.valueOf(quietPasses)),
				clamped, dialogs, null);
	}

	private static JsonObject answer(boolean settled, int rounds, int consecutive, long started, long slowestFence,
			long slowestProbe, JsonObject jobs, Reconcilers.State reconcilers, String reason, String clamped,
			JsonArray dialogs, DialogWatch.Seen opened) {
		JsonObject answer = new JsonObject().put("settled", Boolean.valueOf(settled));
		if (opened != null) {
			answer.put("dialogOpen", Boolean.TRUE).put("dialog", opened.title())
					.put("nativeDialog", Boolean.valueOf(opened.nativeDialog()));
		}
		if (dialogs != null && !dialogs.isEmpty()) {
			answer.put("modalDialogs", dialogs);
		}
		return answer
				.put("reconcilers", reconcilers == null ? null : reconcilers.describe())
				.put("rounds", Integer.valueOf(rounds))
				.put("consecutiveQuietRounds", Integer.valueOf(consecutive))
				.put("elapsedMillis", Long.valueOf(Deadline.millisSince(started)))
				.put("slowestFenceMillis", Long.valueOf(slowestFence))
				.put("slowestProbeMillis", Long.valueOf(slowestProbe))
				.put("jobs", jobs)
				.put("reason", reason)
				.put("clamped", clamped)
				.put("cannotSee",
						"A native dialog holding a handler, such as a file picker, which eclipse_list_ui_targets reports under nativeDialogs. Any plain background thread other than a text editor's reconciler, and work that has not been scheduled yet. The reconcilers ARE checked, through internal fields that can change in any release, and an unreadable one counts as busy rather than idle; see the reconcilers block above. THIS IS STILL A HEURISTIC: assert what you actually need rather than trusting it.");
	}

	/** What one fence came back with: how long it waited, and what it saw while there. */
	private record Fenced(long millis, Reconcilers.State reconcilers, DialogWatch.Seen opened, JsonArray dialogs) {
	}

	/** The shells open when the wait began, taken by the first fence; empty when that fence ran late. */
	private static final class Baseline {
		Set<Shell> shells;
		Set<Long> nativeDialogs;
	}

	/**
	 * Posts a runnable to the Display and waits for it.
	 * <p>
	 * When it runs, everything queued before it has already run, which is the only
	 * way to drain the queue from outside the UI thread. How long it took is also
	 * the measurement: a fence that waits is a UI thread that was busy.
	 *
	 * @return the milliseconds it took, or -1 when it did not run in time
	 */
	private static Fenced fence(Display display, long budgetMillis, Baseline baseline) {
		if (budgetMillis <= 0) {
			return new Fenced(-1, null, null, null);
		}
		CompletableFuture<Fenced> ran = new CompletableFuture<>();
		long posted = Deadline.now();
		Runnable probe = () -> {
			long waited = Deadline.millisSince(posted);
			Reconcilers.State state;
			try {
				state = Reconcilers.inspect();
			} catch (RuntimeException | LinkageError e) {
				// the reconciler probe reaches internals by name; losing it costs the
				// third signal and must not cost the fence
				state = null;
			}
			DialogWatch.Seen opened = null;
			JsonArray dialogs = null;
			try {
				opened = DialogWatch.newDialog(display, baseline.shells, baseline.nativeDialogs);
				dialogs = modalDialogs(display);
			} catch (RuntimeException | LinkageError e) {
				// a shell disposed mid-probe costs the dialog check, never the fence
			}
			ran.complete(new Fenced(waited, state, opened, dialogs));
		};
		display.asyncExec(() -> {
			try {
				takeBaseline(display, baseline, Deadline.millisSince(posted));
			} catch (RuntimeException | LinkageError e) {
				// costs the dialog check, never the fence
			}
			// keys and clicks still queued there are work the UI has yet to do
			if (!HeadlessInput.afterPostedInput(display, probe)) {
				probe.run();
			}
		});
		try {
			return ran.get(budgetMillis, TimeUnit.MILLISECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return new Fenced(-1, null, null, null);
		} catch (Exception e) {
			return new Fenced(-1, null, null, null);
		}
	}

	private static void takeBaseline(Display display, Baseline baseline, long waited) {
		if (baseline.shells != null) {
			return;
		}
		// a late fence may run inside the nested loop of a dialog the busy work opened, which must not become the baseline
		boolean prompt = waited <= FENCE_BUDGET_MILLIS;
		baseline.nativeDialogs = prompt ? NativeDialogs.handles(display) : Set.of();
		baseline.shells = prompt ? Set.of(display.getShells()) : Set.of();
	}

	/** The titles of every open modal dialog, which can hold a job that started before the wait. */
	private static JsonArray modalDialogs(Display display) {
		JsonArray titles = new JsonArray();
		for (Shell shell : display.getShells()) {
			if (!shell.isDisposed() && shell.isVisible() && Shells.isModal(shell) && !Shells.isWorkbench(shell)
					&& !(shell.getData() instanceof org.eclipse.jface.dialogs.ProgressMonitorDialog)) {
				titles.add(shell.getText());
			}
		}
		for (NativeDialogs.Dialog dialog : NativeDialogs.list(display)) {
			titles.add(dialog.title());
		}
		return titles;
	}

	/** What the job manager is doing, with a busy flag the caller removes before reporting. */
	private static JsonObject jobSnapshot() {
		JsonArray running = new JsonArray();
		boolean busy = false;
		for (Job job : Job.getJobManager().find(null)) {
			int state = job.getState();
			if (state == Job.NONE || job.isSystem()) {
				continue;
			}
			// a sleeping job is scheduled for later and counts as busy: it is exactly
			// the decoration-after-the-build case that a pixel comparison misses
			busy = true;
			if (running.size() < 20) {
				running.add(new JsonObject().put("name", job.getName())
						.put("state", state == Job.RUNNING ? "running" : state == Job.WAITING ? "waiting" : "sleeping"));
			}
		}
		return new JsonObject().put("busy", Boolean.valueOf(busy)).put("nonSystemJobs", running);
	}

	private static void sleep(long requested, Deadline deadline) {
		long millis = Math.min(requested, deadline.leftMillis());
		long start = Deadline.now();
		// the headless display clock only moves while the display pauses; the rest of the round still waits in real
		// time, since jobs do and a display clock running ahead of them would put minutes of nothing into a recording
		if (HeadlessInput.applies()) {
			long left = deadline.leftMillis();
			HeadlessInput.pauseFromWorker(Math.min(millis, HeadlessInput.longestPauseMillis(left)), left);
		}
		try {
			Thread.sleep(Math.max(0, millis - Deadline.millisSince(start)));
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
