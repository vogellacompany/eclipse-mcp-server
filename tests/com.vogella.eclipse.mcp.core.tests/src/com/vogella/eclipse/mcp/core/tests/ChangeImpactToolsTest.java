package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.McpToolResult;

/**
 * eclipse_find_affected_tests and eclipse_analyze_change_impact over a small project with tests.
 */
class ChangeImpactToolsTest {

	private static final String PROJECT = "mcp-impact-test";

	private final TestFixture fixture = new TestFixture();

	@BeforeEach
	void createProject() throws Exception {
		IJavaProject project = fixture.createJavaProject(PROJECT);
		TestFixture.addType(project, "example", "Test", "package example; public @interface Test {}");
		TestFixture.addType(project, "example", "Port", "package example; public interface Port { int run(); }");
		TestFixture.addType(project, "example", "Service", """
				package example;
				public class Service implements Port {
					public int compute() {
						return helper();
					}

					int helper() {
						return 1;
					}

					public int run() {
						return 2;
					}
				}
				""");
		TestFixture.addType(project, "example", "Unrelated", "package example; public class Unrelated { public int other() { return 3; } }");
		TestFixture.addType(project, "example", "ServiceTest", """
				package example;
				public class ServiceTest {
					@Test
					void computes() {
						new Service().compute();
					}

					@Test
					void runsThroughThePort() {
						Port port = new Service();
						port.run();
					}
				}
				""");
		TestFixture.addType(project, "example", "OtherTest",
				"package example; public class OtherTest { @Test void other() { new Unrelated().other(); } }");
	}

	@AfterEach
	void deleteProject() throws Exception {
		fixture.dispose();
	}

	@Test
	void aChangedHelperReachesOnlyTheTestThatCallsItThroughItsCaller() throws Exception {
		Map<String, Object> result = TestFixture.callAndParse("eclipse_find_affected_tests",
				Map.of("symbols", List.of("example.Service#helper"), "project", PROJECT));

		assertEquals(List.of("example.ServiceTest"), result.get("testClasses"), String.valueOf(result));
		Map<?, ?> test = (Map<?, ?>) ((List<?>) result.get("tests")).get(0);
		assertEquals(List.of("computes"), test.get("methods"), String.valueOf(result));
	}

	@Test
	void aChangedLineRangeAndACallThroughAnInterfaceAreFollowed() throws Exception {
		// lines 11 to 13 of Service hold run(), which the test reaches only through Port
		Map<String, Object> result = TestFixture.callAndParse("eclipse_find_affected_tests",
				Map.of("files", List.of("/" + PROJECT + "/src/example/Service.java:11-13")));

		assertEquals(List.of("example.ServiceTest"), result.get("testClasses"), String.valueOf(result));
		Map<?, ?> test = (Map<?, ?>) ((List<?>) result.get("tests")).get(0);
		assertEquals(List.of("runsThroughThePort"), test.get("methods"), String.valueOf(result));
	}

	@Test
	void testsFoundBeforeTheNodeLimitAreReported() throws Exception {
		StringBuilder callers = new StringBuilder("package example; public class Callers {");
		for (int i = 0; i < 12; i++) {
			callers.append(" int c").append(i).append("() { return new Service().compute(); }");
		}
		IJavaProject project = JavaCore.create(ResourcesPlugin.getWorkspace().getRoot().getProject(PROJECT));
		TestFixture.addType(project, "example", "Callers", callers.append(" }").toString());

		Map<String, Object> result = TestFixture.callAndParse("eclipse_find_affected_tests",
				Map.of("symbols", List.of("example.Service#compute"), "project", PROJECT, "maxNodes", 10));

		assertEquals(Boolean.TRUE, result.get("truncated"), String.valueOf(result));
		assertEquals(List.of("example.ServiceTest"), result.get("testClasses"), String.valueOf(result));
	}

	@Test
	void anExhaustedCallBudgetStillAnswers() throws Exception {
		CallBudget.enter(0);
		try {
			Map<String, Object> result = TestFixture.callAndParse("eclipse_find_affected_tests",
					Map.of("symbols", List.of("example.Service#compute"), "project", PROJECT));

			assertEquals(Boolean.TRUE, result.get("truncated"), String.valueOf(result));
			assertTrue(String.valueOf(result.get("note")).contains("call timeout"), String.valueOf(result));
		} finally {
			CallBudget.leave();
		}
	}

	@Test
	void theImpactNamesCallersOverriddenMethodsAndProjects() throws Exception {
		Map<String, Object> result = TestFixture.callAndParse("eclipse_analyze_change_impact",
				Map.of("symbols", List.of("Service#helper", "Service#run"), "project", PROJECT));

		List<?> elements = (List<?>) result.get("elements");
		Map<?, ?> helper = (Map<?, ?>) elements.get(0);
		assertTrue(String.valueOf(helper.get("callers")).contains("example.Service.compute()"), String.valueOf(helper));
		Map<?, ?> run = (Map<?, ?>) elements.get(1);
		assertTrue(String.valueOf(run.get("overrides")).contains("example.Port.run()"), String.valueOf(run));
		assertTrue(String.valueOf(run.get("callers")).contains("runsThroughThePort"), String.valueOf(run));
		assertEquals(List.of(PROJECT), result.get("affectedProjects"));
		assertEquals(Map.of(PROJECT, List.of()), result.get("dependentProjects"));
		assertFalse(run.containsKey("dependentProjects"), String.valueOf(run));
	}

	@Test
	void aSymbolNamingNoMemberIsRefusedAndNonJavaFilesAreSkipped() throws Exception {
		McpToolResult result = TestFixture.call("eclipse_find_affected_tests",
				Map.of("symbols", List.of("example.Service#helper(NoSuchType)"), "project", PROJECT));
		assertTrue(result.isError(), "an overload that matches nothing is no silent no-op");

		Map<String, Object> mixed = TestFixture.callAndParse("eclipse_find_affected_tests",
				Map.of("files", List.of("/" + PROJECT + "/README.md"), "symbols", List.of("example.Service#helper"),
						"project", PROJECT));
		assertEquals(List.of("example.ServiceTest"), mixed.get("testClasses"), String.valueOf(mixed));
	}

	@Test
	void nothingToAnalyzeIsRefused() throws Exception {
		McpToolResult result = TestFixture.call("eclipse_find_affected_tests", Map.of("project", PROJECT));

		assertTrue(result.isError(), result.text());
	}

	@Test
	void aDeletedFileInTheChangeIsNamedInsteadOfFailingTheCall() throws Exception {
		Map<String, Object> result = TestFixture.callAndParse("eclipse_find_affected_tests",
				Map.of("files", List.of("/" + PROJECT + "/src/example/Gone.java", "/" + PROJECT + "/src/example/Service.java")));

		assertEquals(List.of("/" + PROJECT + "/src/example/Gone.java"), result.get("filesNotFound"), String.valueOf(result));
		assertEquals(List.of("example.ServiceTest"), result.get("testClasses"), String.valueOf(result));
	}
}
