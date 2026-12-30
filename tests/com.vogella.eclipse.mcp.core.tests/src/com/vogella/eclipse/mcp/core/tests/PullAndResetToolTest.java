package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand.ResetType;
import org.eclipse.jgit.lib.ConfigConstants;
import org.eclipse.jgit.lib.StoredConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** eclipse_pull and eclipse_reset against a throw-away remote and clone. */
class PullAndResetToolTest {

	private Path root;
	private Path remote;
	private Path clone;

	@BeforeEach
	void createRepositories() throws Exception {
		root = Files.createTempDirectory("mcp-git-pull");
		remote = root.resolve("remote");
		clone = root.resolve("clone");
		try (Git git = Git.init().setDirectory(remote.toFile()).setInitialBranch("main").call()) {
			commit(git, remote, "tracked.txt", "first\n");
		}
		try (Git git = Git.cloneRepository().setURI(remote.toUri().toString()).setDirectory(clone.toFile())
				.setNoCheckout(true).call()) {
			// The tests edit tracked files within the second of the checkout and keep their size. A global
			// core.checkStat=minimal compares whole seconds only, so such an edit would read as clean, and a
			// global core.autocrlf=true would check out CRLF where the tests compare LF content.
			StoredConfig config = git.getRepository().getConfig();
			config.setString(ConfigConstants.CONFIG_CORE_SECTION, null, ConfigConstants.CONFIG_KEY_CHECKSTAT,
					"default");
			config.setBoolean(ConfigConstants.CONFIG_CORE_SECTION, null, ConfigConstants.CONFIG_KEY_AUTOCRLF, false);
			config.save();
			git.reset().setMode(ResetType.HARD).setRef("HEAD").call();
		}
		try (Git git = Git.open(remote.toFile())) {
			commit(git, remote, "tracked.txt", "second\n");
		}
	}

	@AfterEach
	void deleteRepository() throws Exception {
		TestFixture.deleteRepository(root);
	}

	@Test
	void theDryRunChangesNothing() throws Exception {
		assertEquals("wouldUpdate", pull(Map.of()).get("status"));
		assertEquals("first\n", Files.readString(clone.resolve("tracked.txt")));
	}

	@Test
	void theCheckedOutBranchIsFastForwarded() throws Exception {
		Map<?, ?> entry = pull(Map.of("dryRun", Boolean.FALSE));

		assertEquals("updated", entry.get("status"), "got " + entry);
		assertEquals("second\n", Files.readString(clone.resolve("tracked.txt")));
		assertEquals("upToDate", pull(Map.of("dryRun", Boolean.FALSE)).get("status"));
	}

	@Test
	void aBranchThatIsNotCheckedOutIsUpdatedAndCanBeCheckedOut() throws Exception {
		try (Git git = Git.open(clone.toFile())) {
			git.checkout().setCreateBranch(true).setName("topic").call();
		}
		Files.writeString(clone.resolve("tracked.txt"), "local\n");

		Map<?, ?> refOnly = pull(Map.of("dryRun", Boolean.FALSE));
		assertEquals("updated", refOnly.get("status"), "got " + refOnly);
		assertEquals("local\n", Files.readString(clone.resolve("tracked.txt")));

		Map<?, ?> dirty = pull(Map.of("dryRun", Boolean.FALSE, "checkout", Boolean.TRUE));
		assertEquals("skipped", dirty.get("status"), "got " + dirty);

		Files.writeString(clone.resolve("tracked.txt"), "first\n");
		Map<?, ?> switched = pull(Map.of("dryRun", Boolean.FALSE, "checkout", Boolean.TRUE));
		assertEquals("checkedOut", switched.get("status"), "got " + switched);
		assertEquals("second\n", Files.readString(clone.resolve("tracked.txt")));
	}

	@Test
	void aDivergedBranchIsSkipped() throws Exception {
		try (Git git = Git.open(clone.toFile())) {
			commit(git, clone, "mine.txt", "mine\n");
		}

		Map<?, ?> entry = pull(Map.of("dryRun", Boolean.FALSE));

		assertEquals("diverged", entry.get("reason"), "got " + entry);
	}

