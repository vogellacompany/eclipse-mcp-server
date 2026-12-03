package com.vogella.eclipse.mcp.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.eclipse.core.runtime.ILog;

import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Names the dialogs that hold a launch up. The UI bundle provides the {@link Probe}; without one nothing is found.
 */
public final class LaunchDialogs {

	/** An open dialog; {@code key} identifies it across probes, {@code details} are its rows and messages. */
	public record Dialog(Object key, String title, boolean modal, List<String> buttons, List<String> details,
			int detailsTotal) {

		JsonObject describe() {
			JsonArray labels = new JsonArray();
			buttons.forEach(labels::add);
			JsonArray lines = new JsonArray();
			details.forEach(lines::add);
			return new JsonObject().put("title", title).put("modal", Boolean.valueOf(modal)) //$NON-NLS-1$ //$NON-NLS-2$
					.put("buttons", labels).put("details", lines) //$NON-NLS-1$ //$NON-NLS-2$
					.put("detailsTotal", Integer.valueOf(detailsTotal)) //$NON-NLS-1$
					.put("detailsTruncated", Boolean.valueOf(detailsTotal > details.size())); //$NON-NLS-1$
		}
	}

	/** Reads the open dialogs, never blocking on a busy UI for long. */
	public interface Probe {
		/** The visible dialogs with at most {@code maxDetails} detail lines each, or {@code null} when the UI did not answer. */
		List<Dialog> dialogs(int maxDetails);
	}

	private static volatile Probe probe;

	private LaunchDialogs() {
	}

	/** Registers the probe and answers the one it replaces. */
	public static synchronized Probe set(Probe replacement) {
		Probe previous = probe;
		probe = replacement;
		return previous;
	}

	/** Removes the probe, unless another one has replaced it since. */
	public static synchronized void unset(Probe registered) {
		if (probe == registered) {
			probe = null;
		}
	}

	/** Records the dialogs already open; call it before starting the launch. */
	public static Watch watch() {
		Probe current = probe;
		List<Dialog> open = read(current, 0);
		Set<Object> baseline = null;
		if (open != null) {
			baseline = new HashSet<>();
			for (Dialog dialog : open) {
				baseline.add(dialog.key());
			}
		}
		return new Watch(current, baseline);
	}

	/** The modal dialogs open right now. */
	public static List<Dialog> modal(int maxDetails) {
		List<Dialog> open = read(probe, maxDetails);
		return open == null ? List.of() : open.stream().filter(Dialog::modal).toList();
	}

	private static List<Dialog> read(Probe from, int maxDetails) {
		if (from == null) {
			return null;
		}
		try {
			return from.dialogs(maxDetails);
		} catch (RuntimeException | LinkageError e) {
			// a failing probe must not fail the launch it only comments on
			ILog.of(LaunchDialogs.class).warn("Could not read the open dialogs.", e); //$NON-NLS-1$
			return null;
		}
	}

	/** The dialogs that opened since {@link LaunchDialogs#watch()}. */
	public static final class Watch {

		private static final long CONFIRM_MILLIS = 300;

		private final Probe from;

		private final Set<Object> baseline;

		private Set<Object> seen = Set.of();

		private Watch(Probe from, Set<Object> baseline) {
			this.from = from;
			this.baseline = baseline;
		}

		/** Whether there is a UI to look at. */
		public boolean active() {
			return from != null && baseline != null;
		}

		/** The new dialogs that were already there on the previous call, so a flash of a window does not count. */
		public synchronized List<Dialog> poll(int maxDetails) {
			if (!active()) {
				return List.of();
			}
			List<Dialog> open = read(from, maxDetails);
			if (open == null) {
				return List.of();
			}
			Set<Object> now = new HashSet<>();
			List<Dialog> confirmed = new ArrayList<>();
			for (Dialog dialog : open) {
				if (!baseline.contains(dialog.key())) {
					now.add(dialog.key());
					if (seen.contains(dialog.key())) {
						confirmed.add(dialog);
					}
				}
			}
			seen = now;
			return confirmed;
		}

		/** Like {@link #poll}, taking both looks now. */
		public synchronized List<Dialog> confirm(int maxDetails) {
			poll(0);
			if (seen.isEmpty()) {
				return List.of();
			}
			try {
				Thread.sleep(CONFIRM_MILLIS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return List.of();
			}
			return poll(maxDetails);
		}
	}

	/** The dialogs as JSON. */
	public static JsonArray describe(List<Dialog> dialogs) {
		JsonArray json = new JsonArray();
		dialogs.forEach(dialog -> json.add(dialog.describe()));
		return json;
	}

	/** One sentence naming the dialogs and how to get past them. */
	public static String blockedBy(List<Dialog> dialogs) {
		String titles = String.join(", ", dialogs.stream().map(dialog -> "'" + dialog.title() + "'").toList()); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
		return "The launch is blocked by the %sdialog%s %s. See 'dialogs' for the content; answer with eclipse_dismiss_dialog, or close to cancel." //$NON-NLS-1$
				.formatted(dialogs.stream().allMatch(Dialog::modal) ? "modal " : "", dialogs.size() > 1 ? "s" : "", titles); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$
	}
}
