package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.eclipse.core.runtime.NullProgressMonitor;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolAnnotations;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolRegistry;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.json.Json;
import com.vogella.eclipse.mcp.ui.internal.Workbenches;

/**
 * A tool called without the arguments its schema declares required refuses, and says which one is missing, so schema
 * and code agree. Only read-only tools are called, and only the first check a tool makes is reached this way.
 */
class RequiredArgumentsTest {

	@Test
	void aToolCalledWithoutItsRequiredArgumentsRefusesNamingOne() {
		List<String> wrong = new ArrayList<>();
		for (IMcpTool tool : McpToolRegistry.getInstance().getTools()) {
			List<?> required = required(tool);
			// only tools declared read-only: if a check had drifted, any other tool would do what it does
			if (!readOnly(tool) || required.isEmpty()) {
				continue;
			}
			String answer;
			try {
				McpToolResult result = tool.call(Map.of(), new NullProgressMonitor());
				if (!result.isError()) {
					wrong.add(tool.getName() + " answered " + result.text());
					continue;
				}
				answer = result.text();
			} catch (McpToolException e) {
				answer = String.valueOf(e.getMessage());
			} catch (RuntimeException e) {
				wrong.add(tool.getName() + " threw " + e);
				continue;
			}
			// a tool that needs the workbench, or Buildship, refuses before it looks at its arguments when that is missing
			if (answer.equals(Workbenches.noIde()) || answer.contains("the Gradle tools") && answer.contains("cannot work")) {
				continue;
			}
			String refusal = answer;
			if (required.stream().noneMatch(name -> Pattern.compile("\\b" + Pattern.quote(String.valueOf(name)) + "\\b")
					.matcher(refusal).find())) {
				wrong.add(tool.getName() + " refused without naming any of " + required + ": " + refusal);
			}
		}
		assertTrue(wrong.isEmpty(), "These tools did not refuse for a missing required argument: " + wrong);
	}

	private static boolean readOnly(IMcpTool tool) {
		return McpToolRegistry.getInstance().getAnnotations(tool.getName()).map(McpToolAnnotations::readOnly).orElse(false);
	}

	private static List<?> required(IMcpTool tool) {
		return Json.parse(tool.getInputSchema()) instanceof Map<?, ?> schema
				&& schema.get("required") instanceof List<?> names ? names : List.of();
	}
}