	@Test
	void aShallowBoundaryIsNotReportedAsDiverged() throws Exception {
		try (Git git = Git.open(remote.toFile())) {
			commit(git, remote, "tracked.txt", "third\n");
		}
		try (Git git = Git.open(clone.toFile())) {
			git.fetch().call();
			String tip = git.getRepository().resolve("refs/remotes/origin/main").name();
			Files.writeString(clone.resolve(".git/shallow"), tip + "\n");
		}

		Map<?, ?> entry = pull(Map.of());

		assertTrue(String.valueOf(entry.get("reason")).startsWith("cannot determine"), "got " + entry);
	}

	@Test
	void aHardResetListsWhatIsLostAndKeepsUntrackedFiles() throws Exception {
		Files.writeString(clone.resolve("tracked.txt"), "edited\n");
		Files.writeString(clone.resolve("untracked.txt"), "mine\n");
		Map<String, Object> dry = TestFixture.callAndParse("eclipse_reset",
				Map.of("directory", clone.toString(), "mode", "hard"));
		assertEquals(List.of("tracked.txt"), ((Map<?, ?>) dry.get("uncommittedChangesLost")).get("items"), "got " + dry);
		assertEquals("edited\n", Files.readString(clone.resolve("tracked.txt")));

		TestFixture.callAndParse("eclipse_reset",
				Map.of("directory", clone.toString(), "mode", "hard", "dryRun", Boolean.FALSE));

		assertEquals("first\n", Files.readString(clone.resolve("tracked.txt")));
		assertEquals("mine\n", Files.readString(clone.resolve("untracked.txt")));
	}

	@Test
	void aHardResetOverAnUntrackedFileIsRefused() throws Exception {
		try (Git git = Git.open(clone.toFile())) {
			commit(git, clone, "added.txt", "committed\n");
			git.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef("HEAD~1").call();
			Files.writeString(clone.resolve("added.txt"), "untracked\n");
			String added = git.reflog().call().stream().map(e -> e.getNewId().name()).toList().get(1);

			TestFixture.assertRefused(TestFixture.call("eclipse_reset",
					Map.of("directory", clone.toString(), "mode", "hard", "ref", added, "dryRun", Boolean.FALSE)),
					"added.txt");
		}
		assertTrue(Files.readString(clone.resolve("added.txt")).startsWith("untracked"));
	}

	@Test
	void aNestedRepositoryIsNotTakenForTheOneAroundIt() throws Exception {
		Path nested = clone.resolve("nested");
		// as git lays out a submodule: the git directory lies inside the outer one
		Path gitDir = clone.resolve(".git/modules/nested");
		try (Git git = Git.init().setDirectory(nested.toFile()).setGitDir(gitDir.toFile()).setInitialBranch("inner").call()) {
			commit(git, nested, "inner.txt", "inner\n");
		}
		// puts the outer repository into EGit's cache first
		TestFixture.callAndParse("eclipse_get_git_status", Map.of("directory", clone.toString()));
		Files.writeString(clone.resolve("tracked.txt"), "outer edit\n");
		Files.writeString(nested.resolve("inner.txt"), "inner edit\n");

		TestFixture.callAndParse("eclipse_reset",
				Map.of("directory", nested.toString(), "mode", "hard", "dryRun", Boolean.FALSE));

		assertEquals("inner\n", Files.readString(nested.resolve("inner.txt")));
		assertEquals("outer edit\n", Files.readString(clone.resolve("tracked.txt")));
		Map<String, Object> pulled = TestFixture.callAndParse("eclipse_pull", Map.of("directory", nested.toString()));
		Map<?, ?> entry = (Map<?, ?>) ((List<?>) pulled.get("repositories")).get(0);
		assertTrue(String.valueOf(entry.get("reason")).contains("no remote"), "got " + entry);
	}

	private Map<?, ?> pull(Map<String, Object> extra) throws Exception {
		var arguments = new java.util.HashMap<String, Object>(extra);
		arguments.put("directory", clone.toString());
		Map<String, Object> answer = TestFixture.callAndParse("eclipse_pull", arguments);
		return (Map<?, ?>) ((List<?>) answer.get("repositories")).get(0);
	}

	private static void commit(Git git, Path directory, String file, String content) throws Exception {
		Files.writeString(directory.resolve(file), content);
		git.add().addFilepattern(file).call();
		git.commit().setMessage(file).setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com")
				.setSign(Boolean.FALSE).call();
	}
}
