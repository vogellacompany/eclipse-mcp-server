package com.vogella.eclipse.mcp.git.internal;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.egit.core.RepositoryUtil;
import org.eclipse.egit.core.op.ConnectProviderOperation;

import com.vogella.eclipse.mcp.core.FileLocations;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Registers a repository that is already on disk with EGit, so that the IDE knows it.
 */
public final class AddGitRepositoryTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_add_git_repository";
	}

	@Override
	public String getDescription() {
		return "Registers, unregisters or lists git repositories in EGit; other git tools resolve projects through this registration. CHANGES THE IDE CONFIGURATION; DRY RUN unless dryRun is false. Nothing is cloned or fetched, and remove deletes nothing on disk.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "action":          {"type":"string","enum":["add","remove","list"],"default":"add"},
				    "directory":       {"type":"string","description":"Working tree, also of a linked worktree, or .git directory; required for add and remove."},
				    "connectProjects": {"type":"boolean","default":false,"description":"With add, also connect the open projects inside the repository (Team > Share Project)."},
				    "dryRun":          {"type":"boolean","default":true}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		if (!EGit.isAvailable()) {
			return McpToolResult.error(EGit.unavailable());
		}
		ToolArguments args = ToolArguments.of(arguments);
		String action = args.getString("action", "add");
		if ("list".equals(action)) {
			return McpToolResult.of(new JsonObject().put("registered", configured()).toString());
		}
		if (!"add".equals(action) && !"remove".equals(action)) {
			return McpToolResult.error("'action' has to be add, remove or list, not '%s'.".formatted(action));
		}
		String directory = args.getString("directory");
		if (directory == null) {
			return McpToolResult
					.error("The argument 'directory' is required for '%s'. Give the working tree or the .git directory."
							.formatted(action));
		}
		File gitDir = EGit.gitDir(new File(directory));
		if (!EGit.isRepository(gitDir)) {
			return McpToolResult.error(
					"'%s' is not a git repository, so there is nothing to register. Give the working tree of an existing repository, or clone one first with eclipse_run_command."
							.formatted(directory));
		}
		boolean dryRun = args.getBoolean("dryRun", true);
		return "remove".equals(action) ? remove(gitDir, dryRun)
				: add(gitDir, EGit.workTree(new File(directory), gitDir), args.getBoolean("connectProjects", false),
						dryRun, monitor);
	}

	private static McpToolResult add(File gitDir, File workTree, boolean connectProjects, boolean dryRun,
			IProgressMonitor monitor) throws McpToolException {
		boolean already = RepositoryUtil.INSTANCE.contains(gitDir.getAbsolutePath());
		List<IProject> inside = connectProjects ? projectsInside(workTree) : List.of();
		JsonObject result = new JsonObject().put("gitDir", gitDir.getAbsolutePath())
				.put("alreadyRegistered", Boolean.valueOf(already));
		JsonArray names = new JsonArray();
		inside.forEach(project -> names.add(project.getName()));
		if (connectProjects) {
			result.put("projectsToConnect", names);
		}
		if (dryRun) {
			return McpToolResult.of(result.put("dryRun", Boolean.TRUE).put("registered", Boolean.FALSE)
					.put("note", already
							? "This repository is already registered, so adding it would change nothing."
							: "Nothing was registered. Pass dryRun false to register it.")
					.toString());
		}
		// addConfiguredRepository answers whether it actually added, so an
		// already registered repository is reported rather than counted as a change
		boolean added = RepositoryUtil.INSTANCE.addConfiguredRepository(gitDir);
		if (!inside.isEmpty()) {
			connect(inside, gitDir, monitor);
			result.put("projectsConnected", names);
		}
		return McpToolResult.of(result.put("registered", Boolean.TRUE).put("changed", Boolean.valueOf(added))
				.put("note",
						"The repository is in the Git Repositories view and eclipse_get_git_status now resolves projects inside it by name. Nothing was fetched and nothing on disk changed.")
				.toString());
	}

	private static McpToolResult remove(File gitDir, boolean dryRun) {
		boolean known = RepositoryUtil.INSTANCE.contains(gitDir.getAbsolutePath());
		JsonObject result = new JsonObject().put("gitDir", gitDir.getAbsolutePath())
				.put("wasRegistered", Boolean.valueOf(known));
		if (dryRun) {
			return McpToolResult.of(result.put("dryRun", Boolean.TRUE).put("removed", Boolean.FALSE)
					.put("note", known ? "Nothing was removed. Pass dryRun false to unregister it."
							: "This repository is not registered, so removing it would change nothing.")
					.toString());
		}
		return McpToolResult.of(result.put("removed", Boolean.valueOf(RepositoryUtil.INSTANCE.removeDir(gitDir)))
				.put("note",
						"The repository is out of the Git Repositories view. NOTHING ON DISK WAS DELETED: the working tree and its history are untouched, and it can be registered again.")
				.toString());
	}

	/** Open projects whose location lies under the repository's working tree. */
	private static List<IProject> projectsInside(File workTree) {
		if (workTree == null) {
			return List.of();
		}
		// Path, not a string prefix: text comparison is case sensitive, which breaks on Windows
		Path root = FileLocations.realPath(workTree.toPath());
		List<IProject> inside = new ArrayList<>();
		for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
			if (!project.isAccessible() || project.getLocation() == null) {
				continue;
			}
			Path location = FileLocations.realPath(project.getLocation().toFile().toPath());
			if (location.startsWith(root)) {
				inside.add(project);
			}
		}
		return inside;
	}

	/**
	 * The git directory spelled the way the project's location is, because EGit
	 * finds the repository from the project and compares the two as text.
	 */
	public static File spelledLike(Path projectLocation, File gitDir) {
		Path realLocation = FileLocations.realPath(projectLocation);
		Path realGitDir = FileLocations.realPath(gitDir.toPath());
		if (realLocation.getRoot() == null || !realLocation.getRoot().equals(realGitDir.getRoot())) {
			return gitDir;
		}
		Path spelled = projectLocation.resolve(realLocation.relativize(realGitDir)).normalize();
		// normalize drops a .. across a symlinked project directory, which leads elsewhere
		return FileLocations.realPath(spelled).equals(realGitDir) ? spelled.toFile() : gitDir;
	}

	private static void connect(List<IProject> projects, File gitDir, IProgressMonitor monitor)
			throws McpToolException {
		Map<IProject, File> mapping = new LinkedHashMap<>();
		projects.forEach(project -> mapping.put(project, spelledLike(project.getLocation().toFile().toPath(), gitDir)));
		try {
			new ConnectProviderOperation(mapping).execute(monitor);
		} catch (CoreException e) {
			throw new McpToolException("The repository was registered, but connecting the projects failed", e);
		}
	}

	private static JsonArray configured() {
		JsonArray registered = new JsonArray();
		RepositoryUtil.INSTANCE.getConfiguredRepositories().forEach(registered::add);
		return registered;
	}
}
