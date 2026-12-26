package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.core.resources.IFile;
import org.eclipse.jdt.core.IJavaProject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.McpToolResult;

class RenameToolTest {

	private static final String TOOL = "eclipse_rename";

	private static final String PROJECT = "mcp-rename-test";

	private final TestFixture fixture = new TestFixture();

	@AfterEach
	void deleteTestProjects() throws Exception {
		fixture.dispose();
	}

	private IJavaProject withTypes() throws Exception {
		IJavaProject project = fixture.createJavaProject(PROJECT);
		TestFixture.addType(project, "sample", "Target", """
				package sample;
				public class Target {
					public int counter;
					public void greet() {
					}
					public void overloaded() {
					}
					public void overloaded(int times) {
					}
				}
				""");
		TestFixture.addType(project, "sample", "User", """
				package sample;
				public class User {
					void use() {
						Target target = new Target();
						target.greet();
						target.counter = 1;
					}
				}
				""");
		TestFixture.build(project.getProject());
		return project;
	}

	@Test
	void aDryRunListsTheAffectedFilesAndWritesNothing() throws Exception {
		IJavaProject project = withTypes();

		Map<String, Object> result = TestFixture.callAndParse(TOOL,
				Map.of("typeName", "sample.Target", "newName", "Renamed", "project", PROJECT));

		assertEquals(Boolean.TRUE, result.get("dryRun"));
		assertEquals(Boolean.FALSE, result.get("applied"));
		@SuppressWarnings("unchecked")
		List<String> files = (List<String>) result.get("affectedFiles");
		assertTrue(files.stream().anyMatch(f -> f.endsWith("Target.java")), files.toString());
		assertTrue(files.stream().anyMatch(f -> f.endsWith("User.java")),
				"the referencing file must be listed: " + files);
		assertTrue(project.getProject().getFile("src/sample/Target.java").exists(),
				"a dry run must not rename the file");
	}

	@Test
	void renamesATypeAndItsReferences() throws Exception {
		IJavaProject project = withTypes();

		Map<String, Object> result = TestFixture.callAndParse(TOOL, Map.of("typeName", "sample.Target", "newName",
				"Renamed", "project", PROJECT, "dryRun", Boolean.FALSE));

		assertEquals(Boolean.TRUE, result.get("applied"));
		assertTrue(project.getProject().getFile("src/sample/Renamed.java").exists(), "the file should have moved");
		assertFalse(project.getProject().getFile("src/sample/Target.java").exists());
		String user = TestFixture.read(project.getProject().getFile("src/sample/User.java"));
		assertTrue(user.contains("Renamed target = new Renamed()"), user);
	}

	@Test
	void movesATypeToANewPackageWithItsReferences() throws Exception {
		IJavaProject project = withTypes();
		IFile pluginXml = project.getProject().getFile("plugin.xml");
		pluginXml.create(new ByteArrayInputStream("<plugin><view class=\"sample.Target\"/></plugin>".getBytes()), true, null);
		IFile model = project.getProject().getFile("Application.e4xmi");
		model.create(new ByteArrayInputStream("<a uri=\"bundleclass://b/sample.Target\"/>".getBytes()), true, null);
		Map<String, Object> arguments = Map.of("typeName", "sample.Target", "targetPackage", "other.place", "project",
				PROJECT);

		Map<String, Object> dry = TestFixture.callAndParse(TOOL, arguments);
		assertEquals(Boolean.TRUE, dry.get("createsPackage"), dry.toString());
		assertFalse(project.getProject().getFolder("src/other").exists(), "a dry run must not create the package");

		Map<String, Object> wet = new HashMap<>(arguments);
		wet.put("dryRun", Boolean.FALSE);
		Map<String, Object> result = TestFixture.callAndParse(TOOL, wet);

		assertEquals(Boolean.TRUE, result.get("applied"), result.toString());
		assertTrue(TestFixture.read(project.getProject().getFile("src/other/place/Target.java"))
				.contains("package other.place;"));
		assertFalse(project.getProject().getFile("src/sample/Target.java").exists());
		String user = TestFixture.read(project.getProject().getFile("src/sample/User.java"));
		assertTrue(user.contains("import other.place.Target;"), user);
		assertTrue(TestFixture.read(pluginXml).contains("\"other.place.Target\""), TestFixture.read(pluginXml));
		assertTrue(TestFixture.read(model).contains("b/other.place.Target\""), TestFixture.read(model));
	}

	@Test
	void aSecondaryTypeIsNotMovedWithItsFile() throws Exception {
		IJavaProject project = withTypes();
		TestFixture.addType(project, "sample", "Primary", "package sample; public class Primary { } class Secondary { }");

		TestFixture.assertRefused(TestFixture.call(TOOL, Map.of("typeName", "sample.Secondary", "targetPackage", "other",
				"project", PROJECT)), "is declared in Primary.java");
		assertEquals(List.of("Secondary"), TestFixture.callAndParse(TOOL, Map.of("typeName", "sample.Primary",
				"targetPackage", "other", "project", PROJECT)).get("movesWithIt"));
	}

