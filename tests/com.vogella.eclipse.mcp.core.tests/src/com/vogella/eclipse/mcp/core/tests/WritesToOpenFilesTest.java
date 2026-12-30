package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.eclipse.core.resources.IFile;
import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The Java tools that write, on a file that is a working copy, as every file open in an editor is. */
class WritesToOpenFilesTest {

	private static final String PROJECT = "mcp-open-file-test";

	private final TestFixture fixture = new TestFixture();

	private IJavaProject project;

	private IFile file;

	private ICompilationUnit unit;

	@BeforeEach
	void openTheFile() throws Exception {
		project = fixture.createJavaProject(PROJECT);
		TestFixture.addType(project, "example", "Open",
				"package example;\n\nimport java.util.List;\n\npublic class Open {\nint a;\nint unused;\n}\n");
		file = project.getProject().getFile("src/example/Open.java");
		unit = (ICompilationUnit) JavaCore.create(file);
		unit.becomeWorkingCopy(null);
	}

	@AfterEach
	void closeTheFile() throws Exception {
		unit.discardWorkingCopy();
		fixture.dispose();
	}

	@Test
	void formattingReachesTheFile() throws Exception {
		Map<String, Object> result = TestFixture.callAndParse("eclipse_format", Map.of("path", path()));

		assertEquals(Boolean.TRUE, result.get("changed"));
		assertTrue(TestFixture.read(file).contains("\tint a;"), TestFixture.read(file));
	}

	@Test
	void removingImportsAndMembersReachesTheFile() throws Exception {
		TestFixture.callAndParse("eclipse_remove_unused_imports", Map.of("path", path(), "dryRun", Boolean.FALSE));
		assertFalse(TestFixture.read(file).contains("import"), TestFixture.read(file));

		TestFixture.callAndParse("eclipse_delete", Map.of("typeName", "example.Open", "memberName", "unused", "dryRun",
				Boolean.FALSE, "force", Boolean.TRUE));
		assertFalse(TestFixture.read(file).contains("unused"), TestFixture.read(file));
	}

	@Test
	void editsTheUserDidNotSaveStayUnsaved() throws Exception {
		unit.getBuffer().append("// typing\n");

		Map<String, Object> result = TestFixture.callAndParse("eclipse_format", Map.of("path", path()));

		assertEquals(Boolean.FALSE, result.get("saved"), "got " + result);
		assertFalse(TestFixture.read(file).contains("typing"));
		assertTrue(unit.getSource().contains("\tint a;"));
	}

	@Test
	void aFileCreatedOutsideTheIdeIsFound() throws Exception {
		Path created = file.getLocation().toPath().resolveSibling("Fresh.java");
		Files.writeString(created, "package example;\nimport java.util.Map;\nclass Fresh {}\n");

		Map<String, Object> result = TestFixture.callAndParse("eclipse_remove_unused_imports",
				Map.of("path", "/" + PROJECT + "/src/example/Fresh.java"));

		assertEquals(Integer.valueOf(1), result.get("unusedImports"), "got " + result);
	}

	private String path() {
		return file.getFullPath().toString();
	}
}
