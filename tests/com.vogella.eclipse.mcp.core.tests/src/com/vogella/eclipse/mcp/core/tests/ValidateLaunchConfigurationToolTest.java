package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IProjectDescription;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunchConfiguration;
import org.eclipse.debug.core.ILaunchConfigurationWorkingCopy;
import org.eclipse.jdt.core.JavaCore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@SuppressWarnings("unchecked")
class ValidateLaunchConfigurationToolTest {

	private static final String TOOL = "eclipse_validate_launch_configuration";

	private static final String OSGI = "org.eclipse.pde.ui.EquinoxLauncher";

	private static final String APPLICATION = "org.eclipse.pde.ui.RuntimeWorkbench";

	private static final String SERVER = "mcp.validate.server";

	private static final String API = "mcp.validate.api";

	private final TestFixture fixture = new TestFixture();

	private final List<ILaunchConfiguration> created = new ArrayList<>();

	@BeforeEach
	void createPlugins() throws Exception {
		createPlugin(API, "Export-Package: mcp.validate.api\n");
		createPlugin(SERVER, "Import-Package: java.lang,mcp.validate.api\nRequire-Bundle: mcp.validate.nowhere\n");
	}

	@AfterEach
	void cleanUp() throws Exception {
		for (ILaunchConfiguration configuration : created) {
			configuration.delete();
		}
		fixture.dispose();
	}

	@Test
	void anOsgiLaunchWithoutTheFrameworkFailsAsConfiguredAndSaysWhatTheLaunchAdds() throws Exception {
		String name = save(OSGI, false, Set.of(SERVER, API), Set.of());

		Map<String, Object> configuration = validate(name);

		assertEquals(Boolean.FALSE, configuration.get("resolves"), configuration.toString());
		assertTrue(rootCauses(configuration).contains("Import-Package: java.lang"), configuration.toString());
		assertEquals(List.of("org.eclipse.osgi"), configuration.get("addedAtLaunch"), configuration.toString());
		Map<String, Object> atLaunch = (Map<String, Object>) configuration.get("atLaunch");
		assertTrue(!rootCauses(atLaunch).contains("java.lang"), atLaunch.toString());
		assertTrue(rootCauses(atLaunch).contains("mcp.validate.nowhere"), atLaunch.toString());
	}

	@Test
	void missingConstraintsAreReportedWithTheBundlesThatCouldSatisfyThem() throws Exception {
		String name = save(OSGI, false, Set.of(SERVER), Set.of("org.eclipse.osgi", "mcp.validate.gone"));

		Map<String, Object> configuration = validate(name);

		assertEquals(Boolean.FALSE, configuration.get("resolves"), configuration.toString());
		Map<String, Object> unresolved = ((List<Map<String, Object>>) configuration.get("unresolved")).get(0);
		assertEquals(SERVER, unresolved.get("bundle"), configuration.toString());
		assertTrue(unresolved.get("constraints").toString().contains("mcp.validate"), unresolved.toString());
		assertTrue(rootCauses(configuration).contains("mcp.validate.api"), configuration.toString());
		Map<String, Object> api = ((List<Map<String, Object>>) configuration.get("rootCauses")).stream()
				.filter(cause -> cause.get("constraint").toString().contains("mcp.validate.api")).findFirst()
				.orElseThrow();
		assertEquals(List.of(API), api.get("providedBy"), api.toString());
		assertEquals("[{id=mcp.validate.gone, configuredAs=target}]", configuration.get("missingBundles").toString());
	}

	@Test
	void automaticAddPullsInTheWorkspaceBundles() throws Exception {
		String name = save(OSGI, true, Set.of(), Set.of("org.eclipse.osgi"));

		Map<String, Object> configuration = validate(name);

		assertEquals(Boolean.TRUE, configuration.get("automaticAdd"), configuration.toString());
		List<String> added = (List<String>) configuration.get("addedByAutomaticAdd");
		assertTrue(added.containsAll(List.of(API, SERVER)), configuration.toString());
	}

	@Test
	void anEclipseApplicationIsValidatedAndListsAreCapped() throws Exception {
		String name = save(APPLICATION, false, Set.of(SERVER), Set.of("mcp.validate.gone", "mcp.validate.lost"));

		Map<String, Object> result = TestFixture.callAndParse(TOOL, Map.of("name", name, "maxResults", 1));
		Map<String, Object> configuration = ((List<Map<String, Object>>) result.get("configurations")).get(0);

		assertEquals("Eclipse Application", configuration.get("type"), result.toString());
		assertEquals(Boolean.FALSE, configuration.get("resolves"), result.toString());
		assertEquals(Integer.valueOf(2), configuration.get("missingBundlesTotal"), result.toString());
		assertEquals(Boolean.TRUE, configuration.get("missingBundlesTruncated"), result.toString());
		assertEquals(1, ((List<?>) configuration.get("missingBundles")).size(), result.toString());
	}

	@Test
	void withoutANameEveryConfigurationIsListed() throws Exception {
		save(OSGI, false, Set.of(API), Set.of("org.eclipse.osgi"));
		save(APPLICATION, false, Set.of(API), Set.of());

		Map<String, Object> result = TestFixture.callAndParse(TOOL, Map.of("maxResults", 1));

		assertTrue((Integer) result.get("total") >= 2, result.toString());
		assertEquals(Boolean.TRUE, result.get("truncated"), result.toString());
		assertEquals(1, ((List<?>) result.get("configurations")).size(), result.toString());
	}

	@Test
	void otherNamesAndTypesAreRefused() throws Exception {
		TestFixture.assertRefused(TestFixture.call(TOOL, Map.of("name", "mcp-no-such-configuration")),
				"no launch configuration");
		String java = save("org.eclipse.jdt.launching.localJavaApplication", false, Set.of(), Set.of());
		TestFixture.assertRefused(TestFixture.call(TOOL, Map.of("name", java)), "only Eclipse Application");
	}

	private static Map<String, Object> validate(String name) throws Exception {
		Map<String, Object> result = TestFixture.callAndParse(TOOL, Map.of("name", name));
		return ((List<Map<String, Object>>) result.get("configurations")).get(0);
	}

	private static String rootCauses(Map<String, Object> json) {
		return ((List<Map<String, Object>>) json.get("rootCauses")).stream()
				.map(cause -> cause.get("constraint").toString()).toList().toString();
	}

	private String save(String type, boolean automaticAdd, Set<String> workspace, Set<String> target)
			throws Exception {
		String name = "mcp-validate-" + System.nanoTime();
		ILaunchConfigurationWorkingCopy copy = DebugPlugin.getDefault().getLaunchManager()
				.getLaunchConfigurationType(type).newInstance(null, name);
		copy.setAttribute("default", false);
		copy.setAttribute("automaticAdd", automaticAdd);
		copy.setAttribute("automaticIncludeRequirements", false);
		copy.setAttribute("selected_workspace_bundles", Set.copyOf(workspace.stream()
				.map(id -> id + "@default:default").toList()));
		copy.setAttribute("selected_target_bundles", Set.copyOf(target.stream()
				.map(id -> id + "@default:default").toList()));
		created.add(copy.doSave());
		return name;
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
				Bundle-Name: Validate Test
				Bundle-SymbolicName: %s
				Bundle-Version: 1.0.0.qualifier
				%s""".formatted(name, headers);
		project.getFile("META-INF/MANIFEST.MF").create(
				new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)), false, new NullProgressMonitor());
		TestFixture.build(project);
	}
}
