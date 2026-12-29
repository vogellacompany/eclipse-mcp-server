package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IProjectDescription;
import org.eclipse.core.resources.IWorkspace;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.ui.internal.wizards.datatransfer.SmartImportJob;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.vogella.eclipse.mcp.ide.internal.ImportProjectTool;

/**
 * Every entry of an eclipse_import_project answer is named, so a caller can find a project by name.
 */
@SuppressWarnings("restriction")
class ImportProjectNamesTest {

	@TempDir
	Path directory;

	private IProject project;

	@AfterEach
	void delete() throws Exception {
		if (project != null && project.exists()) {
			project.delete(false, true, null);
		}
	}

	@Test
	void anImportedProjectIsNamedAfterItselfAndFoundByItsLocation() throws Exception {
		IWorkspace workspace = ResourcesPlugin.getWorkspace();
		project = workspace.getRoot().getProject("mcp-import-named");
		IProjectDescription description = workspace.newProjectDescription(project.getName());
		description.setLocation(IPath.fromPath(directory));
		project.create(description, null);

		File location = directory.toFile();
		IProject found = ImportProjectTool.projectAt(List.of(project), location);

		assertSame(project, found);
		assertEquals("mcp-import-named", ImportProjectTool.nameOf(location, found));
	}

	@Test
	void aDirectoryNotYetImportedIsNamedFromItsDotProject() throws Exception {
		Files.writeString(directory.resolve(".project"), """
				<?xml version="1.0" encoding="UTF-8"?>
				<projectDescription>
					<name>com.example.described</name>
					<comment></comment>
					<projects></projects>
					<buildSpec></buildSpec>
					<natures></natures>
				</projectDescription>
				""");

		assertEquals("com.example.described", ImportProjectTool.nameOf(directory.toFile(), null));
	}

	@Test
	void aDirectoryWithoutDotProjectHasNoNameUntilItIsImported() {
		assertNull(ImportProjectTool.nameOf(directory.toFile(), null));
		assertEquals(List.of(), ImportProjectTool.missingNatures(directory.toFile()));
	}

	@Test
	void aNameTakenByAnotherProjectIsReportedWithItsLocation() throws Exception {
		project = ResourcesPlugin.getWorkspace().getRoot().getProject("mcp-import-taken");
		project.create(null);
		Files.writeString(directory.resolve(".project"),
				"<projectDescription><name>mcp-import-taken</name></projectDescription>");

		assertEquals(project.getLocation(), ImportProjectTool.nameTakenBy(directory.toFile()));
		assertNull(ImportProjectTool.nameTakenBy(project.getLocation().toFile()), "its own location is no clash");

		SmartImportJob job = new SmartImportJob(directory.toFile(), Set.of(), false, true);
		job.setDirectoriesToImport(Set.of(directory.toFile()));
		job.run(new NullProgressMonitor());
		String reason = ImportProjectTool.reason(job.getErrors().values().iterator().next());
		assertTrue(reason.contains("already exists in workspace"), reason);
	}

	@Test
	void theSecondOfTwoEqualNamesInOneImportIsReported() throws Exception {
		Path first = Files.createDirectory(directory.resolve("one"));
		Path second = Files.createDirectory(directory.resolve("second"));
		for (Path each : List.of(first, second)) {
			Files.writeString(each.resolve(".project"),
					"<projectDescription><name>mcp-import-twice</name></projectDescription>");
		}

		assertEquals(Map.of(second.toFile(), first.toFile().getAbsolutePath()),
				ImportProjectTool.namesTaken(List.of(second.toFile(), first.toFile())));
	}

	@Test
	void aFolderWithoutDotProjectTakesItsOwnNameFirst() throws Exception {
		Path folder = Files.createDirectory(directory.resolve("mcp-import-folder"));
		Path named = Files.createDirectory(directory.resolve("mcp-import-folder-named"));
		Files.writeString(named.resolve(".project"),
				"<projectDescription><name>mcp-import-folder</name></projectDescription>");

		assertEquals(Map.of(named.toFile(), folder.toFile().getAbsolutePath()),
				ImportProjectTool.namesTaken(List.of(named.toFile(), folder.toFile())));
	}

	@Test
	void anImportedProjectKeepsItsNameBesideAFolderOfThatName() throws Exception {
		Path folder = Files.createDirectory(directory.resolve("mcp-import-kept"));
		Path imported = Files.createDirectory(directory.resolve("mcp-import-kept-named"));
		Files.writeString(imported.resolve(".project"),
				"<projectDescription><name>mcp-import-kept</name></projectDescription>");
		IWorkspace workspace = ResourcesPlugin.getWorkspace();
		project = workspace.getRoot().getProject("mcp-import-kept");
		IProjectDescription description = workspace.newProjectDescription(project.getName());
		description.setLocation(IPath.fromPath(imported));
		project.create(description, null);

		assertEquals(Map.of(), ImportProjectTool.namesTaken(List.of(folder.toFile(), imported.toFile())));
	}

	@Test
	void aCauseWithoutAMessageIsNamedByItsType() {
		assertEquals("Could not import\nNullPointerException",
				ImportProjectTool.reason(new IllegalStateException("Could not import", new NullPointerException())));
	}

	@Test
	void naturesNoPlugInProvidesAreReported() throws Exception {
		Files.writeString(directory.resolve(".project"), """
				<?xml version="1.0" encoding="UTF-8"?>
				<projectDescription>
					<name>com.example.natures</name>
					<natures>
						<nature>org.eclipse.jdt.core.javanature</nature>
						<nature>com.example.missingnature</nature>
					</natures>
				</projectDescription>
				""");

		assertEquals(List.of("com.example.missingnature"), ImportProjectTool.missingNatures(directory.toFile()));
	}

	@Test
	void theNoteNamesTheFeatureForAMissingGradleNature() {
		assertTrue(ImportProjectTool.missingNaturesNote(Set.of("org.eclipse.buildship.core.gradleprojectnature"))
				.contains("org.eclipse.buildship.feature.group"));
	}
}
