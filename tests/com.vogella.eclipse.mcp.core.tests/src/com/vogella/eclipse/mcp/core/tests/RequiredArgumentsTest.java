package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.runtime.NullProgressMonitor;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolRegistry;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.json.Json;

/**
 * Every argument a schema declares required is one the tool refuses to run without, so schema and code agree.
 */
class RequiredArgumentsTest {

	/** Never called from these tests, whatever their arguments; see ShutdownGuardsTest and ProvisioningGuardsTest. */
	private static final Set<String> NEVER_CALLED = Set.of("eclipse_exit", "eclipse_restart", "eclipse_update",
			"eclipse_install");

	@Test
	void aToolCalledWithoutItsRequiredArgumentsRefuses() {
		List<String> ran = new ArrayList<>();
		for (IMcpTool tool : McpToolRegistry.getInstance().getTools()) {
			if (NEVER_CALLED.contains(tool.getName()) || required(tool).isEmpty()) {
				continue;
			}
			McpToolResult result;
			try {
				result = tool.call(Map.of(), new NullProgressMonitor());
			} catch (McpToolException e) {
				continue;
			} catch (RuntimeException e) {
				ran.add(tool.getName() + " threw " + e);
				continue;
			}
			if (!result.isError()) {
				ran.add(tool.getName() + " answered " + result.text());
			}
		}
		assertTrue(ran.isEmpty(), "These tools ran without their required arguments: " + ran);
	}

	private static List<?> required(IMcpTool tool) {
		return Json.parse(tool.getInputSchema()) instanceof Map<?, ?> schema
				&& schema.get("required") instanceof List<?> names ? names : List.of();
	}
}
