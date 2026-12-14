package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpSkill;
import com.vogella.eclipse.mcp.core.McpToolAnnotations;
import com.vogella.eclipse.mcp.core.McpToolRegistry;
import com.vogella.eclipse.mcp.server.internal.ToolReferences;

class McpToolRegistryTest {

	@Test
	void discoversTheContributedTools() {
		Collection<IMcpTool> tools = McpToolRegistry.getInstance().getTools();
		List<String> names = tools.stream().map(IMcpTool::getName).toList();
		assertTrue(names.containsAll(List.of("eclipse_list_projects", "eclipse_get_problems", "eclipse_find_references",
				"eclipse_get_type_hierarchy", "eclipse_get_source", "eclipse_get_outline", "eclipse_search_types",
				"eclipse_organize_imports", "eclipse_format")), "Missing tools, found " + names);
	}

	@Test
	void everyToolIsFullyDescribed() {
		for (IMcpTool tool : McpToolRegistry.getInstance().getTools()) {
			assertFalse(tool.getName().isBlank(), "A tool has a blank name");
			assertFalse(tool.getDescription().isBlank(), tool.getName() + " has a blank description");
			assertDoesNotThrow(() -> TestFixture.parse(tool.getInputSchema()),
					tool.getName() + " has an input schema that is not valid JSON");
		}
	}

	@Test
	void theToolsAHeadlessRunNeedsAreInNoToolSet() {
		McpToolRegistry registry = McpToolRegistry.getInstance();
		for (String name : List.of("eclipse_import_project", "eclipse_exit", "eclipse_get_problems", "eclipse_build")) {
			assertTrue(registry.findTool(name).isPresent(), name);
			assertEquals(Set.of(), registry.getToolSets(name), name);
		}
		assertEquals(Set.of("java"), registry.getToolSets("eclipse_find_references"));
	}

	@Test
	void everyToolDeclaresItsEffect() {
		McpToolRegistry registry = McpToolRegistry.getInstance();
		for (IMcpTool tool : registry.getTools()) {
			assertTrue(registry.getAnnotations(tool.getName()).isPresent(), tool.getName() + " declares no effect");
		}
		assertEquals(new McpToolAnnotations(true, false, true, false),
				registry.getAnnotations("eclipse_list_projects").orElseThrow());
		assertEquals(new McpToolAnnotations(false, true, false, true),
				registry.getAnnotations("eclipse_run_command").orElseThrow());
	}

	@Test
	void theEffectAgreesWithTheWarningsInTheDescription() {
		// a client runs a read tool without asking, so one that warns of a change must not be declared read
		Pattern writes = Pattern.compile("\\b(WRITES|MODIFIES|(?<!UNSAVED )CHANGES|DELETES|RUNS|CLEARS|CANCELS?|DISCARDS|LOSES)\\b");
		Pattern loses = Pattern.compile("\\b(DELETES|DISCARDS|DESTROYS|LOSES)\\b");
		McpToolRegistry registry = McpToolRegistry.getInstance();
		for (IMcpTool tool : registry.getTools()) {
			McpToolAnnotations declared = registry.getAnnotations(tool.getName()).orElseThrow();
			if (writes.matcher(tool.getDescription()).find()) {
				assertFalse(declared.readOnly(), tool.getName() + " warns of a change but is declared read");
			}
			if (loses.matcher(tool.getDescription()).find()) {
				assertTrue(declared.destructive(), tool.getName() + " warns of a loss but is not declared destructive");
			}
		}
	}

	@Test
	void noInputSchemaUsesAnArrayValuedType() {
		// GitHub Copilot for Eclipse lists no tool of a server that has one
		for (IMcpTool tool : McpToolRegistry.getInstance().getTools()) {
			assertFalse(arrayValuedType(com.vogella.eclipse.mcp.core.json.Json.parse(tool.getInputSchema())),
					tool.getName() + " has a type given as an array");
		}
	}

	private static boolean arrayValuedType(Object schema) {
		if (schema instanceof java.util.Map<?, ?> map) {
			return map.get("type") instanceof List<?> || map.values().stream().anyMatch(McpToolRegistryTest::arrayValuedType);
		}
		return schema instanceof List<?> list && list.stream().anyMatch(McpToolRegistryTest::arrayValuedType);
	}

	@Test
	void toolNamesAreUnique() {
		List<String> names = McpToolRegistry.getInstance().getTools().stream().map(IMcpTool::getName).toList();
		assertEquals(names.size(), names.stream().distinct().count(), "Duplicate tool names in " + names);
	}

	@Test
	void everyToolADescriptionNamesIsInstalled() {
		// this runtime has every bundle of the feature, so a name found here but not
		// registered would make the server tell every client that bundles are missing
		Collection<IMcpTool> tools = McpToolRegistry.getInstance().getTools();
		List<String> texts = tools.stream().flatMap(tool -> List.of(tool.getDescription(), tool.getInputSchema()).stream())
				.toList();
		Set<String> missing = ToolReferences.missing(tools.stream().map(IMcpTool::getName).toList(), texts);
		assertTrue(missing.isEmpty(), "Tools named in descriptions but not installed: " + missing);
	}

	@Test
	void everyToolASkillNamesIsInstalled() {
		// the server drops a skill that names a tool it does not publish
		List<McpSkill> skills = McpSkill.read();
		assertTrue(skills.stream().anyMatch(skill -> "eclipse-web-testing".equals(skill.directoryName())),
				"The web testing skill is missing");
		// the catalog reads only these files for tool names
		List<String> texts = skills.stream().flatMap(skill -> skill.files().entrySet().stream())
				.filter(file -> file.getKey().endsWith(".md") || file.getKey().endsWith(".txt"))
				.map(file -> new String(file.getValue(), StandardCharsets.UTF_8)).toList();
		Set<String> missing = ToolReferences.missing(
				McpToolRegistry.getInstance().getTools().stream().map(IMcpTool::getName).toList(), texts);
		assertTrue(missing.isEmpty(), "Tools named in skills but not installed: " + missing);
	}
}
