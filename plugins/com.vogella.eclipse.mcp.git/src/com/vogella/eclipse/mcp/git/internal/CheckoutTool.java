package com.vogella.eclipse.mcp.git.internal;

import java.io.IOException;
import java.util.Map;

import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.egit.core.op.BranchOperation;
import org.eclipse.jgit.api.CheckoutResult;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Switches a repository to another branch or commit through EGit.
 */
public final class CheckoutTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_checkout";
	}

	@Override
	public String getDescription() {
		return "Switches a repository to a branch, tag or commit through EGit, refreshing the projects; a conflicting switch is refused. CHANGES THE WORKING TREE; DRY RUN unless dryRun is false.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "target":    {"type":"string","description":"Branch, tag or commit."},
				    "project":   {"type":"string","description":"Project whose repository to use."},
				    "directory": {"type":"string","description":"Working tree or .git directory; ignored when project is given."},
				    "dryRun":    {"type":"boolean","default":true}
				  },
				  "required": ["target"],
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		if (!EGit.isAvailable()) {
			return McpToolResult.error(EGit.unavailable());
		}
		ToolArguments args = ToolArguments.of(arguments);
		String target = args.getString("target");
		if (target == null || target.isBlank()) {
			return McpToolResult.error("Give the 'target' branch, tag or commit to switch to.");
		}
		boolean dryRun = args.getBoolean("dryRun", true);
		RepositoryLookup.Result found = RepositoryLookup.find(args.getString("project"), args.getString("directory"));
		if (found.failed()) {
			return found.error();
		}
		Repository repository = found.repository();

		String fromBranch;
		String fromHead;
		String resolved;
		boolean clean;
		try (Git git = new Git(repository)) {
			fromBranch = repository.getBranch();
			ObjectId head = repository.resolve("HEAD");
			fromHead = head == null ? null : head.name();
			ObjectId targetId = repository.resolve(target.strip());
			resolved = targetId == null ? null : targetId.name();
			clean = git.status().call().isClean();
		} catch (Exception e) {
			throw new McpToolException("Could not read the repository", e);
		}
		if (resolved == null) {
			return McpToolResult
					.error("'%s' does not resolve to a branch, tag or commit in this repository.".formatted(target));
		}

		JsonObject result = new JsonObject()
				.put("directory", repository.getWorkTree() == null ? null
						: repository.getWorkTree().getAbsolutePath())
				.put("target", target)
				.put("resolved", resolved)
				.put("fromBranch", fromBranch)
				.put("fromHead", fromHead)
				.put("wasClean", Boolean.valueOf(clean))
				.put("dryRun", Boolean.valueOf(dryRun));
		if (dryRun) {
			return McpToolResult.of(result.put("switched", Boolean.FALSE)
					.put("note", clean
							? "Nothing was changed. Call again with dryRun false to switch."
							: "The working tree is not clean. A checkout carries uncommitted changes across or refuses; read eclipse_get_git_status before switching.")
					.toString());
		}

		BranchOperation operation = new BranchOperation(repository, target.strip());
		try {
			operation.execute(monitor);
		} catch (CoreException e) {
			return McpToolResult.error("The checkout of '%s' failed: %s".formatted(target, e.getMessage()));
		}
		CheckoutResult outcome = operation.getResult(repository);
		JsonArray conflicts = new JsonArray();
		if (outcome != null && outcome.getConflictList() != null) {
			outcome.getConflictList().forEach(conflicts::add);
		}
		String status = outcome == null ? null : outcome.getStatus().name();
		boolean ok = outcome == null || outcome.getStatus() == CheckoutResult.Status.OK;
		try {
			result.put("toBranch", repository.getBranch())
					.put("toHead", String.valueOf(repository.resolve("HEAD")));
		} catch (IOException e) {
			// the switch already happened; not being able to read it back afterwards
			// is worth reporting as unknown rather than as a failure
		}
		return McpToolResult.of(result.put("switched", Boolean.valueOf(ok))
				.put("checkoutStatus", status)
				.put("conflicts", conflicts)
				.put("note", ok
						? "The affected projects were refreshed as part of the switch, so problem markers describe the new tree once a build has run."
						: "The switch did not complete. The working tree is as it was, and the conflicting paths are listed.")
				.toString());
	}
}
