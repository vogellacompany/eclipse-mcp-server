package com.vogella.eclipse.mcp.git.internal;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.Platform;
import org.eclipse.egit.core.RepositoryCache;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.RepositoryCache.FileKey;
import org.eclipse.jgit.util.FS;

/**
 * Finds the repository a request is about.
 * <p>
 * The EGit and JGit bundles are optional: the tools ask {@link #isAvailable()}
 * first and report why EGit is not usable rather than failing to resolve.
 */
final class EGit {

	private static final String NOT_INSTALLED = "EGit is not installed in this IDE, so the git tools cannot work. Install the 'Git integration for Eclipse' feature, or use eclipse_run_command to drive git directly, which leaves the workspace unaware of the change until it is refreshed.";

	private EGit() {
	}

	/** Why the git tools cannot work: EGit is missing, or installed in a version this bundle is not wired to. */
	static String unavailable() {
		var egit = Platform.getBundle("org.eclipse.egit.core");
		return egit == null ? NOT_INSTALLED
				: "EGit %s is installed in this IDE, but the git tools are not wired to it, so they cannot work. They need EGit and JGit 7.0.0 or newer. Use eclipse_run_command to drive git directly, which leaves the workspace unaware of the change until it is refreshed."
						.formatted(egit.getVersion());
	}

	/** Whether the optional EGit bundles resolved. */
	static boolean isAvailable() {
		try {
			Class.forName("org.eclipse.egit.core.RepositoryCache");
			return true;
		} catch (ClassNotFoundException | LinkageError e) {
			return false;
		}
	}

	/**
	 * The repository for a project name or a directory on disk, or {@code null}.
	 * <p>
	 * A project name goes through EGit's own mapping. A path belongs to the nearest git directory above it, which
	 * also reaches a repository outside the workspace.
	 */
	static Repository lookup(String projectName, String directory) throws IOException {
		if (projectName != null && !projectName.isBlank()) {
			IProject project = ResourcesPlugin.getWorkspace().getRoot().getProject(projectName.strip());
			return project.isAccessible() ? RepositoryCache.INSTANCE.getRepository(project) : null;
		}
		if (directory == null || directory.isBlank()) {
			return null;
		}
		File file = new File(directory.strip()).getAbsoluteFile();
		// not EGit's cache first: it answers the repository around a nested worktree or submodule it has not seen yet
		for (File level = file; level != null; level = level.getParentFile()) {
			File gitDir = gitDir(level);
			// lookupRepository hands back a bare handle for any directory, so reject non-repositories here
			if (isRepository(gitDir)) {
				return RepositoryCache.INSTANCE.lookupRepository(gitDir);
			}
		}
		// a working tree set by core.worktree has no .git of its own
		return RepositoryCache.INSTANCE.getRepository(new org.eclipse.core.runtime.Path(file.getPath()));
	}

	/** Whether this really is a git directory, rather than any directory at all. */
	static boolean isRepository(File gitDir) {
		return FileKey.isGitRepository(gitDir, FS.DETECTED);
	}

	/**
	 * {@code .git} under the directory, or the directory itself when it already is one; for a linked worktree, whose
	 * {@code .git} is a file, the git directory that file points to.
	 */
	static File gitDir(File directory) {
		File candidate = new File(directory, ".git");
		File linkFile = candidate.isFile() ? candidate : isGitFile(directory) ? directory : null;
		if (linkFile != null && linkFile.getParentFile() != null) {
			File linked = FileKey.resolve(linkFile.getParentFile(), FS.DETECTED);
			if (linked != null) {
				return linked;
			}
		}
		return candidate.exists() ? candidate : directory;
	}

	/** The working tree the directory given for {@link #gitDir(File)} belongs to. */
	static File workTree(File directory, File gitDir) {
		if (new File(directory, ".git").exists()) {
			return directory;
		}
		if (directory.isFile()) {
			return directory.getParentFile();
		}
		File linked = linkedWorkTree(gitDir);
		if (linked != null) {
			return linked;
		}
		return ".git".equals(gitDir.getName()) ? gitDir.getParentFile() : gitDir;
	}

	private static boolean isGitFile(File file) {
		return file.isFile() && ".git".equals(file.getName());
	}

	/** The work tree a linked worktree's git directory records in its {@code gitdir} file, or null. */
	private static File linkedWorkTree(File gitDir) {
		File pointer = new File(gitDir, "gitdir");
		if (!pointer.isFile()) {
			return null;
		}
		try {
			File dotGit = new File(Files.readString(pointer.toPath()).strip());
			return dotGit.getParentFile();
		} catch (IOException | InvalidPathException e) {
			return null;
		}
	}
}
