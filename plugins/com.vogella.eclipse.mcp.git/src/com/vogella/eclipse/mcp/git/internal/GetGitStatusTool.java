package com.vogella.eclipse.mcp.git.internal;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reports the branch, the commit and the dirty state of a repository.
 */
public final class GetGitStatusTool implements IMcpTool {

	private static final int SAMPLE = 20;

	@Override
	public String getName() {
		return "eclipse_get_git_status"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Reports a repository's branch, commit and modified, staged, missing, untracked and conflicting paths. Read-only."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "project":   {"type":"string","description":"Project whose repository to use."},
				    "directory": {"type":"string","description":"Working tree or .git directory; ignored when project is given."},
				    "maxFiles":  {"type":"integer","default":20,"minimum":1,"maximum":500,"description":"Paths listed per category."}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		if (!EGit.isAvailable()) {
			return McpToolResult.error(EGit.unavailable());
		}
		ToolArguments args = ToolArguments.of(arguments);
		int maxFiles = args.getInt("maxFiles", SAMPLE, 1, 500); //$NON-NLS-1$
		RepositoryLookup.Result found = RepositoryLookup.find(args.getString("project"), args.getString("directory")); //$NON-NLS-1$ //$NON-NLS-2$
		if (found.failed()) {
			return found.error();
		}
		Repository repository = found.repository();
		try (Git git = new Git(repository)) {
			Status status = git.status().call();
			ObjectId head = repository.resolve("HEAD"); //$NON-NLS-1$
			return McpToolResult.of(new JsonObject()
					.put("directory", repository.getWorkTree() == null ? null //$NON-NLS-1$
							: repository.getWorkTree().getAbsolutePath())
					.put("branch", repository.getBranch()) //$NON-NLS-1$
					.put("head", head == null ? null : head.name()) //$NON-NLS-1$
					.put("state", repository.getRepositoryState().name()) //$NON-NLS-1$
					.put("clean", Boolean.valueOf(status.isClean())) //$NON-NLS-1$
					.put("modified", paths(status.getModified(), maxFiles)) //$NON-NLS-1$
					.put("staged", paths(staged(status), maxFiles)) //$NON-NLS-1$
					.put("missing", paths(status.getMissing(), maxFiles)) //$NON-NLS-1$
					.put("untracked", paths(status.getUntracked(), maxFiles)) //$NON-NLS-1$
					.put("conflicting", paths(status.getConflicting(), maxFiles)) //$NON-NLS-1$
					.toString());
		} catch (Exception e) {
			throw new McpToolException("Could not read the status of the repository", e); //$NON-NLS-1$
		}
	}

	/** Paths with anything in the index that differs from HEAD. */
	private static Set<String> staged(Status status) {
		Set<String> staged = new TreeSet<>(status.getAdded());
		staged.addAll(status.getChanged());
		staged.addAll(status.getRemoved());
		return staged;
	}

	private static JsonObject paths(Set<String> values, int maxFiles) {
		JsonArray listed = new JsonArray();
		for (String value : values) {
			if (listed.size() >= maxFiles) {
				break;
			}
			listed.add(value);
		}
		return new JsonObject().put("total", Integer.valueOf(values.size())) //$NON-NLS-1$
				.put("truncated", Boolean.valueOf(values.size() > listed.size())) //$NON-NLS-1$
				.put("paths", listed); //$NON-NLS-1$
	}
}
