package com.vogella.eclipse.mcp.debug.internal;

import java.util.Map;
import java.util.WeakHashMap;

import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.model.IFlushableStreamMonitor;
import org.eclipse.debug.core.model.IProcess;
import org.eclipse.debug.core.model.IStreamMonitor;
import org.eclipse.debug.core.model.IStreamsProxy;

/**
 * What the processes of launches printed, collected by a listener of its own, because the Console view empties the
 * platform's buffer and turns it off as soon as it shows a process.
 */
final class LaunchOutput {

	/** Kept per stream; older lines are dropped beyond it. */
	private static final int MAX_CHARS = 2_000_000;

	private static final Map<IProcess, LaunchOutput> PROCESSES = new WeakHashMap<>();

	private final Collected out;

	private final Collected err;

	private LaunchOutput(IStreamsProxy streams) {
		out = new Collected(streams.getOutputStreamMonitor());
		err = new Collected(streams.getErrorStreamMonitor());
	}

	/** Starts collecting for every process of the launch that is not collected yet. */
	static void capture(ILaunch launch) {
		for (IProcess process : launch.getProcesses()) {
			of(process);
		}
	}

	/** The output of the process, or {@code null} when it has no streams. */
	static LaunchOutput of(IProcess process) {
		synchronized (PROCESSES) {
			LaunchOutput known = PROCESSES.get(process);
			if (known == null) {
				IStreamsProxy streams = process.getStreamsProxy();
				if (streams == null) {
					return null;
				}
				known = new LaunchOutput(streams);
				PROCESSES.put(process, known);
			}
			return known;
		}
	}

	String stdout() {
		return out.text();
	}

	String stderr() {
		return err.text();
	}

	/** Whether output from before the collecting started, or beyond the cap, is missing. */
	boolean incomplete() {
		return out.incomplete || err.incomplete;
	}

	/** Everything the launch's processes printed so far, both streams. */
	static String contents(ILaunch launch) {
		StringBuilder text = new StringBuilder();
		if (launch != null) {
			for (IProcess process : launch.getProcesses()) {
				LaunchOutput output = of(process);
				if (output != null) {
					text.append(output.stdout()).append('\n').append(output.stderr()).append('\n');
				}
			}
		}
		return text.toString();
	}

	private static final class Collected {

		private final StringBuilder text = new StringBuilder();

		private volatile boolean incomplete;

		Collected(IStreamMonitor monitor) {
			if (monitor == null) {
				return;
			}
			// the platform's monitor delivers under its own lock, so nothing is lost or doubled between the two calls
			synchronized (monitor) {
				append(monitor.getContents());
				incomplete |= monitor instanceof IFlushableStreamMonitor flushable && !flushable.isBuffered();
				monitor.addListener((appended, source) -> append(appended));
			}
		}

		private void append(String appended) {
			if (appended == null) {
				return;
			}
			synchronized (text) {
				text.append(appended);
				if (text.length() > MAX_CHARS) {
					int cut = text.length() - MAX_CHARS * 3 / 4;
					int line = text.indexOf("\n", cut);
					text.delete(0, line < 0 ? cut : line + 1);
					incomplete = true;
				}
			}
		}

		String text() {
			synchronized (text) {
				return text.toString();
			}
		}
	}
}
