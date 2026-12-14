package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunchConfiguration;
import org.eclipse.debug.core.ILaunchConfigurationWorkingCopy;
import org.eclipse.debug.core.ILaunchManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.ide.internal.LaunchShortcutTool;

class LaunchConfigurationEditTest {

	private static final String PROJECT = "mcp.launch.edit";

	private static final String ECLIPSE_APPLICATION = "org.eclipse.pde.ui.RuntimeWorkbench";

	private final TestFixture fixture = new TestFixture();

	private final String name = "mcp-edit-" + System.nanoTime();

	@AfterEach
	void cleanUp() throws Exception {
		for (ILaunchConfiguration configuration : named()) {
			configuration.delete();
		}
		fixture.dispose();
	}

	@Test
	void anyAttributeCanBeSetAndRemoved() throws Exception {
		save(Map.of("attributes",
				Map.of("text", "a", "flag", Boolean.TRUE, "number", Long.valueOf(7), "list", List.of("b", "a"), "map",
						Map.of("k", "v")),
				"stringSets", Map.of("set", List.of("x", "y"))));
		ILaunchConfiguration saved = named().get(0);
		assertEquals("a", saved.getAttribute("text", ""));
		assertTrue(saved.getAttribute("flag", false));
		assertEquals(7, saved.getAttribute("number", 0));
		assertEquals(List.of("b", "a"), saved.getAttribute("list", List.<String>of()));
		assertEquals(Map.of("k", "v"), saved.getAttribute("map", Map.<String, String>of()));
		assertEquals(Set.of("x", "y"), saved.getAttribute("set", Set.<String>of()));

		Map<String, Object> changed = save(
				Map.of("attributes", Map.of("set", List.of("z")), "removeAttributes", List.of("text", "absent")));
		assertEquals(List.of("text"), changed.get("removed"), String.valueOf(changed));
		assertEquals("a", ((Map<?, ?>) changed.get("previous")).get("text"), String.valueOf(changed));
		saved = named().get(0);
		assertFalse(saved.hasAttribute("text"));
		assertEquals(Set.of("z"), saved.getAttribute("set", Set.<String>of()));
		assertTrue(saved.getAttribute("flag", false));
	}

	@Test
	void unusableAttributesAreRefused() {
		assertThrows(McpToolException.class, () -> save(Map.of("attributes", Map.of("ratio", Double.valueOf(1.5)))));
		assertThrows(McpToolException.class, () -> save(Map.of("attributes", Map.of("list", List.of(Boolean.TRUE)))));
		assertThrows(McpToolException.class,
				() -> save(Map.of("attributes", Map.of("a", "b"), "removeAttributes", List.of("a"))));
		assertThrows(McpToolException.class, () -> save(
				Map.of("mainType", "a.B", "removeAttributes", List.of("org.eclipse.jdt.launching.MAIN_TYPE"))));
	}

	@Test
	void deletingIsADryRunByDefault() throws Exception {
		save(Map.of());
		Map<String, Object> dry = TestFixture.callAndParse("eclipse_delete_launch_configuration", Map.of("name", name));
		assertEquals(Boolean.TRUE, dry.get("dryRun"), String.valueOf(dry));
		assertEquals(1, named().size());

		TestFixture.callAndParse("eclipse_delete_launch_configuration", Map.of("name", name, "dryRun", Boolean.FALSE));
		assertEquals(0, named().size());
	}

	@Test
	void aConfigurationWhoseFileIsGoneCanStillBeDeleted() throws Exception {
		save(Map.of());
		File file = DebugPlugin.getDefault().getStateLocation().append(".launches").append(name + ".launch").toFile();
		Files.delete(file.toPath());
		assertEquals(1, named().size());

		Map<String, Object> deleted = TestFixture.callAndParse("eclipse_delete_launch_configuration",
				Map.of("name", name, "dryRun", Boolean.FALSE));
		assertEquals(Boolean.TRUE, deleted.get("fileMissing"), String.valueOf(deleted));
		assertEquals(0, named().size());
		assertFalse(file.exists());
	}

