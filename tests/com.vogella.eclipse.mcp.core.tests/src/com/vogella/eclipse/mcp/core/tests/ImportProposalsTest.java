package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.ui.internal.wizards.datatransfer.SmartImportJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.vogella.eclipse.mcp.ide.internal.ImportProjectTool;

/** Which directories eclipse_import_project finds. */
@SuppressWarnings("restriction")
class ImportProposalsTest {

	@TempDir
	Path directory;

	@Test
	void aProjectBelowADotFolderIsFoundWhenAskedFor() throws Exception {
		Path worktree = projectIn(directory.resolve(".claude/worktrees/feature"));
		Path nested = projectIn(worktree.resolve("nested"));
		projectIn(worktree.resolve(".hidden/other"));

		assertEquals(Set.of(worktree.toFile(), nested.toFile()), found(worktree));
	}

	@Test
	void aDotFolderBelowTheLocationIsSkipped() throws Exception {
		Path project = projectIn(directory.resolve("project"));
		projectIn(project.resolve(".claude/worktrees/feature"));

		assertEquals(Set.of(project.toFile()), found(project));
	}

	@Test
	void aLinkIntoADotFolderIsFollowed() throws Exception {
		assumeTrue(File.separatorChar == '/', "links need a privilege on Windows");
		Path worktree = projectIn(directory.resolve(".claude/worktrees/feature"));
		projectIn(worktree.resolve("nested"));
		projectIn(worktree.resolve(".hidden/other"));
		Path link = Files.createSymbolicLink(directory.resolve("link"), worktree);

		assertEquals(Set.of(link.toFile(), link.resolve("nested").toFile()), found(link));
	}

	private static Set<File> found(Path location) {
		SmartImportJob job = new SmartImportJob(location.toFile(), Set.of(), false, true);
		return ImportProjectTool.proposals(job, location.toFile(), new NullProgressMonitor()).keySet();
	}

	private static Path projectIn(Path location) throws Exception {
		Files.createDirectories(location);
		Files.writeString(location.resolve(".project"), """
				<?xml version="1.0" encoding="UTF-8"?>
				<projectDescription>
					<name>%s</name>
				</projectDescription>
				""".formatted(location.getFileName()));
		return location;
	}
}
