package com.vogella.eclipse.mcp.git.internal;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.dircache.DirCacheCheckout;
import org.eclipse.jgit.dircache.DirCacheCheckout.CheckoutMetadata;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.TreeWalk.OperationType;
import org.eclipse.jgit.treewalk.WorkingTreeOptions;

import com.vogella.eclipse.mcp.core.FileLocations;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Puts files back to the content HEAD has for them.
 */
public final class RevertFilesTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_revert_files";
	}

	@Override
	public String getDescription() {
		return "Replaces files with their HEAD content, resetting staged changes too. DESTROYS UNCOMMITTED WORK in those files; DRY RUN unless dryRun is false. Workspace files keep the discarded content in Local History (reported per file as localHistory), files outside the workspace do not. An untracked file is REFUSED BY NAME rather than deleted.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "required": ["paths"],
				  "properties": {
				    "paths":     {"type":"array","items":{"type":"string"},"description":"Files (not directories), as workspace paths or absolute paths.","minItems":1},
				    "project":   {"type":"string","description":"Project whose repository to use; usually unnecessary."},
				    "directory": {"type":"string","description":"Working tree or .git directory outside the workspace."},
				    "dryRun":    {"type":"boolean","default":true}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		if (!EGit.isAvailable()) {
			return McpToolResult.error(EGit.unavailable());
		}
		// the JGit types live in a nested class, which is only loaded and verified once EGit is known to be there
		return Revert.call(arguments, monitor);
	}

	private static final class Revert {

		static McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			List<String> paths = new ArrayList<>();
			if (arguments != null && arguments.get("paths") instanceof List<?> given) {
				given.forEach(value -> paths.add(String.valueOf(value)));
			}
			if (paths.isEmpty()) {
				return McpToolResult.error("Give 'paths' as a non-empty array of files to revert.");
			}
			boolean dryRun = args.getBoolean("dryRun", true);
			return revert(paths, args.getString("project"), args.getString("directory"), dryRun);
		}

		private static McpToolResult revert(List<String> paths, String project, String directory, boolean dryRun) {
			JsonArray files = new JsonArray();
			int wouldChange = 0;
			int reverted = 0;
			int refused = 0;
			int failed = 0;
			for (String requested : paths) {
				JsonObject entry;
				try {
					entry = one(requested, project, directory, dryRun);
				} catch (IOException | CoreException | RuntimeException e) {
					// one failing path must not hide what earlier paths already changed
					entry = new JsonObject().put("path", requested).put("state", "failed")
							.put("reason", String.valueOf(e));
				}
				files.add(entry);
				String state = String.valueOf(entry.remove("state"));
				entry.put("state", state);
				if ("refused".equals(state)) {
					refused++;
				} else if ("failed".equals(state)) {
					failed++;
				} else if ("reverted".equals(state)) {
					reverted++;
				} else if ("wouldRevert".equals(state)) {
					wouldChange++;
				}
			}
			JsonObject result = new JsonObject().put("dryRun", Boolean.valueOf(dryRun))
					.put("requested", Integer.valueOf(paths.size()))
					.put("reverted", Integer.valueOf(reverted))
					.put("wouldRevert", Integer.valueOf(wouldChange))
					.put("refused", Integer.valueOf(refused))
					.put("failed", Integer.valueOf(failed))
					.put("files", files);
			if (dryRun && wouldChange > 0) {
				result.put("note",
						"Nothing was changed. Pass dryRun false to replace those files with their HEAD content, which discards the uncommitted changes listed above.");
			}
			return McpToolResult.of(result.toString());
		}

		private static JsonObject one(String requested, String project, String directory, boolean dryRun)
				throws IOException, CoreException {
			JsonObject entry = new JsonObject().put("path", requested);
			IFile workspaceFile = workspaceFile(requested);
			File onDisk = workspaceFile != null && workspaceFile.getLocation() != null
					? workspaceFile.getLocation().toFile()
					: new File(requested);
			if (workspaceFile == null) {
				workspaceFile = fileAt(onDisk);
			}
			if (onDisk.isDirectory()) {
				return entry.put("state", "refused")
						.put("reason", "That is a directory. Name the files to revert.");
			}
			Repository repository = EGit.lookup(project, directory != null ? directory : onDisk.getParent());
			if (repository == null) {
				return entry.put("state", "refused")
						.put("reason", "No git repository holds that path.");
			}
			String relative = relativize(repository, onDisk);
			if (relative == null) {
				return entry.put("state", "refused")
						.put("reason", "That path is outside the repository's working tree.");
			}
			entry.put("repository", repository.getWorkTree().getAbsolutePath())
					.put("repositoryPath", relative);
			Head committed = headContent(repository, relative);
			if (committed == null) {
				// deleting it is what a caller asking to revert would least expect, and is
				// unrecoverable for content that was never committed
				return entry.put("state", "refused")
						.put("reason",
								"HEAD has no such file, so it is untracked or newly added and there is nothing to put back. It was NOT deleted.");
			}
			byte[] head = committed.checkedOut();
			byte[] current = onDisk.isFile() ? Files.readAllBytes(onDisk.toPath()) : null;
			// a file that holds the blob itself is unchanged too, whatever line endings a checkout would write now
			boolean identical = current != null
					&& (Arrays.equals(current, head) || Arrays.equals(current, committed.blob()));
			boolean staged = isStaged(repository, relative);
			entry.put("existsOnDisk", Boolean.valueOf(onDisk.isFile()))
					.put("headBytes", Integer.valueOf(head.length))
					.put("currentBytes", current == null ? null : Integer.valueOf(current.length))
					.put("staged", Boolean.valueOf(staged))
					.put("inWorkspace", Boolean.valueOf(workspaceFile != null))
					.put("localHistory", Boolean.valueOf(workspaceFile != null && workspaceFile.exists() && !identical));
			if (workspaceFile == null) {
				entry.put("localHistoryNote",
						"This file is not in the workspace, so it is written directly and Eclipse keeps NO local history of what was discarded.");
			}
			if (identical && !staged) {
				return entry.put("state", "unchanged")
						.put("reason", "Already identical to HEAD, so nothing was written.");
			}
			if (dryRun) {
				return entry.put("state", "wouldRevert");
			}
			if (!identical) {
				write(workspaceFile, onDisk, head);
			}
			if (staged) {
				// writing the file leaves the index alone, and the staged content would be committed next
				unstage(repository, relative, !identical);
			}
			return entry.put("state", "reverted").put("unstaged", Boolean.valueOf(staged));
		}

		/**
		 * Writes the HEAD content back.
		 * <p>
		 * Through the workspace when the file is in it, with KEEP_HISTORY so the discarded content
		 * lands in local history; the refresh keeps markers current.
		 */
		private static void write(IFile workspaceFile, File onDisk, byte[] head) throws CoreException, IOException {
			if (workspaceFile != null) {
				if (!workspaceFile.exists()) {
					workspaceFile.create(new ByteArrayInputStream(head), IResource.FORCE, null);
					return;
				}
				workspaceFile.setContents(new ByteArrayInputStream(head), IResource.FORCE | IResource.KEEP_HISTORY, null);
				return;
			}
			Path path = onDisk.toPath();
			if (path.getParent() != null) {
				Files.createDirectories(path.getParent());
			}
			Files.write(path, head);
		}

		/** What HEAD holds for a file: the blob, and the content a checkout writes for it. */
		private record Head(byte[] blob, byte[] checkedOut) {
		}

		/** The content HEAD holds for this path, or {@code null} when it holds none. */
		private static Head headContent(Repository repository, String relative) throws IOException {
			ObjectId head = repository.resolve("HEAD");
			if (head == null) {
				return null;
			}
			try (RevWalk walk = new RevWalk(repository)) {
				var tree = walk.parseCommit(head).getTree();
				try (TreeWalk found = TreeWalk.forPath(repository, relative, tree)) {
					if (found == null) {
						return null;
					}
					found.setOperationType(OperationType.CHECKOUT_OP);
					ObjectLoader blob = repository.open(found.getObjectId(0));
					ByteArrayOutputStream checkedOut = new ByteArrayOutputStream();
					DirCacheCheckout.getContent(repository, relative,
							new CheckoutMetadata(found.getEolStreamType(OperationType.CHECKOUT_OP), found.getSmudgeCommand(0)),
							blob, repository.getConfig().get(WorkingTreeOptions.KEY), checkedOut);
					return new Head(blob.getBytes(), checkedOut.toByteArray());
				}
			}
		}

		/** Resets the index entry to HEAD, as {@code git reset -- path} does. */
		private static void unstage(Repository repository, String relative, boolean written) throws IOException {
			try (Git git = new Git(repository)) {
				git.reset().addPath(relative).call();
			} catch (org.eclipse.jgit.api.errors.GitAPIException | RuntimeException e) {
				throw new IOException((written ? "The file was written, but its staged change could not be reset: "
						: "The file already matched HEAD, but its staged change could not be reset: ") + e.getMessage(), e);
			}
		}

		/** Whether the index differs from HEAD for this path, an unmerged path included. */
		private static boolean isStaged(Repository repository, String relative) throws IOException {
			try (Git git = new Git(repository)) {
				Status status = git.status().addPath(relative).call();
				return status.getChanged().contains(relative) || status.getAdded().contains(relative)
						|| status.getRemoved().contains(relative) || status.getConflicting().contains(relative);
			} catch (org.eclipse.jgit.api.errors.GitAPIException | RuntimeException e) {
				// deciding wrongly would leave a staged change to be committed, so nothing is written
				throw new IOException("Could not read the index, so nothing was written: " + e.getMessage(), e);
			}
		}

		/** The path relative to the working tree, or {@code null} when it is outside it. */
		private static String relativize(Repository repository, File file) {
			Path tree = FileLocations.realPath(repository.getWorkTree().toPath());
			Path target = FileLocations.realPath(file.toPath());
			if (!target.startsWith(tree)) {
				return null;
			}
			return tree.relativize(target).toString().replace(File.separatorChar, '/');
		}

		/** The workspace file that lives at this filesystem location, or {@code null}. */
		private static IFile fileAt(File file) {
			IFile[] found = ResourcesPlugin.getWorkspace().getRoot().findFilesForLocationURI(file.toURI());
			for (IFile candidate : found) {
				if (candidate.getProject().isAccessible()) {
					return candidate;
				}
			}
			return null;
		}

		/** The workspace file for a workspace path, or {@code null} when it is not one. */
		private static IFile workspaceFile(String requested) {
			if (!requested.startsWith("/")) {
				return null;
			}
			try {
				IResource member = ResourcesPlugin.getWorkspace().getRoot().findMember(requested);
				if (member instanceof IFile file) {
					return file;
				}
				// a path that names nothing yet can still be a workspace path, which is
				// what makes restoring a deleted file land in the workspace rather than
				// only on disk
				IResource candidate = ResourcesPlugin.getWorkspace().getRoot().getFile(new org.eclipse.core.runtime.Path(requested));
				return candidate instanceof IFile file && candidate.getProject().isAccessible() ? file : null;
			} catch (RuntimeException e) {
				return null;
			}
		}
	}
}
