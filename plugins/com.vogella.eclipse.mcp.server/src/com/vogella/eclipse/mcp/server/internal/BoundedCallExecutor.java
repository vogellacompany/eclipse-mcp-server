package com.vogella.eclipse.mcp.server.internal;

import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Runs tool calls on daemon threads, at most {@link #limit} at once; a call beyond that is rejected.
 * <p>
 * A slot is taken before the call is handed over and freed only when its thread is done, so a call
 * that outlived its timeout keeps counting, and a thread between two calls does not make a call fail.
 */
public final class BoundedCallExecutor extends AbstractExecutorService {

	private final ExecutorService threads = Executors.newCachedThreadPool(runnable -> {
		Thread thread = new Thread(runnable, "MCP tool call"); //$NON-NLS-1$
		thread.setDaemon(true);
		return thread;
	});

	private final int limit;

	private final Semaphore slots;

	public BoundedCallExecutor(int limit) {
		this.limit = Math.max(1, limit);
		this.slots = new Semaphore(this.limit);
	}

	/** How many calls may run at once. */
	public int limit() {
		return limit;
	}

	/** How many calls hold a slot now, abandoned ones included. */
	public int running() {
		return limit - slots.availablePermits();
	}

	@Override
	public void execute(Runnable command) {
		if (!slots.tryAcquire()) {
			throw new RejectedExecutionException("All %d slots for tool calls are taken".formatted(Integer.valueOf(limit))); //$NON-NLS-1$
		}
		try {
			threads.execute(() -> {
				try {
					command.run();
				} finally {
					slots.release();
				}
			});
		} catch (RuntimeException | Error e) {
			// a thread that could not be started, for whatever reason, must not shrink the bound
			slots.release();
			throw e;
		}
	}

	@Override
	public void shutdown() {
		threads.shutdown();
	}

	@Override
	public List<Runnable> shutdownNow() {
		return threads.shutdownNow();
	}

	@Override
	public boolean isShutdown() {
		return threads.isShutdown();
	}

	@Override
	public boolean isTerminated() {
		return threads.isTerminated();
	}

	@Override
	public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
		return threads.awaitTermination(timeout, unit);
	}
}
