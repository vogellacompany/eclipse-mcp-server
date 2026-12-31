package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import org.eclipse.core.runtime.ILogListener;
import org.eclipse.core.runtime.Platform;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.UiDispatch;
import com.vogella.eclipse.mcp.core.json.JsonObject;
import com.vogella.eclipse.mcp.ui.internal.UiThread;

/**
 * How work handed to the UI thread reports what went wrong with it.
 * <p>
 * The distinction that matters is between an answer that never arrived and one
 * that failed: a tool call which waits out its whole timeout tells the caller
 * the IDE is frozen, and that is the wrong thing to say about work that threw
 * on the first line. These tests drive the capture directly, because the run
 * has no workbench to queue anything on.
 */
class UiThreadTest {

	@Test
	void anAnswerCompletesTheFuture() {
		JsonObject answer = new JsonObject().put("ok", Boolean.TRUE);
		UiThread.Request<JsonObject> pending = new UiThread.Request<>(() -> answer);

		pending.run();

		assertTrue(pending.isDone());
		assertSame(answer, pending.getNow(null));
	}

	@Test
	void anExceptionIsReportedRatherThanSwallowed() {
		IllegalStateException thrown = new IllegalStateException("the part was disposed");
		UiThread.Request<JsonObject> pending = new UiThread.Request<>(() -> {
			throw thrown;
		});

		pending.run();

		assertTrue(pending.isCompletedExceptionally());
		assertSame(thrown, assertThrows(ExecutionException.class, pending::get).getCause());
	}

	@Test
	void anErrorIsReportedTooAndDoesNotLeaveTheCallWaiting() {
		// SWT reports an exhausted handle table as SWTError, which is an Error and not
		// a RuntimeException. Catching only the latter left this future uncompleted,
		// so the caller waited out its timeout and then blamed a frozen UI for it
		Error thrown = new Error("no more handles");
		UiThread.Request<JsonObject> pending = new UiThread.Request<>(() -> {
			throw thrown;
		});

		pending.run();

		assertTrue(pending.isCompletedExceptionally(), "an Error has to complete the future, not escape it");
		assertSame(thrown, assertThrows(ExecutionException.class, pending::get).getCause());
	}

	@Test
	void workWhoseWaitGaveUpIsNotRunLater() {
		// three eclipse_close_editor calls once answered with a timeout and then
		// closed the editors minutes later, when the UI thread got round to the
		// queued runnables; the wait cancels the future, and that has to be enough
		boolean[] ran = { false };
		UiThread.Request<JsonObject> pending = new UiThread.Request<>(() -> {
			ran[0] = true;
			return new JsonObject();
		});

		assertThrows(TimeoutException.class, () -> pending.await(1));
		pending.run();

		assertFalse(ran[0], "withdrawn work must not run");
	}

	@Test
	void workThatHasStartedIsReportedAsRunningAndNotAsWithdrawn() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);
		UiThread.Request<JsonObject> pending = new UiThread.Request<>(() -> {
			started.countDown();
			finish.await();
			return new JsonObject();
		});
		Thread ui = Thread.ofVirtual().start(pending);
		started.await();

		assertThrows(UiDispatch.StillRunning.class, () -> pending.await(1));
		assertFalse(pending.withdraw());

		finish.countDown();
		ui.join();
		assertTrue(pending.isDone() && !pending.isCancelled(), "the work goes on to its end");
		assertTrue(UiThread.STILL_RUNNING.contains("do not repeat"));
	}

	@Test
	void aFailureAfterTheAnswerIsLogged() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);
		IllegalStateException thrown = new IllegalStateException("failed late");
		UiThread.Request<JsonObject> pending = new UiThread.Request<>(() -> {
			started.countDown();
			finish.await();
			throw thrown;
		});
		List<Throwable> logged = new CopyOnWriteArrayList<>();
		ILogListener listener = (status, plugin) -> logged.add(status.getException());
		Platform.addLogListener(listener);
		try {
			Thread ui = Thread.ofVirtual().start(pending);
			started.await();
			assertThrows(UiDispatch.StillRunning.class, () -> pending.await(1));
			finish.countDown();
			ui.join();
		} finally {
			Platform.removeLogListener(listener);
		}
		assertTrue(logged.contains(thrown), "the failure has nobody else to go to, logged " + logged);
	}

	@Test
	void theTimeoutAnswerSaysTheWorkWasWithdrawn() {
		String answer = UiThread.TIMED_OUT.formatted(Long.valueOf(15));

		assertTrue(answer.contains("will not run later"), "got " + answer);
	}

	@Test
	void aCapturedFailureIsDescribedByItsCause() {
		String described = UiThread.failure(new ExecutionException(new Error("no more handles")));

		assertTrue(described.contains("no more handles"), "got " + described);
		assertFalse(described.contains("did not process"), "a failure must not read as a timeout, got " + described);
	}

	@Test
	void anInterruptIsNamedAsOneAndRestoresTheFlag() {
		try {
			String described = UiThread.failure(new InterruptedException());

			assertEquals("The request was interrupted.", described);
			assertTrue(Thread.currentThread().isInterrupted(), "the interrupt has to be handed back on");
		} finally {
			// this test is the one that sets it, so it is the one that clears it again
			Thread.interrupted();
		}
	}
}
