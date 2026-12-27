package com.vogella.eclipse.mcp.ui.internal;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.eclipse.swt.SWTException;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;

/**
 * The Display of an application that shows a dialog, such as a login, before its workbench exists.
 */
public final class EarlyDisplay {

	private static final long PROBE_MILLIS = 1_000;

	/** Where the 3.x workbench keeps its splash screen, which is no dialog to work with. */
	private static final String SPLASH_SHELL = "org.eclipse.ui.workbench.splashShell";

	private EarlyDisplay() {
	}

	/** A Display that dispatches events and shows a shell, or null; never creates one. */
	public static Display find() {
		for (Thread thread : threads()) {
			Display display = thread == null ? null : Display.findDisplay(thread);
			if (display != null && showsShell(display)) {
				return display;
			}
		}
		return null;
	}

	private static Thread[] threads() {
		ThreadGroup root = Thread.currentThread().getThreadGroup();
		while (root.getParent() != null) {
			root = root.getParent();
		}
		Thread[] threads = new Thread[root.activeCount() + 32];
		root.enumerate(threads);
		return threads;
	}

	/** Asked on the UI thread, so a Display whose thread is busy starting the application counts as not ready. */
	private static boolean showsShell(Display display) {
		if (display == Display.getCurrent()) {
			return hasVisibleShell(display);
		}
		CompletableFuture<Boolean> shows = new CompletableFuture<>();
		try {
			display.asyncExec(() -> {
				try {
					shows.complete(Boolean.valueOf(!shows.isDone() && hasVisibleShell(display)));
				} catch (RuntimeException e) {
					shows.complete(Boolean.FALSE);
				}
			});
			return shows.get(PROBE_MILLIS, TimeUnit.MILLISECONDS).booleanValue();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		} catch (SWTException | ExecutionException | TimeoutException e) {
			shows.cancel(false);
			return false;
		}
	}

	private static boolean hasVisibleShell(Display display) {
		Object splash = display.getData(SPLASH_SHELL);
		for (Shell shell : display.getShells()) {
			if (shell != splash && !shell.isDisposed() && shell.isVisible()) {
				return true;
			}
		}
		return false;
	}
}
