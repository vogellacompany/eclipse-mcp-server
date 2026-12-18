package com.vogella.eclipse.mcp.core;

import java.util.concurrent.TimeUnit;

/**
 * A point in time measured with {@link System#nanoTime}, for waits and elapsed times that must not move when the wall
 * clock is set or the machine wakes from sleep.
 */
public final class Deadline {

	/** About 73 years: far enough for any wait, and near enough that adding it to {@code nanoTime} cannot overflow. */
	private static final long MAX_NANOS = Long.MAX_VALUE / 4;

	private final long end;

	private Deadline(long end) {
		this.end = end;
	}

	/** The deadline {@code millis} from now. */
	public static Deadline inMillis(long millis) {
		return new Deadline(System.nanoTime() + Math.min(MAX_NANOS, TimeUnit.MILLISECONDS.toNanos(Math.max(0, millis))));
	}

	/** The deadline {@code seconds} from now. */
	public static Deadline inSeconds(long seconds) {
		return inMillis(TimeUnit.SECONDS.toMillis(seconds));
	}

	/** Milliseconds until the deadline, rounded up so a wait for them does not end early; never negative. */
	public long leftMillis() {
		long left = end - System.nanoTime();
		return left <= 0 ? 0 : (left + 999_999) / 1_000_000;
	}

	/** Whether the deadline has passed. */
	public boolean passed() {
		return System.nanoTime() - end >= 0;
	}

	/** A start for {@link #millisSince}. */
	public static long now() {
		return System.nanoTime();
	}

	/** Milliseconds since {@code start}, a value of {@link #now}. */
	public static long millisSince(long start) {
		return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
	}
}