	@Test
	void sameNamedConfigurationsNeedAChoice() throws Exception {
		fixture.createProject(PROJECT);
		save(Map.of());
		save(Map.of("project", PROJECT, "storage", "project"));
		McpToolException refused = assertThrows(McpToolException.class, () -> TestFixture
				.call("eclipse_delete_launch_configuration", Map.of("name", name, "dryRun", Boolean.FALSE)));
		assertTrue(refused.getMessage().contains("storage"), refused.getMessage());

		TestFixture.callAndParse("eclipse_delete_launch_configuration",
				Map.of("name", name, "project", PROJECT, "dryRun", Boolean.FALSE));
		assertEquals(1, named().size());
		assertTrue(named().get(0).isLocal());
	}

	@Test
	void withoutAStorageTheConfigurationStoredInAProjectIsUpdatedAndKeepsItsType() throws Exception {
		fixture.createProject(PROJECT);
		save(Map.of("project", PROJECT, "storage", "project", "type", ECLIPSE_APPLICATION));

		Map<String, Object> updated = save(Map.of("vmArguments", "-Dupdated=true"));

		assertEquals("update", updated.get("action"), String.valueOf(updated));
		assertEquals("project", updated.get("storage"), String.valueOf(updated));
		assertEquals(1, named().size());
		ILaunchConfiguration saved = named().get(0);
		assertEquals(ECLIPSE_APPLICATION, saved.getType().getIdentifier());
		assertFalse(saved.isLocal());
		assertEquals("-Dupdated=true", saved.getAttribute("org.eclipse.jdt.launching.VM_ARGUMENTS", ""));
	}

	@Test
	void withoutAStorageSeveralSameNamedConfigurationsAreRefused() throws Exception {
		fixture.createProject(PROJECT);
		save(Map.of());
		save(Map.of("project", PROJECT, "storage", "project"));

		McpToolException refused = assertThrows(McpToolException.class, () -> save(Map.of("vmArguments", "-Dx")));

		assertTrue(refused.getMessage().contains("storage"), refused.getMessage());
		assertEquals(2, named().size());
	}

	@Test
	void anUnknownStorageIsRefused() {
		assertThrows(McpToolException.class, () -> save(Map.of("storage", "Project")));
	}

	@Test
	void withoutAStorageAReplacedConfigurationStaysInItsProject() throws Exception {
		IProject project = fixture.createProject(PROJECT);
		save(Map.of("project", PROJECT, "storage", "project", "type", ECLIPSE_APPLICATION));

		Map<String, Object> replaced = save(
				Map.of("type", "org.eclipse.jdt.launching.localJavaApplication", "allowTypeChange", Boolean.TRUE));

		assertEquals("replace", replaced.get("action"), String.valueOf(replaced));
		assertEquals(1, named().size());
		ILaunchConfiguration saved = named().get(0);
		assertFalse(saved.isLocal());
		assertEquals(project, saved.getFile().getProject());
	}

	@Test
	void recreatingFromAProductFindsTheConfigurationsMadeFromIt() throws Exception {
		IProject project = fixture.createProject(PROJECT);
		IFile product = project.getFile("app.product");
		product.create(new ByteArrayInputStream(new byte[0]), true, null);
		ILaunchManager manager = DebugPlugin.getDefault().getLaunchManager();
		ILaunchConfigurationWorkingCopy copy = manager.getLaunchConfigurationType(ECLIPSE_APPLICATION)
				.newInstance(null, name);
		copy.setAttribute("productFile", product.getFullPath().toOSString());
		copy.doSave();

		assertEquals(named(), LaunchShortcutTool.productConfigurations(manager, product));
		assertEquals(List.of(), LaunchShortcutTool.productConfigurations(manager, project.getFile("other.product")));
	}

	private Map<String, Object> save(Map<String, Object> extra) throws Exception {
		Map<String, Object> arguments = new HashMap<>(extra);
		arguments.put("name", name);
		arguments.put("dryRun", Boolean.FALSE);
		return TestFixture.callAndParse("eclipse_save_launch_configuration", arguments);
	}

	private List<ILaunchConfiguration> named() throws Exception {
		List<ILaunchConfiguration> result = new ArrayList<>();
		for (ILaunchConfiguration configuration : DebugPlugin.getDefault().getLaunchManager()
				.getLaunchConfigurations()) {
			if (configuration.getName().equals(name)) {
				result.add(configuration);
			}
		}
		return result;
	}
}
