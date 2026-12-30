package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.McpToolResult;

/**
 * Reverting files to their HEAD content.
 * <p>
 * Run against a throw-away repository outside the workspace, which is the half
 * of the tool that needs no IDE: the workspace path writes through the workspace
 * so the discarded content lands in local history, and that cannot be exercised
 * headlessly. What is checked here is the part a caller depends on before
 * anything is destroyed, since this tool destroys uncommitted work: that the dry
 * run changes nothing, that an untracked file is refused rather than deleted,
 * that a file already matching HEAD with nothing staged is left alone, and that
 * a staged change is reset in the index too.
 */
class RevertFilesToolTest {

	private static final String NAME = "eclipse_revert_files";

	private Path directory;

	private Path tracked;

	@BeforeEach
	void createRepository() throws Exception {
		directory = Files.createTempDirectory("mcp-revert");
		tracked = directory.resolve("tracked.txt");
		try (Git git = Git.init().setDirectory(directory.toFile()).setInitialBranch("main").call()) {
			Files.writeString(tracked, "committed\n");
			git.add().addFilepattern("tracked.txt").call();
			git.commit().setMessage("first").setAuthor("Test", "test@example.com")
					.setCommitter("Test", "test@example.com").setSign(Boolean.FALSE).call();
		}
	}

	@AfterEach
	void deleteRepository() throws Exception {
		TestFixture.deleteRepository(directory);
	}

	@Test
	@SuppressWarnings("unchecked")
	void theDryRunReportsTheLossAndWritesNothing() throws Exception {
		Files.writeString(tracked, "local edit\n");

		Map<String, Object> answer = TestFixture.callAndParse(NAME,
				Map.of("paths", List.of(tracked.toString())));

		assertEquals(Boolean.TRUE, answer.get("dryRun"), "got " + answer);
		assertEquals(Integer.valueOf(1), answer.get("wouldRevert"), "got " + answer);
		Map<String, Object> file = ((List<Map<String, Object>>) answer.get("files")).get(0);
		assertEquals("wouldRevert", file.get("state"), "got " + file);
		assertEquals("local edit\n", Files.readString(tracked), "a dry run must not write");
	}

