package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.jdt.internal.FailureText;

/**
 * A failure must stay short however large the compared values are, and still show the cause.
 */
class FailureTextTest {

	@Test
	void aLongValueIsCutAroundTheDifference() {
		String same = "a".repeat(5000);
		String cut = FailureText.cut(same + "X" + same, same + "Y" + same);

		assertTrue(cut.contains("X"), cut);
		assertTrue(cut.endsWith("[characters 4900 to 5400 of 10001]"), cut);
		assertEquals("short", FailureText.cut("short", same));
	}

	@Test
	void aTraceKeepsTheThrowingFrameAndTheOwnOnes() {
		String trace = """
				org.opentest4j.AssertionFailedError: %s
				\tat org.junit.jupiter.api/org.junit.jupiter.api.AssertionUtils.fail(AssertionUtils.java:1)
				\tat org.junit.jupiter.api.Assertions.assertEquals(Assertions.java:2)
				\tat app//own.Outer$Inner.lambda$0(Outer.java:3)
				\tat java.base/java.util.ArrayList.forEach(ArrayList.java:4)
				Caused by: java.lang.IllegalStateException: why
				\tat lib.Thrower.go(Thrower.java:5)
				\tat own.Outer.<init>(Outer.java:6)
				\t... 12 more
				""".formatted("m".repeat(3000));

		String cut = FailureText.trace(trace, name -> name.startsWith("own."));

		assertEquals("""
				[characters 0 to 500 of 3037]
				\tat org.junit.jupiter.api/org.junit.jupiter.api.AssertionUtils.fail(AssertionUtils.java:1)
				\tat app//own.Outer$Inner.lambda$0(Outer.java:3)
				Caused by: java.lang.IllegalStateException: why
				\tat lib.Thrower.go(Thrower.java:5)
				\tat own.Outer.<init>(Outer.java:6)
				... 2 other frames""", cut.substring(cut.indexOf('[')));
	}
}
