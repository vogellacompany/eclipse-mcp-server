package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * A tool called without the top-level arguments its schema declares required refuses, and says which one is missing,
 * so schema and code agree. Only read-only tools are called, and only the first check a tool makes is reached this way.
 */
class RequiredArgumentsTest {

	// never run by a test, even if their effect declaration drifted to read-only
	private static final Set<String> NEVER_CALLED = Set.of("eclipse_exit", "eclipse_restart", "eclipse_update", //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			"eclipse_install", "eclipse_uninstall"); //$NON-NLS-1$ //$NON-NLS-2$

	private static final Pattern REQUIRED = Pattern.compile("\\brequired\\b"); //$NON-NLS-1$

	@Test
	void aToolCalledWithoutItsRequiredArgumentsRefusesNamingOne() {
		List<String> wrong = new ArrayList<>();
		for (IMcpTool tool : McpToolRegistry.getInstance().getTools()) {
			List<?> required = required(tool);
			// only tools declared read-only: if a check had drifted, any other tool would do what it does
			if (!readOnly(tool) || required.isEmpty() || NEVER_CALLED.contains(tool.getName())) {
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
			// a tool that needs the workbench refuses before it looks at its arguments when there is none
			if (answer.equals(Workbenches.noIde())) {
				continue;
			}
			// the quoted name plus "required" tells a missing-argument refusal from a later failure that mentions the name
			String refusal = answer;
			if (!REQUIRED.matcher(refusal).find()
					|| required.stream().noneMatch(name -> refusal.contains("'" + name + "'"))) { //$NON-NLS-1$ //$NON-NLS-2$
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
