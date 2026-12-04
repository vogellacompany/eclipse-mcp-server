package com.vogella.eclipse.mcp.server.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.server.internal.ToolSelection;

class ToolSelectionTest {

	@Test
	void publishesEverythingWithoutARestriction() {
		assertTrue(ToolSelection.publishes(Set.of(), Set.of("ui")));
	}

	@Test
	void publishesToolsOfAnEnabledSetAndToolsInNoSet() {
		assertTrue(ToolSelection.publishes(Set.of("java"), Set.of()));
		assertTrue(ToolSelection.publishes(Set.of("java"), Set.of("ui", "java")));
		assertFalse(ToolSelection.publishes(Set.of("java"), Set.of("ui")));
	}

	@Test
	void dropsOnlyTheSentencesNamingAHiddenTool() {
		assertEquals("An IDE. eclipse_build builds.\n\nOrder ids look like ORD-1.", ToolSelection.withoutSentencesNaming(
				"An IDE. Capture with eclipse_screenshot. eclipse_build builds.\n\nUse eclipse_screenshot.\nOrder ids look like ORD-1.",
				List.of("eclipse_screenshot")));
	}
}