	@Test
	void aMoveThatEmptiesAnExportedPackageSaysSo() throws Exception {
		IJavaProject project = withTypes();
		TestFixture.addType(project, "lonely", "Only", "package lonely; public class Only { }");
		project.getProject().getFolder("META-INF").create(true, true, null);
		project.getProject().getFile("META-INF/MANIFEST.MF").create(new ByteArrayInputStream(
				"Manifest-Version: 1.0\nBundle-ManifestVersion: 2\nBundle-SymbolicName: x\nExport-Package: lonely\n".getBytes()),
				true, null);

		Map<String, Object> result = TestFixture.callAndParse(TOOL,
				Map.of("typeName", "lonely.Only", "targetPackage", "brand.fresh", "project", PROJECT));
		assertTrue(String.valueOf(result.get("packageBecomesEmpty")).contains("lonely"), result.toString());
	}

	@Test
	void aDryRunRefusesAnInvalidPackageName() throws Exception {
		withTypes();

		TestFixture.assertRefused(TestFixture.call(TOOL, Map.of("typeName", "sample.Target", "targetPackage",
				"other..place", "project", PROJECT)), "no valid package name");
	}

	@Test
	void aMoveNeverOverwritesATypeOfTheSameName() throws Exception {
		IJavaProject project = withTypes();
		TestFixture.addType(project, "taken", "Target", "package taken; public class Target { }");

		McpToolResult result = TestFixture.call(TOOL, Map.of("typeName", "sample.Target", "targetPackage", "taken",
				"project", PROJECT, "dryRun", Boolean.FALSE));

		TestFixture.assertRefused(result, "already holds Target.java");
		assertTrue(project.getProject().getFile("src/sample/Target.java").exists());
		assertEquals("package taken; public class Target { }",
				TestFixture.read(project.getProject().getFile("src/taken/Target.java")).strip());
	}

	@Test
	void renamesAMethodAndItsCallers() throws Exception {
		IJavaProject project = withTypes();

		TestFixture.callAndParse(TOOL, Map.of("typeName", "sample.Target", "memberName", "greet", "newName", "welcome",
				"project", PROJECT, "dryRun", Boolean.FALSE));

		String user = TestFixture.read(project.getProject().getFile("src/sample/User.java"));
		assertTrue(user.contains("target.welcome()"), user);
	}

	@Test
	void renamesAFieldAndItsAccesses() throws Exception {
		IJavaProject project = withTypes();

		TestFixture.callAndParse(TOOL, Map.of("typeName", "sample.Target", "memberName", "counter", "newName", "count",
				"project", PROJECT, "dryRun", Boolean.FALSE));

		String user = TestFixture.read(project.getProject().getFile("src/sample/User.java"));
		assertTrue(user.contains("target.count = 1"), user);
	}

	@Test
	void refusesAnOverloadedMethodRatherThanGuessing() throws Exception {
		withTypes();

		McpToolResult result = TestFixture.call(TOOL, Map.of("typeName", "sample.Target", "memberName", "overloaded",
				"newName", "renamed", "project", PROJECT));

		assertTrue(result.isError());
		assertTrue(result.text().contains("ambiguous"), result.text());
	}

	@Test
	void refusesARenameThatWouldCollide() throws Exception {
		withTypes();

		McpToolResult result = TestFixture.call(TOOL,
				Map.of("typeName", "sample.Target", "newName", "User", "project", PROJECT, "dryRun", Boolean.FALSE));

		assertTrue(result.isError(), result.text());
		assertTrue(result.text().startsWith("Refused:"), result.text());
	}

	@Test
	void refusesAnInvalidJavaName() throws Exception {
		withTypes();

		McpToolResult result = TestFixture.call(TOOL,
				Map.of("typeName", "sample.Target", "newName", "not a name", "project", PROJECT));

		assertTrue(result.isError(), result.text());
	}

	@Test
	void refusesABinaryTypeInsteadOfDyingOnIt() throws Exception {
		withTypes();

		// a class file has no compilation unit, and RenameTypeProcessor dereferences it
		// without checking, so this used to come back as a raw NullPointerException
		McpToolResult result = TestFixture.call(TOOL, Map.of("typeName", "java.lang.String", "newName", "Text"));

		assertTrue(result.isError());
		assertTrue(result.text().contains("binary type"), result.text());
		assertTrue(result.text().contains("project"), result.text());
	}

	@Test
	void prefersASourceTypeOverACompiledOne() throws Exception {
		IJavaProject project = withTypes();
		// the project's own output folder holds Target.class after the build
		assertTrue(project.getProject().getFolder("bin").exists());

		Map<String, Object> result = TestFixture.callAndParse(TOOL,
				Map.of("typeName", "sample.Target", "newName", "Renamed"));

		assertEquals(Boolean.FALSE, result.get("applied"));
		@SuppressWarnings("unchecked")
		List<String> files = (List<String>) result.get("affectedFiles");
		assertTrue(files.stream().anyMatch(f -> f.endsWith("Target.java")), files.toString());
	}

	@Test
	void rejectsAnUnknownType() throws Exception {
		withTypes();

		McpToolResult result = TestFixture.call(TOOL,
				Map.of("typeName", "sample.NoSuchType", "newName", "X", "project", PROJECT));

		assertTrue(result.isError());
		assertTrue(result.text().contains("NoSuchType"), result.text());
	}
}
