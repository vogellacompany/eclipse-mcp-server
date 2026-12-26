package com.vogella.eclipse.mcp.basic.internal;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.runtime.jobs.IJobChangeEvent;
import org.eclipse.core.runtime.jobs.IJobChangeListener;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.core.runtime.jobs.JobChangeAdapter;

/**
 * Wakes a polling wait as soon as any job ends, rather than after a fixed sleep, so a wait for the
 * job manager to settle answers when it does.
 * <p>
 * An end between a check and {@link #await} leaves its permit, so that wait returns at once and the
 * caller checks again; nothing is missed.
 */
final class JobEnds implements AutoCloseable {

	private final Semaphore ended = new Semaphore(0);

	private final IJobChangeListener listener = new JobChangeAdapter() {
		@Override
		public void done(IJobChangeEvent event) {
			ended.release();
		}
	};

	JobEnds() {
		Job.getJobManager().addJobChangeListener(listener);
	}

	/** Waits until a job ends or {@code maxMillis} pass, whichever is first. */
	void await(long maxMillis) throws InterruptedException {
		if (ended.tryAcquire(Math.max(0, maxMillis), TimeUnit.MILLISECONDS)) {
			ended.drainPermits();
		}
	}

	@Override
	public void close() {
		Job.getJobManager().removeJobChangeListener(listener);
	}
}
