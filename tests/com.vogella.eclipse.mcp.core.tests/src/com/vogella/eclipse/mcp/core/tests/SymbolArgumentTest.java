package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.eclipse.jdt.core.IJavaProject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.McpToolResult;

/**
 * The Java tools take a symbol such as {@code Foo#bar(String)} instead of typeName, memberName and paramTypes.
 */
class SymbolArgumentTest {

	private static final String PROJECT = "mcp-symbol-test";

	private final TestFixture fixture = new TestFixture();

	@BeforeEach
	void createTypes() throws Exception {
		IJavaProject project = fixture.createJavaProject(PROJECT);
		TestFixture.addType(project, "one", "Shared", """
				package one;
				public class Shared {
					public String greet(String name) { return name; }
					public String greet(int times) { return "x".repeat(times); }
					public static class Inner { public void run() {} }
				}
				""");
		TestFixture.addType(project, "two", "Shared", "package two; public class Shared {}");
		TestFixture.addType(project, "two", "UniqueName", "package two; public class UniqueName { void go() {} }");
	}

	@AfterEach
	void deleteTestProjects() throws Exception {
		fixture.dispose();
	}

	@Test
	void aQualifiedSymbolSelectsTheTypeMemberAndOverload() throws Exception {
		Map<String, Object> result = TestFixture.callAndParse("eclipse_get_source",
				Map.of("symbol", "one.Shared#greet(String)", "project", PROJECT));

		assertEquals("one.Shared", result.get("type"), String.valueOf(result));
		List<?> elements = (List<?>) result.get("elements");
		assertEquals(1, elements.size(), String.valueOf(result));
		assertEquals("one.Shared.greet(String)", ((Map<?, ?>) elements.get(0)).get("element"));
	}

	@Test
	void everySeparatorAndAMemberTypeAreUnderstood() throws Exception {
		for (String symbol : List.of("UniqueName/go", "UniqueName::go", "two.UniqueName.go()", "uniquename#go")) {
			Map<String, Object> result = TestFixture.callAndParse("eclipse_get_source",
					Map.of("symbol", symbol, "project", PROJECT));
			assertEquals("two.UniqueName", result.get("type"), symbol + ": " + result);
		}
		Map<String, Object> inner = TestFixture.callAndParse("eclipse_get_source",
				Map.of("symbol", "Shared.Inner#run", "project", PROJECT));
		assertEquals("one.Shared$Inner", inner.get("type"), String.valueOf(inner));
	}

	@Test
	void anAmbiguousNameAnswersTheCandidates() throws Exception {
		McpToolResult result = TestFixture.call("eclipse_get_source", Map.of("symbol", "Shared", "project", PROJECT));

		assertTrue(result.isError(), result.text());
		assertTrue(result.text().contains("one.Shared") && result.text().contains("two.Shared"), result.text());
	}

	@Test
	void symbolAndTypeNameTogetherAreRefused() throws Exception {
		McpToolResult result = TestFixture.call("eclipse_get_source",
				Map.of("symbol", "UniqueName", "typeName", "two.UniqueName", "project", PROJECT));

		assertTrue(result.isError(), result.text());
	}

	@Test
	void aTypeOnlyToolRefusesAMember() throws Exception {
		McpToolResult result = TestFixture.call("eclipse_get_type_hierarchy",
				Map.of("symbol", "UniqueName#go", "project", PROJECT));

		assertTrue(result.isError(), result.text());
		assertEquals("two.UniqueName", TestFixture.callAndParse("eclipse_get_type_hierarchy",
				Map.of("symbol", "UniqueName", "project", PROJECT)).get("type"));
	}

	@Test
	void aQualifiedNameWithAnotherPackageIsRefused() throws Exception {
		McpToolResult result = TestFixture.call("eclipse_get_source",
				Map.of("symbol", "old.UniqueName", "project", PROJECT));

		assertTrue(result.isError(), result.text());
		assertTrue(result.text().contains("two.UniqueName"), result.text());
	}

	@Test
	void aSignatureThatDoesNotExistIsNotRenamedOrDeleted() throws Exception {
		McpToolResult rename = TestFixture.call("eclipse_rename",
				Map.of("symbol", "one.Shared#greet(double)", "newName", "hello", "project", PROJECT));
		McpToolResult delete = TestFixture.call("eclipse_delete",
				Map.of("symbol", "one.Shared#greet(double)", "project", PROJECT));

		assertTrue(rename.isError(), rename.text());
		assertTrue(delete.isError(), delete.text());
	}

	@Test
	void aSymbolBesideABatchIsRefused() throws Exception {
		McpToolResult result = TestFixture.call("eclipse_delete",
				Map.of("symbol", "UniqueName", "typeNames", List.of("two.Shared"), "project", PROJECT));

		assertTrue(result.isError(), result.text());
	}
}
