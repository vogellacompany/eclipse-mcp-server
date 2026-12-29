package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.ui.internal.HeadlessInput;

class HeadlessInputTest {

	@Test
	void anSwtWithoutTheHeadlessBackendAnswersWhyRatherThanThrowing() {
		assertFalse(HeadlessInput.applies());
		String failure = HeadlessInput.mouseMove(10, 10);
		assertTrue(failure != null && failure.contains("RecordingInput.mouseMove"), failure);
	}

	@Test
	void withoutTheHeadlessBackendNothingIsQueuedBehindPostedInput() {
		AtomicBoolean ran = new AtomicBoolean();
		assertFalse(HeadlessInput.afterPostedInput(null, () -> ran.set(true)));
		assertFalse(ran.get());
	}

	@Test
	void aPauseHeldByADialogEndsTheWaitAndTheNextOneRunsInsideTheDialog() throws Exception {
		EventLoop ui = new EventLoop();
		CountDownLatch closed = new CountDownLatch(1);
		try {
			long start = System.nanoTime();
			String held = HeadlessInput.await(ui, () -> {
				// what a modal dialog opened by a dispatched event does
				ui.pumpUntil(closed);
				return null;
			}, 200);
			assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 5_000);
			assertTrue(held != null && held.contains("did not return"), held);
			assertNull(HeadlessInput.await(ui, () -> null, 5_000));
		} finally {
			closed.countDown();
			ui.stop();
		}
	}

	@Test
	void aPauseTheUiThreadNeverStartedIsWithdrawn() {
		List<Runnable> queued = new ArrayList<>();
		AtomicBoolean ran = new AtomicBoolean();
		String failure = HeadlessInput.await(queued::add, () -> {
			ran.set(true);
			return null;
		}, 50);
		queued.forEach(Runnable::run);
		assertTrue(failure != null && failure.contains("did not start"), failure);
		assertFalse(ran.get());
	}

	/** A UI thread without a display: one thread running a queue, which can be pumped again from inside. */
	private static final class EventLoop implements Consumer<Runnable> {
		private final BlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
		private final CountDownLatch stopped = new CountDownLatch(1);

		EventLoop() {
			Thread thread = new Thread(() -> pumpUntil(stopped), "test event loop");
			thread.setDaemon(true);
			thread.start();
		}

		@Override
		public void accept(Runnable work) {
			queue.add(work);
		}

		void pumpUntil(CountDownLatch end) {
			try {
				while (end.getCount() > 0) {
					Runnable next = queue.poll(20, TimeUnit.MILLISECONDS);
					if (next != null) {
						next.run();
					}
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}

		void stop() {
			stopped.countDown();
		}
	}
}
