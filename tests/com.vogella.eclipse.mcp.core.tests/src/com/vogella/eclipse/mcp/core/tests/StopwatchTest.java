package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.Stopwatch;

class StopwatchTest {

	@Test
	void aRunningStopwatchKeepsCounting() throws InterruptedException {
		Stopwatch clock = new Stopwatch();
		Thread.sleep(20);
		assertTrue(clock.millis() >= 20);
	}

	@Test
	void aStoppedStopwatchKeepsItsFirstEnd() throws InterruptedException {
		Stopwatch clock = new Stopwatch();
		clock.stop();
		long stopped = clock.millis();
		Thread.sleep(20);
		clock.stop();
		assertEquals(stopped, clock.millis());
	}

}
