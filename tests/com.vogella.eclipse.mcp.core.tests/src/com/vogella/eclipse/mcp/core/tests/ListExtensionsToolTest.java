package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IProjectDescription;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ListExtensionsToolTest {

	private static final String TOOL = "eclipse_list_extensions";

	private final TestFixture fixture = new TestFixture();

	@AfterEach
	void deleteTestProjects() throws Exception {
		fixture.dispose();
	}

	@Test
	@SuppressWarnings("unchecked")
	void countsContributionsAndFlagsClassesThatDoNotExist() throws Exception {
		IJavaProject javaProject = fixture.createJavaProject("mcp.extensions.sample");
		TestFixture.addType(javaProject, "mcp.extensions.sample", "Present",
				"package mcp.extensions.sample;\npublic class Present {}\n");
		IProject project = javaProject.getProject();
		IProjectDescription description = project.getDescription();
		description.setNatureIds(new String[] { JavaCore.NATURE_ID, "org.eclipse.pde.PluginNature" });
		project.setDescription(description, new NullProgressMonitor());
		IFolder folder = project.getFolder("META-INF");
		folder.create(false, true, new NullProgressMonitor());
		write(project, "META-INF/MANIFEST.MF", """
				Manifest-Version: 1.0
				Bundle-ManifestVersion: 2
				Bundle-Name: Extensions Test
				Bundle-SymbolicName: mcp.extensions.sample;singleton:=true
				Bundle-Version: 1.0.0.qualifier
				""");
		write(project, "plugin.xml", """
				<?xml version="1.0" encoding="UTF-8"?>
				<?eclipse version="3.4"?>
				<plugin>
				   <extension-point id="things" name="Things"/>
				   <extension point="mcp.extensions.sample.things">
				      <thing class="mcp.extensions.sample.Present"/>
				      <thing class="mcp.extensions.sample.Missing:data"/>
				   </extension>
				   <extension point="org.eclipse.core.runtime.adapters">
				      <factory class="mcp.extensions.sample.Present" adaptableType="java.lang.Object"/>
				   </extension>
				</plugin>
				""");
		TestFixture.build(project);

		Map<String, Object> result = TestFixture.callAndParse(TOOL, Map.of("namePattern", "mcp.extensions.*"));

		assertEquals(Integer.valueOf(1), result.get("bundles"), result.toString());
		List<Map<String, Object>> points = (List<Map<String, Object>>) result.get("extensionPoints");
		assertEquals("mcp.extensions.sample.things", points.get(0).get("id"), result.toString());
		Map<String, Object> byPoint = (Map<String, Object>) result.get("byPoint");
		assertEquals(Map.of("bundles", Integer.valueOf(1), "elements", Integer.valueOf(2)),
				byPoint.get("mcp.extensions.sample.things"), result.toString());
		assertEquals(List.of(Map.of("bundle", "mcp.extensions.sample", "point", "mcp.extensions.sample.things",
				"element", "thing", "class", "mcp.extensions.sample.Missing")), result.get("missingClasses"),
				result.toString());
		assertFalse(result.containsKey("elements"), "elements only on request: " + result);

		Map<String, Object> filtered = TestFixture.callAndParse(TOOL, Map.of("namePattern", "mcp.extensions.*",
				"point", "org.eclipse.core.*", "includeElements", Boolean.TRUE));
		List<Map<String, Object>> elements = (List<Map<String, Object>>) filtered.get("elements");
		assertEquals(1, elements.size(), filtered.toString());
		assertEquals("java.lang.Object",
				((Map<String, Object>) elements.get(0).get("attributes")).get("adaptableType"), filtered.toString());
		assertTrue(((List<Object>) filtered.get("missingClasses")).isEmpty(), filtered.toString());
	}

	private static void write(IProject project, String path, String content) throws Exception {
		project.getFile(path).create(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)), false,
				new NullProgressMonitor());
	}
}
