package com.vogella.eclipse.mcp.git.internal;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.egit.core.op.ResetOperation;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand.ResetType;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Resets the current branch of a repository through EGit.
 */
public final class ResetTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_reset"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Moves the current branch to a ref, which is 'git reset'. CHANGES THE REPOSITORY, AND MODE hard DESTROYS UNCOMMITTED CHANGES TO TRACKED FILES, so it runs as a DRY RUN unless dryRun is set to false. The dry run lists what would be lost: the commits that leave the branch (still reachable through the reflog), for mixed the staged state, and for hard every uncommitted change to a tracked file. soft moves only the branch, mixed (the default) also resets the index, hard also resets the working tree. Untracked and ignored files are kept, and a hard reset that would overwrite one is refused with the paths. It goes through EGit, so the affected projects refresh as part of it, and no dialog is opened. Needs EGit installed."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "ref":        {"type":"string","default":"HEAD","description":"Branch, tag or commit to reset to, e.g. 'HEAD', 'origin/main', 'HEAD~1' or a SHA."},
				    "mode":       {"type":"string","enum":["soft","mixed","hard"],"default":"mixed"},
				    "project":    {"type":"string","description":"Project whose repository to reset, resolved the way the Git Repositories view resolves it."},
				    "directory":  {"type":"string","description":"Working tree or .git directory, for a repository that is not in the workspace. Ignored when project is given."},
				    "maxResults": {"type":"integer","default":50,"minimum":1,"maximum":1000,"description":"How many commits and paths to list per category. The totals are always complete."},
				    "dryRun":     {"type":"boolean","default":true,"description":"Report what would be lost and change nothing."}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		if (!EGit.isAvailable()) {
			return McpToolResult.error(EGit.unavailable());
		}
		// the JGit types live in a nested class, which is only loaded and verified once EGit is known to be there
		return Reset.call(arguments, monitor);
	}

	private static final class Reset {

		static McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
			ToolArguments args = ToolArguments.of(arguments);
			String ref = args.getString("ref", Constants.HEAD).strip(); //$NON-NLS-1$
			String mode = args.getString("mode", "mixed"); //$NON-NLS-1$ //$NON-NLS-2$
			ResetType type = switch (mode) {
			case "soft" -> ResetType.SOFT; //$NON-NLS-1$
			case "mixed" -> ResetType.MIXED; //$NON-NLS-1$
			case "hard" -> ResetType.HARD; //$NON-NLS-1$
			default -> null;
			};
			if (type == null) {
				return McpToolResult.error("'mode' has to be soft, mixed or hard, not '%s'.".formatted(mode)); //$NON-NLS-1$
			}
			int max = args.getInt("maxResults", 50, 1, 1000); //$NON-NLS-1$
			boolean dryRun = args.getBoolean("dryRun", true); //$NON-NLS-1$
			RepositoryLookup.Result found = RepositoryLookup.find(args.getString("project"), args.getString("directory")); //$NON-NLS-1$ //$NON-NLS-2$
			if (found.failed()) {
				return found.error();
			}
			Repository repository = found.repository();
			if (repository.isBare()) {
				return McpToolResult.error("The repository is bare, so it has no branch checked out to reset."); //$NON-NLS-1$
			}
			JsonObject result = new JsonObject().put("directory", repository.getWorkTree().getAbsolutePath()) //$NON-NLS-1$
					.put("mode", mode).put("ref", ref).put("dryRun", Boolean.valueOf(dryRun)); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			ObjectId target;
			Set<String> overwritten = new TreeSet<>();
			try (RevWalk walk = new RevWalk(repository); Git git = new Git(repository)) {
				ObjectId resolved = repository.resolve(ref + "^{commit}"); //$NON-NLS-1$
				if (resolved == null) {
					return McpToolResult.error("'%s' does not resolve to a commit in this repository.".formatted(ref)); //$NON-NLS-1$
				}
				target = resolved;
				ObjectId head = repository.resolve(Constants.HEAD);
				result.put("branch", repository.getBranch()) //$NON-NLS-1$
						.put("repositoryState", repository.getRepositoryState().name()) //$NON-NLS-1$
						.put("fromHead", head == null ? null : head.name()) //$NON-NLS-1$
						.put("toHead", target.name()); //$NON-NLS-1$
				result.put("commitsLeavingBranch", head == null ? listed(List.of(), max) //$NON-NLS-1$
						: listed(dropped(walk, head, target), max));
				Status status = git.status().call();
				if (type == ResetType.MIXED) {
					Set<String> staged = new TreeSet<>(status.getAdded());
					staged.addAll(status.getChanged());
					staged.addAll(status.getRemoved());
					staged.addAll(status.getConflicting());
					result.put("stagedStateLost", listed(staged, max)); //$NON-NLS-1$
				} else if (type == ResetType.HARD) {
					Set<String> lost = new TreeSet<>(status.getUncommittedChanges());
					lost.addAll(status.getConflicting());
					result.put("uncommittedChangesLost", listed(lost, max)); //$NON-NLS-1$
					overwritten = overwritten(repository, walk.parseCommit(target));
					result.put("untrackedInTheWay", listed(overwritten, max)); //$NON-NLS-1$
				}
			} catch (IOException | GitAPIException e) {
				throw new McpToolException("Could not read the repository", e); //$NON-NLS-1$
			}
			if (dryRun) {
				return McpToolResult.of(result.put("reset", Boolean.FALSE) //$NON-NLS-1$
						.put("note", overwritten.isEmpty() ? "Nothing was changed. Call again with dryRun false to reset." //$NON-NLS-1$ //$NON-NLS-2$
								: "Nothing was changed, and the reset would be refused: move the files under untrackedInTheWay out of the way first.") //$NON-NLS-1$
						.toString());
			}
			if (!overwritten.isEmpty()) {
				return McpToolResult.error(
						"Refused: a hard reset to '%s' would overwrite %d untracked or ignored paths, for example %s. Nothing was changed." //$NON-NLS-1$
								.formatted(ref, Integer.valueOf(overwritten.size()),
										overwritten.stream().limit(10).toList()));
			}
			try {
				new ResetOperation(repository, target.name(), type).execute(monitor);
			} catch (CoreException e) {
				return McpToolResult.error("The reset to '%s' failed: %s".formatted(ref, e.getMessage())); //$NON-NLS-1$
			}
			return McpToolResult.of(result.put("reset", Boolean.TRUE).toString()); //$NON-NLS-1$
		}

		private static List<String> dropped(RevWalk walk, ObjectId head, ObjectId target) throws IOException {
			walk.markStart(walk.parseCommit(head));
			walk.markUninteresting(walk.parseCommit(target));
			List<String> commits = new ArrayList<>();
			for (RevCommit commit : walk) {
				commits.add(commit.abbreviate(10).name() + " " + commit.getShortMessage()); //$NON-NLS-1$
			}
			walk.reset();
			return commits;
		}

		/** Files git does not track that sit where the target commit puts a file. */
		private static Set<String> overwritten(Repository repository, RevCommit target) throws IOException {
			DirCache index = repository.readDirCache();
			Path root = repository.getWorkTree().toPath();
			Set<String> found = new TreeSet<>();
			try (TreeWalk tree = new TreeWalk(repository)) {
				tree.addTree(target.getTree());
				tree.setRecursive(true);
				while (tree.next()) {
					String path = tree.getPathString();
					if (index.getEntry(path) != null || FileMode.GITLINK.equals(tree.getRawMode(0))) {
						continue;
					}
					for (int slash = path.indexOf('/'); slash > 0; slash = path.indexOf('/', slash + 1)) {
						String parent = path.substring(0, slash);
						Path file = root.resolve(parent);
						if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)
								&& !Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS) && index.getEntry(parent) == null) {
							found.add(parent);
						}
					}
					File file = root.resolve(path).toFile();
					if (file.isDirectory() && !Files.isSymbolicLink(file.toPath())) {
						addUntrackedBelow(index, root, file.toPath(), found);
					} else if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
						found.add(path);
					}
				}
			}
			return found;
		}

		private static void addUntrackedBelow(DirCache index, Path root, Path directory, Set<String> found)
				throws IOException {
			try (var walk = Files.walk(directory)) {
				walk.filter(file -> !Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS))
						.map(file -> root.relativize(file).toString().replace(File.separatorChar, '/'))
						.filter(path -> index.getEntry(path) == null).forEach(found::add);
			}
		}

		private static JsonObject listed(Collection<String> values, int max) {
			JsonArray items = new JsonArray();
			values.stream().limit(max).forEach(items::add);
			return new JsonObject().put("total", Integer.valueOf(values.size())) //$NON-NLS-1$
					.put("truncated", Boolean.valueOf(values.size() > items.size())) //$NON-NLS-1$
					.put("items", items); //$NON-NLS-1$
		}
	}
}
