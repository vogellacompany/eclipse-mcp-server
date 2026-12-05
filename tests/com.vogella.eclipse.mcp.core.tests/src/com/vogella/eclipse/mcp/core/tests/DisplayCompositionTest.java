package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.ui.internal.DisplayComposition;

/** The stacking of the windows in a composed display capture. */
class DisplayCompositionTest {

	private static final Map<String, String> PARENTS = Map.of("dialog", "workbench", "popup", "dialog", "other dialog",
			"workbench");

	@Test
	void aChildIsPaintedOverItsParent() {
		assertEquals(List.of("workbench", "dialog", "popup"),
				DisplayComposition.stackingOrder(List.of("popup", "workbench", "dialog"), PARENTS::get, null));
	}

	@Test
	void theActiveWindowIsPaintedLastAmongItsPeers() {
		assertEquals(List.of("workbench", "other dialog", "dialog"), DisplayComposition
				.stackingOrder(List.of("workbench", "dialog", "other dialog"), PARENTS::get, "dialog"));
	}

	@Test
	void anActiveParentStaysUnderItsChildren() {
		assertEquals(List.of("workbench", "dialog"),
				DisplayComposition.stackingOrder(List.of("dialog", "workbench"), PARENTS::get, "workbench"));
	}
}
