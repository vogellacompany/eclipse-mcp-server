package com.vogella.eclipse.mcp.core;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** The monotonic run time of an operation, running from creation until the first {@link #stop}. */
public final class Stopwatch {

	private final long start = System.nanoTime();

	/** Nanoseconds from start to stop, or -1 while running. */
	private final AtomicLong stopped = new AtomicLong(-1);

	/** Ends the measurement; later calls keep the first end. */
	public void stop() {
		stopped.compareAndSet(-1, Math.max(0, System.nanoTime() - start));
	}

	/** Milliseconds from start to stop, or until now while running. */
	public long millis() {
		long nanos = stopped.get();
		return TimeUnit.NANOSECONDS.toMillis(nanos < 0 ? System.nanoTime() - start : nanos);
	}
}