	@Test
	@SuppressWarnings("unchecked")
	void aFileNamedThroughASymlinkIsInsideTheWorkingTree() throws Exception {
		Path real = directory.toRealPath();
		Path link = real.resolveSibling(real.getFileName() + "-link");
		try {
			Files.createSymbolicLink(link, real);
		} catch (IOException | UnsupportedOperationException e) {
			assumeTrue(false, "no symbolic links here: " + e.getMessage());
		}
		try {
			Files.writeString(tracked, "local edit\n");

			Map<String, Object> answer = TestFixture.callAndParse(NAME, Map.of("paths",
					List.of(link.resolve("tracked.txt").toString()), "directory", real.toString()));

			Map<String, Object> file = ((List<Map<String, Object>>) answer.get("files")).get(0);
			assertEquals("tracked.txt", file.get("repositoryPath"), "got " + file);

			Files.delete(tracked);
			Map<String, Object> deleted = ((List<Map<String, Object>>) TestFixture.callAndParse(NAME,
					Map.of("paths", List.of(link.resolve("tracked.txt").toString()), "directory", real.toString()))
					.get("files")).get(0);
			assertEquals("wouldRevert", deleted.get("state"), "a deleted file is put back, got " + deleted);
		} finally {
			Files.deleteIfExists(link);
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void revertingPutsTheHeadContentBack() throws Exception {
		Files.writeString(tracked, "local edit\n");

		Map<String, Object> answer = TestFixture.callAndParse(NAME,
				Map.of("paths", List.of(tracked.toString()), "dryRun", Boolean.FALSE));

		assertEquals(Integer.valueOf(1), answer.get("reverted"), "got " + answer);
		Map<String, Object> file = ((List<Map<String, Object>>) answer.get("files")).get(0);
		assertEquals("reverted", file.get("state"), "got " + file);
		assertEquals("committed\n", Files.readString(tracked), "the file has to hold what HEAD holds");
	}

	@Test
	void revertingAStagedChangeResetsTheIndexToo() throws Exception {
		Files.writeString(tracked, "staged edit\n");
		try (Git git = Git.open(directory.toFile())) {
			git.add().addFilepattern("tracked.txt").call();
		}

		TestFixture.callAndParse(NAME, Map.of("paths", List.of(tracked.toString()), "dryRun", Boolean.FALSE));

		assertEquals("committed\n", Files.readString(tracked));
		try (Git git = Git.open(directory.toFile())) {
			assertTrue(git.status().call().isClean(), "the staged change would otherwise be committed next");
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void aStagedChangeIsResetEvenWhenTheFileAlreadyMatchesHead() throws Exception {
		Files.writeString(tracked, "staged edit\n");
		try (Git git = Git.open(directory.toFile())) {
			git.add().addFilepattern("tracked.txt").call();
		}
		Files.writeString(tracked, "committed\n");

		Map<String, Object> answer = TestFixture.callAndParse(NAME,
				Map.of("paths", List.of(tracked.toString()), "dryRun", Boolean.FALSE));

		Map<String, Object> file = ((List<Map<String, Object>>) answer.get("files")).get(0);
		assertEquals("reverted", file.get("state"), "got " + file);
		assertEquals(Boolean.TRUE, file.get("unstaged"), "got " + file);
		try (Git git = Git.open(directory.toFile())) {
			assertTrue(git.status().call().isClean(), "the staged change would otherwise be committed next");
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void anUnmergedPathTakesHeadsSideAndTheMergeStaysInProgress() throws Exception {
		try (Git git = Git.open(directory.toFile())) {
			git.checkout().setCreateBranch(true).setName("side").call();
			Files.writeString(tracked, "side\n");
			git.commit().setAll(true).setMessage("side").setAuthor("Test", "test@example.com")
					.setCommitter("Test", "test@example.com").setSign(Boolean.FALSE).call();
			git.checkout().setName("main").call();
			Files.writeString(tracked, "main\n");
			git.commit().setAll(true).setMessage("main").setAuthor("Test", "test@example.com")
					.setCommitter("Test", "test@example.com").setSign(Boolean.FALSE).call();
			git.merge().include(git.getRepository().resolve("side")).call();
			assertTrue(git.status().call().getConflicting().contains("tracked.txt"), "the fixture needs a conflict");
		}

		Map<String, Object> answer = TestFixture.callAndParse(NAME,
				Map.of("paths", List.of(tracked.toString()), "dryRun", Boolean.FALSE));

		Map<String, Object> file = ((List<Map<String, Object>>) answer.get("files")).get(0);
		assertEquals("reverted", file.get("state"), "got " + file);
		assertEquals("main\n", Files.readString(tracked));
		try (Git git = Git.open(directory.toFile())) {
			assertTrue(git.status().call().getConflicting().isEmpty(), "the path no longer conflicts");
			assertTrue(git.getRepository().readMergeHeads() != null, "the merge stays in progress");
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void anUntrackedFileIsRefusedRatherThanDeleted() throws Exception {
		Path untracked = directory.resolve("untracked.txt");
		Files.writeString(untracked, "never committed\n");

		Map<String, Object> answer = TestFixture.callAndParse(NAME,
				Map.of("paths", List.of(untracked.toString()), "dryRun", Boolean.FALSE));

		Map<String, Object> file = ((List<Map<String, Object>>) answer.get("files")).get(0);
		assertEquals("refused", file.get("state"), "got " + file);
		assertTrue(String.valueOf(file.get("reason")).contains("NOT deleted"), "got " + file);
		assertTrue(Files.exists(untracked), "the file must still be there");
		assertEquals("never committed\n", Files.readString(untracked), "and must be untouched");
	}

	@Test
	@SuppressWarnings("unchecked")
	void aFileAlreadyMatchingHeadIsLeftAlone() throws Exception {
		Map<String, Object> answer = TestFixture.callAndParse(NAME,
				Map.of("paths", List.of(tracked.toString()), "dryRun", Boolean.FALSE));

		assertEquals(Integer.valueOf(0), answer.get("reverted"), "nothing to do, got " + answer);
		Map<String, Object> file = ((List<Map<String, Object>>) answer.get("files")).get(0);
		assertEquals("unchanged", file.get("state"), "got " + file);
	}

	@Test
	@SuppressWarnings("unchecked")
	void lineEndingsFollowTheCheckout() throws Exception {
		try (Git git = Git.open(directory.toFile())) {
			var config = git.getRepository().getConfig();
			config.setString("core", null, "autocrlf", "true");
			config.save();
		}
		Files.writeString(tracked, "committed\r\n");
		Map<String, Object> clean = TestFixture.callAndParse(NAME, Map.of("paths", List.of(tracked.toString())));
		assertEquals("unchanged", ((List<Map<String, Object>>) clean.get("files")).get(0).get("state"), "got " + clean);

		Files.writeString(tracked, "local edit\r\n");
		TestFixture.callAndParse(NAME, Map.of("paths", List.of(tracked.toString()), "dryRun", Boolean.FALSE));

		assertEquals("committed\r\n", Files.readString(tracked));
	}

	@Test
	void pathsIsRequired() throws Exception {
		McpToolResult result = TestFixture.call(NAME, Map.of());

		assertTrue(result.isError(), "got " + result.text());
		assertTrue(result.text().contains("paths"), "got " + result.text());
	}

	@Test
	void theDescriptionAnnouncesThatItDestroysWork() {
		String description = TestFixture.tool(NAME).getDescription();

		// the only place a model sees this before calling it
		assertTrue(description.contains("DESTROYS UNCOMMITTED WORK"), "got " + description);
		assertTrue(description.contains("DRY RUN"), "got " + description);
		assertTrue(description.contains("REFUSED BY NAME rather than deleted"), "got " + description);
	}
}
