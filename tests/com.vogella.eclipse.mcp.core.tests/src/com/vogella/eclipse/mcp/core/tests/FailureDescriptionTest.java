package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.ui.internal.Workbenches;

class FailureDescriptionTest {

	@Test
	void aRefusalOfAToolIsAnsweredWithItsMessageAlone() {
		assertEquals("No such part.", Workbenches.describe(new IllegalStateException("No such part.")));
	}

	@Test
	void anUnexpectedExceptionKeepsItsType() {
		assertEquals("The request failed: java.lang.NullPointerException: editor",
				Workbenches.describe(new NullPointerException("editor")));
	}
}
