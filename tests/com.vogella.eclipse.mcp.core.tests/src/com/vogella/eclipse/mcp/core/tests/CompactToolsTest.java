package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolRegistry;
import com.vogella.eclipse.mcp.core.json.Json;
import com.vogella.eclipse.mcp.server.internal.CompactTools;

/** What compact mode keeps and what it drops. */
class CompactToolsTest {

	@Test
	void aDescriptionKeepsItsFirstTwoSentencesAndAnyWarning() {
		String text = "Does a thing, e.g. with files. Second one. Third one. THIS DELETES FILES. Fifth one. Sixth one.";

		assertEquals("Does a thing, e.g. with files. Second one. THIS DELETES FILES.", CompactTools.description(text));
	}

	@Test
	void acronymsAreNotWarnings() {
		assertEquals("One. Two.", CompactTools.description("One. Two. Reads JSON over HTTP. Three."));
	}

	@Test
	void levelZeroIsTheToolItself() {
		IMcpTool tool = McpToolRegistry.getInstance().getTools().iterator().next();
		assertTrue(CompactTools.of(tool, 0) == tool);
	}

	@Test
	void aShortDescriptionIsLeftAlone() {
		assertEquals("Only one sentence", CompactTools.description("Only one sentence"));
	}

	@Test
	void everyToolKeepsItsShapeAndTheWholeListShrinks() {
		long full = 0;
		long compact = 0;
		long minimal = 0;
		for (IMcpTool tool : McpToolRegistry.getInstance().getTools()) {
			IMcpTool shortened = CompactTools.of(tool, 1);
			IMcpTool least = CompactTools.of(tool, 2);
			full += tool.getDescription().length() + tool.getInputSchema().length();
			compact += shortened.getDescription().length() + shortened.getInputSchema().length();
			minimal += least.getDescription().length() + least.getInputSchema().length();
			assertEquals(withoutDescriptions(Json.parse(tool.getInputSchema())),
					withoutDescriptions(Json.parse(least.getInputSchema())), tool.getName());

			assertFalse(shortened.getDescription().isBlank(), tool.getName());
			assertEquals(withoutDescriptions(Json.parse(tool.getInputSchema())),
					withoutDescriptions(Json.parse(shortened.getInputSchema())), tool.getName());
		}
		assertTrue(compact < full * 0.95, "compact " + compact + " of " + full);
		assertTrue(minimal < full * 0.75, "minimal " + minimal + " of " + full);
	}

	private static Object withoutDescriptions(Object node) {
		if (node instanceof Map<?, ?> map) {
			Map<String, Object> copy = new java.util.TreeMap<>();
			map.forEach((key, value) -> {
				if (!(key.equals("description") && value instanceof String)) {
					copy.put(String.valueOf(key), withoutDescriptions(value));
				}
			});
			return copy;
		}
		if (node instanceof List<?> list) {
			return list.stream().map(CompactToolsTest::withoutDescriptions).toList();
		}
		return node;
	}
}
