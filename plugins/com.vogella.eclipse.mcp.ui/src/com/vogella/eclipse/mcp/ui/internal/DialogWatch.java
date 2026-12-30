package com.vogella.eclipse.mcp.ui.internal;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.eclipse.swt.SWTException;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;

import com.vogella.eclipse.mcp.core.Deadline;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Notices a dialog that work on the UI thread opened and is still running inside.
 * <p>
 * A modal dialog runs a nested event loop, so a probe posted to the Display runs
 * while the work has not returned; work that is merely busy leaves the probe queued.
 */
public final class DialogWatch {

	/** A dialog seen open; {@code key} tells the same dialog on two probes from two dialogs. */
	public record Seen(Object key, String title, boolean nativeDialog) {

		/** Adds the dialog to an answer. */
		JsonObject addTo(JsonObject answer) {
			return answer.put("dialogOpen", Boolean.TRUE).put("dialog", title)
					.put("nativeDialog", Boolean.valueOf(nativeDialog));
		}

		/** The sentence that says how a client reads and answers it. */
		String howToAnswer() {
			return nativeDialog
					? "eclipse_list_ui_targets reports its buttons under nativeDialogs, and eclipse_dismiss_dialog answers it."
					: "Read it with eclipse_get_widget_tree and shellTitle, and answer it with eclipse_dismiss_dialog.";
		}
	}

	private static final long PROBE_MILLIS = 100;

	private volatile Display display;
	private volatile Set<Shell> before;
	private volatile Set<Long> nativeBefore;

	/** Records the dialogs already open; call it on the UI thread right before the work that may open one. */
	public void mark(Display on) {
		nativeBefore = NativeDialogs.handles(on);
		before = Set.of(on.getShells());
		display = on;
	}

	/**
	 * Waits for {@code pending} until the deadline and answers a new dialog once it has been seen
	 * on two probes in a row, or {@code null} when the work finished or the deadline passed first.
	 * It probes only once {@link #mark} has run, so the baseline always predates a probe.
	 */
	public Seen await(CompletableFuture<?> pending, Deadline deadline) throws InterruptedException {
		CompletableFuture<Seen> probe = null;
		Object candidate = null;
		while (!pending.isDone()) {
			long left = deadline.leftMillis();
			if (left <= 0) {
				return null;
			}
			try {
				pending.get(Math.min(left, PROBE_MILLIS), TimeUnit.MILLISECONDS);
				return null;
			} catch (ExecutionException e) {
				return null;
			} catch (TimeoutException e) {
				// still running, look for a dialog
			}
			Display on = display;
			if (on != null && !on.isDisposed() && (probe == null || probe.isDone())) {
				Seen found = probe == null ? null : probe.getNow(null);
				if (found != null && found.key().equals(candidate)) {
					return found;
				}
				candidate = found == null ? null : found.key();
				CompletableFuture<Seen> next = probe(on);
				if (next == null) {
					return null;
				}
				probe = next;
			}
		}
		return null;
	}

	/**
	 * Looks for a new dialog for up to {@code millis} after the work returned, for one it left to open later,
	 * as a job that asks the user does. Like {@link #await} it answers one seen on two probes in a row, and
	 * {@code null} when none showed.
	 */
	public Seen lateDialog(long millis) throws InterruptedException {
		Display on = display;
		Deadline deadline = Deadline.inMillis(millis);
		Object candidate = null;
		boolean confirming = false;
		while (on != null && !on.isDisposed()) {
			CompletableFuture<Seen> next = probe(on);
			if (next == null) {
				return null;
			}
			Seen found;
			try {
				found = next.get(Math.max(PROBE_MILLIS, deadline.leftMillis()), TimeUnit.MILLISECONDS);
			} catch (ExecutionException | TimeoutException e) {
				return null;
			}
			if (found != null && found.key().equals(candidate)) {
				return found;
			}
			if (deadline.passed()) {
				if (found == null || confirming) {
					return null;
				}
				// a dialog first seen by the last probe still gets its second one
				confirming = true;
			}
			candidate = found == null ? null : found.key();
			Thread.sleep(PROBE_MILLIS);
		}
		return null;
	}

	/** Asks the UI thread for a new dialog, or answers {@code null} when the display is gone. */
	private CompletableFuture<Seen> probe(Display on) {
		CompletableFuture<Seen> probe = new CompletableFuture<>();
		try {
			on.asyncExec(() -> {
				// a shell disposed mid-probe must not stall the watch or fail a delivered action
				try {
					probe.complete(newDialog(on));
				} catch (Throwable e) {
					probe.complete(null);
				}
			});
		} catch (SWTException e) {
			return null;
		}
		return probe;
	}

	private Seen newDialog(Display on) {
		return newDialog(on, before, nativeBefore);
	}

	/** A dialog open on the UI thread now that is not among the baseline, or {@code null}. */
	static Seen newDialog(Display on, Set<Shell> before, Set<Long> nativeBefore) {
		Shell shell = Shells.newDialog(on, before);
		if (shell != null) {
			return new Seen(shell, shell.getText(), false);
		}
		return NativeDialogs.listNew(on, nativeBefore).stream().findFirst()
				.map(dialog -> new Seen(Long.valueOf(dialog.handle()), dialog.title(), true)).orElse(null);
	}
}
