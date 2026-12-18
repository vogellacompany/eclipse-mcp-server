package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.Deadline;

class DeadlineTest {

	@Test
	void aDeadlineInTheFutureHasTimeLeft() {
		Deadline deadline = Deadline.inSeconds(60);
		assertFalse(deadline.passed());
		assertTrue(deadline.leftMillis() > 59_000);
	}

	@Test
	void aPassedDeadlineHasNoTimeLeft() throws InterruptedException {
		Deadline deadline = Deadline.inMillis(5);
		Thread.sleep(20);
		assertTrue(deadline.passed());
		assertEquals(0, deadline.leftMillis());
	}

	@Test
	void aNegativeWaitHasPassedAtOnce() {
		assertTrue(Deadline.inMillis(-1000).passed());
	}

}
