package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IProjectDescription;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.jdt.core.JavaCore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class GetBundleGraphToolTest {

	private static final String TOOL = "eclipse_get_bundle_graph";

	private final TestFixture fixture = new TestFixture();

	@AfterEach
	void deleteTestProjects() throws Exception {
		fixture.dispose();
	}

	@Test
	@SuppressWarnings("unchecked")
	void reportsEdgesLayersCyclesAndFriendGrants() throws Exception {
		createPlugin("mcp.graph.base", """
				Export-Package: mcp.graph.base.api,
				 mcp.graph.base.internal;x-friends:="mcp.graph.user"
				""");
		createPlugin("mcp.graph.user", "Require-Bundle: mcp.graph.base\nExport-Package: mcp.graph.user.api\n");
		createPlugin("mcp.graph.left", "Require-Bundle: mcp.graph.right\nExport-Package: mcp.graph.left.api\n");
		createPlugin("mcp.graph.right", "Import-Package: mcp.graph.left.api\nExport-Package: mcp.graph.right.api\n");
		createPlugin("mcp.graph.fragment", "Fragment-Host: mcp.graph.base\n");

		Map<String, Object> result = TestFixture.callAndParse(TOOL, Map.of("namePattern", "mcp.graph.*"));

		assertEquals(Integer.valueOf(5), result.get("bundleCount"), result.toString());
		Map<String, Map<String, Object>> bundles = ((List<Map<String, Object>>) result.get("bundles")).stream()
				.collect(java.util.stream.Collectors.toMap(bundle -> (String) bundle.get("name"), bundle -> bundle));
		assertEquals(Integer.valueOf(0), bundles.get("mcp.graph.base").get("layer"), result.toString());
		assertEquals(Integer.valueOf(1), bundles.get("mcp.graph.user").get("layer"), result.toString());
		assertEquals("mcp.graph.base", bundles.get("mcp.graph.fragment").get("fragmentOf"), result.toString());
		assertEquals(List.of("mcp.graph.base"), bundles.get("mcp.graph.user").get("dependsOn"), result.toString());

		List<Map<String, Object>> edges = (List<Map<String, Object>>) result.get("edges");
		assertTrue(edges.stream().anyMatch(edge -> "mcp.graph.right".equals(edge.get("from"))
				&& "mcp.graph.left".equals(edge.get("to")) && "import".equals(edge.get("kind"))
				&& List.of("mcp.graph.left.api").equals(edge.get("packages"))), edges.toString());
		assertTrue(edges.stream().anyMatch(edge -> "mcp.graph.fragment".equals(edge.get("from"))
				&& "fragmentHost".equals(edge.get("kind"))), edges.toString());

		assertEquals(List.of(List.of("mcp.graph.left", "mcp.graph.right")), result.get("cycles"), result.toString());
		assertEquals(List.of(Map.of("exporter", "mcp.graph.base", "package", "mcp.graph.base.internal", "friend",
				"mcp.graph.user")), result.get("friendGrants"), result.toString());

		Map<String, Object> excluded = TestFixture.callAndParse(TOOL,
				Map.of("namePattern", "mcp.graph.*", "exclude", "*.left"));
		assertEquals(Integer.valueOf(4), excluded.get("bundleCount"), excluded.toString());
		assertEquals(List.of(), excluded.get("cycles"), excluded.toString());
	}

	@Test
	void drawsTheGraphAsMermaid() throws Exception {
		createPlugin("mcp.mermaid.base", "Export-Package: mcp.mermaid.base.api\n");
		createPlugin("mcp.mermaid.user", "Require-Bundle: mcp.mermaid.base\n");
		createPlugin("mcp.mermaid.importer", "Import-Package: mcp.mermaid.base.api\n");
		createPlugin("mcp.mermaid.fragment", "Fragment-Host: mcp.mermaid.base\n");

		Map<String, Object> plain = TestFixture.callAndParse(TOOL, Map.of("namePattern", "mcp.mermaid.*"));
		assertTrue(!plain.containsKey("mermaid"), plain.toString());

		Map<String, Object> result = TestFixture.callAndParse(TOOL,
				Map.of("namePattern", "mcp.mermaid.*", "mermaid", Boolean.TRUE));
		String mermaid = (String) result.get("mermaid");
		assertTrue(mermaid.startsWith("flowchart TB\n"), mermaid);
		assertTrue(mermaid.contains("%% bundle names without the prefix mcp.mermaid."), mermaid);
		assertTrue(mermaid.contains("[\"base\"]") && mermaid.contains("[\"user\"]"), mermaid);
		assertTrue(mermaid.matches("(?s).*b\\d+ --> b\\d+\n.*"), mermaid);
		assertTrue(mermaid.matches("(?s).*b\\d+ -\\.->\\|\"api\"\\| b\\d+\n.*"), mermaid);
		assertTrue(mermaid.matches("(?s).*b\\d+ ==> b\\d+\n.*"), mermaid);

		Map<String, Object> fragmentOnly = TestFixture.callAndParse(TOOL,
				Map.of("namePattern", "mcp.mermaid.fragment", "mermaid", Boolean.TRUE));
		String outside = (String) fragmentOnly.get("mermaid");
		assertTrue(outside.contains("[\"mcp.mermaid.base\"]") && outside.contains("class b1 external"), outside);
	}

	@Test
	void refusesASelectionThatMatchesNothing() throws Exception {
		TestFixture.assertRefused(TestFixture.call(TOOL, Map.of("namePattern", "no.such.bundle.*")), "No workspace bundle");
	}

	private void createPlugin(String name, String headers) throws Exception {
		IProject project = fixture.createJavaProject(name).getProject();
		IProjectDescription description = project.getDescription();
		description.setNatureIds(new String[] { JavaCore.NATURE_ID, "org.eclipse.pde.PluginNature" });
		project.setDescription(description, new NullProgressMonitor());
		IFolder folder = project.getFolder("META-INF");
		folder.create(false, true, new NullProgressMonitor());
		String content = """
				Manifest-Version: 1.0
				Bundle-ManifestVersion: 2
				Bundle-Name: Graph Test
				Bundle-SymbolicName: %s
				Bundle-Version: 1.0.0.qualifier
				""".formatted(name) + headers;
		project.getFile("META-INF/MANIFEST.MF").create(
				new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)), false, new NullProgressMonitor());
		TestFixture.build(project);
	}
}
