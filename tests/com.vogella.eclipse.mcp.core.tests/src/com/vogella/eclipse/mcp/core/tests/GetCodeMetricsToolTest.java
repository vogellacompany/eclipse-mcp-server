package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;

import org.eclipse.jdt.core.IJavaProject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class GetCodeMetricsToolTest {

	private static final String TOOL = "eclipse_get_code_metrics";

	private final TestFixture fixture = new TestFixture();

	@AfterEach
	void deleteTestProjects() throws Exception {
		fixture.dispose();
	}

	@Test
	@SuppressWarnings("unchecked")
	void countsLinesTypesMethodsAndRanksByComplexity() throws Exception {
		IJavaProject project = fixture.createJavaProject("mcp-metrics-test");
		TestFixture.addType(project, "metrics", "Branchy", """
				package metrics;

				public class Branchy {
					int simple() {
						return 1;
					}

					int branchy(int a, boolean b, boolean c) {
						if (a > 0 && b) {
							return 1;
						}
						for (int i = 0; i < a; i++) {
							a += b || c ? 1 : 2;
						}
						switch (a) {
						case 1 -> a++;
						case 2 -> a--;
						default -> a = 0;
						}
						Runnable r = new Runnable() {
							@Override
							public void run() {
								if (c) {
									return;
								}
							}
						};
						return a;
					}

					static class Inner {
					}
				}
				""");
		TestFixture.addType(project, "metrics", "BranchyTest", """
				package metrics;

				class BranchyTest {
					@org.junit.jupiter.api.Test
					void aTest() {
					}
				}
				""");

		Map<String, Object> result = TestFixture.callAndParse(TOOL,
				Map.of("projects", List.of("mcp-metrics-test"), "complexMethod", Integer.valueOf(7)));

		Map<String, Object> total = (Map<String, Object>) result.get("total");
		assertEquals(Integer.valueOf(1), total.get("files"), result.toString());
		assertEquals(Integer.valueOf(2), total.get("types"), "Branchy and Inner: " + result);
		assertEquals(Integer.valueOf(3), total.get("methods"), "the anonymous run counts as a method: " + result);
		assertEquals(Integer.valueOf(1), total.get("testFiles"), "a file with a test method is test code: " + result);
		assertEquals(Integer.valueOf(1), total.get("testMethods"), result.toString());
		Map<String, Object> top = ((List<Map<String, Object>>) result.get("largestMethods")).get(0);
		assertEquals("Branchy#branchy", top.get("method"), result.toString());
		// if, &&, for, ||, ?:, two cases; the anonymous class body is its own method
		assertEquals(Integer.valueOf(8), top.get("complexity"), result.toString());
		assertEquals(Map.of("threshold", Integer.valueOf(7), "count", Integer.valueOf(1)), result.get("complexMethods"),
				result.toString());
		assertEquals("metrics.Branchy", ((List<Map<String, Object>>) result.get("largestTypes")).get(0).get("type"),
				result.toString());
	}

	@Test
	void theLimitCoversTheComplexAndTheLongMethodsTogether() throws Exception {
		IJavaProject project = fixture.createJavaProject("mcp-metrics-limit-test");
		TestFixture.addType(project, "metrics", "Two", "package metrics;\nclass Two {\n"
				+ "int complex(boolean a) { return a || a || a || a ? 1 : 2; }\n"
				+ "void lengthy() {\n" + "hashCode();\n".repeat(20) + "}\nvoid small() { }\n}\n");

		for (int limit = 1; limit <= 2; limit++) {
			List<?> methods = (List<?>) TestFixture.callAndParse(TOOL, Map.of("projects",
					List.of("mcp-metrics-limit-test"), "maxResults", Integer.valueOf(limit))).get("largestMethods");
			assertEquals(limit, methods.size(), methods.toString());
			assertEquals(Boolean.valueOf(limit == 2), Boolean.valueOf(methods.toString().contains("lengthy")),
					methods.toString());
		}
	}

	@Test
	void refusesWithoutProjects() throws Exception {
		TestFixture.assertRefused(TestFixture.call(TOOL, Map.of()), "Name the projects");
	}
}
