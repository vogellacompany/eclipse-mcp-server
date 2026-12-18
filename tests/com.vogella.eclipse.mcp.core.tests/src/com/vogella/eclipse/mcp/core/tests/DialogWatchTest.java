package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.eclipse.swt.SWT;
import org.eclipse.swt.SWTError;
import org.eclipse.swt.SWTException;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.Deadline;
import com.vogella.eclipse.mcp.core.json.Json;
import com.vogella.eclipse.mcp.core.json.JsonObject;
import com.vogella.eclipse.mcp.ui.internal.DialogWatch;
import com.vogella.eclipse.mcp.ui.internal.PressWidgetTool;
import com.vogella.eclipse.mcp.ui.internal.UiThread;

/**
 * Seeing a dialog that work on the UI thread opened and is still inside, on real shells.
 */
class DialogWatchTest {

	// a private Display, disposed again, so no other test sees this thread as the UI thread
	private Display display;

	@BeforeEach
	void open() {
		try {
			display = new Display();
		} catch (SWTError | SWTException | LinkageError e) {
			assumeTrue(false, "no display: " + e.getMessage());
		}
	}

	@AfterEach
	void close() {
		if (display != null) {
			display.dispose();
		}
	}

	@Test
	void aModalDialogIsSeenWhileTheWorkThatOpenedItIsStillRunning() throws Exception {
		Shell parent = new Shell(display);
		DialogWatch watch = new DialogWatch();
		CompletableFuture<Void> work = new CompletableFuture<>();
		CompletableFuture<DialogWatch.Seen> seen = new CompletableFuture<>();
		display.asyncExec(() -> {
			watch.mark(display);
			Shell dialog = new Shell(parent, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
			dialog.setText("Held");
			dialog.open();
			// the nested loop a modal dialog runs
			while (!seen.isDone()) {
				if (!display.readAndDispatch()) {
					display.sleep();
				}
			}
			dialog.dispose();
			work.complete(null);
		});
		Thread waiter = new Thread(() -> {
			try {
				seen.complete(watch.await(work, Deadline.inMillis(10_000)));
			} catch (Throwable e) {
				seen.completeExceptionally(e);
			}
			display.wake();
		});
		waiter.start();
		long end = System.currentTimeMillis() + 15_000;
		while (!work.isDone() && System.currentTimeMillis() < end) {
			if (!display.readAndDispatch()) {
				display.sleep();
			}
		}
		DialogWatch.Seen dialog = seen.get(1, TimeUnit.SECONDS);
		assertNotNull(dialog, "the dialog was not seen while the work was inside it");
		assertEquals("Held", dialog.title());
		assertFalse(dialog.nativeDialog());
	}

	@Test
	void aDialogOpenedShortlyAfterTheWorkReturnedIsSeenLate() throws Exception {
		Shell parent = new Shell(display);
		DialogWatch watch = new DialogWatch();
		watch.mark(display);
		// what a job does once the handler returned: ask the user a moment later
		display.timerExec(200, () -> {
			Shell dialog = new Shell(parent, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
			dialog.setText("Organize Imports");
			dialog.open();
		});
		CompletableFuture<DialogWatch.Seen> seen = new CompletableFuture<>();
		Thread waiter = new Thread(() -> {
			try {
				seen.complete(watch.lateDialog(2_000));
			} catch (Throwable e) {
				seen.completeExceptionally(e);
			}
			display.wake();
		});
		waiter.start();
		long end = System.currentTimeMillis() + 10_000;
		while (!seen.isDone() && System.currentTimeMillis() < end) {
			if (!display.readAndDispatch()) {
				display.sleep();
			}
		}
		DialogWatch.Seen dialog = seen.get(1, TimeUnit.SECONDS);
		assertNotNull(dialog, "the late dialog was not seen");
		assertEquals("Organize Imports", dialog.title());
	}

	@Test
	@SuppressWarnings("unchecked")
	void aRowPressWhoseDefaultSelectionOpensADialogAnswersDialogOpen() throws Exception {
		Shell parent = new Shell(display);
		Tree tree = new Tree(parent, SWT.SINGLE);
		TreeItem row = new TreeItem(tree, SWT.NONE);
		row.setText("branch");
		parent.open();
		CompletableFuture<UiThread.TimedOutcome> answered = new CompletableFuture<>();
		tree.addListener(SWT.DefaultSelection, e -> {
			Shell dialog = new Shell(parent, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
			dialog.setText("Held");
			dialog.open();
			while (!answered.isDone()) {
				if (!display.readAndDispatch()) {
					display.sleep();
				}
			}
			dialog.dispose();
		});
		DialogWatch watch = new DialogWatch();
		CompletableFuture<JsonObject> press = new CompletableFuture<>();
		display.asyncExec(() -> UiThread.completeFrom(press, () -> {
			watch.mark(display);
			return PressWidgetTool.pressRow(row, "r0", null, true);
		}));
		new Thread(() -> {
			try {
				answered.complete(UiThread.awaitTimed(press, 10, watch, dialog -> PressWidgetTool.dialogOpen("r0", dialog)));
			} catch (Throwable e) {
				answered.completeExceptionally(e);
			}
			display.wake();
		}).start();
		long end = System.currentTimeMillis() + 15_000;
		while (!press.isDone() && System.currentTimeMillis() < end) {
			if (!display.readAndDispatch()) {
				display.sleep();
			}
		}

		UiThread.TimedOutcome outcome = answered.get(1, TimeUnit.SECONDS);
		assertFalse(outcome.timedOut());
		Map<String, Object> answer = (Map<String, Object>) Json.parse(outcome.value().toString());
		assertEquals(Boolean.TRUE, answer.get("dialogOpen"));
		assertEquals("Held", answer.get("dialog"));
	}

	@Test
	void anUnmarkedWatchWaitsOutTheDeadlineWithoutProbing() throws Exception {
		assertNull(new DialogWatch().await(new CompletableFuture<Void>(), Deadline.inMillis(300)));
	}

	@Test
	void workThatFailedOpensNoDialog() throws Exception {
		assertNull(new DialogWatch().await(CompletableFuture.failedFuture(new IllegalStateException()),
				Deadline.inMillis(1_000)));
	}

	@Test
	void workThatFinishedOpensNoDialog() throws Exception {
		assertNull(new DialogWatch().await(CompletableFuture.completedFuture(null), Deadline.inMillis(1_000)));
	}
}
