package com.vogella.eclipse.mcp.server.internal;

import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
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

	/** The one call running beside the slots, or null; it gives its place back when it outlives its timeout. */
	private Object besideToken;

	private Future<?> beside;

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

	/**
	 * Runs a call on a thread of its own beside the slots, for the calls that free stuck ones, at most one at a time;
	 * null while another runs or after shutdown. A cancelled call gives its place back although its thread may keep
	 * running, so each retry after a timeout may leave one more thread behind.
	 */
	public synchronized <T> Future<T> submitBeside(Callable<T> call) {
		if (beside != null || isShutdown()) {
			return null;
		}
		Object token = new Object();
		// freed before the result is published, so a caller retrying at once is not refused
		FutureTask<T> task = new FutureTask<>(() -> {
			try {
				return call.call();
			} finally {
				freeBeside(token);
			}
		}) {
			@Override
			protected void done() {
				freeBeside(token);
			}
		};
		Thread thread = new Thread(task, "MCP recovery call"); //$NON-NLS-1$
		thread.setDaemon(true);
		besideToken = token;
		beside = task;
		try {
			thread.start();
		} catch (RuntimeException | Error e) {
			freeBeside(token);
			throw e;
		}
		return task;
	}

	private synchronized void freeBeside(Object token) {
		if (besideToken == token) {
			besideToken = null;
			beside = null;
		}
	}

	@Override
	public void shutdown() {
		threads.shutdown();
	}

	@Override
	public List<Runnable> shutdownNow() {
		Future<?> running;
		synchronized (this) {
			running = beside;
		}
		if (running != null) {
			running.cancel(true);
		}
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
