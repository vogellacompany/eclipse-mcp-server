package com.vogella.eclipse.mcp.git.internal;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.egit.core.op.CreateLocalBranchOperation;
import org.eclipse.egit.core.op.FetchOperation;
import org.eclipse.egit.core.op.MergeOperation;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeCommand.FastForwardMode;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.api.MergeResult.MergeStatus;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.FetchResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteConfig;
import org.eclipse.jgit.transport.URIish;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Fetches a GitHub pull request into a local branch through EGit, the way
 * "Fetch GitHub Pull Request" in the Git Repositories view does.
 */
public final class FetchPullRequestTool implements IMcpTool {

	private static final int API_TIMEOUT_SECONDS = 10;

	@Override
	public String getName() {
		return "eclipse_fetch_pull_request";
	}

	@Override
	public String getDescription() {
		return "Fetches a GitHub pull request (refs/pull/N/head) into a local branch and checks it out, through EGit. CHANGES THE REPOSITORY AND THE WORKING TREE; DRY RUN unless dryRun is false. The branch is named after the pull request's head branch, else pr-N, as for the main branch of a fork; an existing one is only fast-forwarded and refused if it has own commits. Nothing is merged or pushed.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "number":    {"type":"integer","minimum":1,"description":"Pull request number."},
				    "project":   {"type":"string","description":"Project whose repository to use."},
				    "directory": {"type":"string","description":"Working tree or .git directory; ignored when project is given."},
				    "remote":    {"type":"string","default":"origin","description":"Remote pointing at the GitHub repository."},
				    "branch":    {"type":"string","description":"Local branch name."},
				    "checkout":  {"type":"boolean","default":true,"description":"Switch to the branch after fetching."},
				    "dryRun":    {"type":"boolean","default":true}
				  },
				  "required": ["number"],
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		if (!EGit.isAvailable()) {
			return McpToolResult.error(EGit.unavailable());
		}
		// the JGit types live in a nested class, which is only loaded and verified once EGit is known to be there
		return Fetch.call(arguments, monitor);
	}

	private static final class Fetch {

		static McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
			ToolArguments args = ToolArguments.of(arguments);
			int number = args.getInt("number", 0, 0, Integer.MAX_VALUE);
			if (number < 1) {
				return McpToolResult.error("Give the pull request 'number', a positive integer.");
			}
			RepositoryLookup.Result found = RepositoryLookup.find(args.getString("project"), args.getString("directory"));
			if (found.failed()) {
				return found.error();
			}
			Repository repository = found.repository();
			String remoteName = args.getString("remote", Constants.DEFAULT_REMOTE_NAME);
			URIish uri;
			try {
				RemoteConfig remote = new RemoteConfig(repository.getConfig(), remoteName);
				if (remote.getURIs().isEmpty()) {
					return McpToolResult.error("The repository has no remote '%s'. Configured remotes: %s."
							.formatted(remoteName, remoteNames(repository)));
				}
				uri = remote.getURIs().get(0);
			} catch (URISyntaxException e) {
				throw new McpToolException("Could not read the remote configuration", e);
			}

			String ref = "refs/pull/" + number + "/head";
			GitHubPullRequests.Answer api = GitHubPullRequests.read(uri, number, API_TIMEOUT_SECONDS);
			String branch = args.getString("branch");
			String branchSource;
			if (branch != null && !branch.isBlank()) {
				branch = branch.strip();
				branchSource = "argument";
			} else if (api.pullRequest() != null && api.pullRequest().headBranch() != null) {
				branch = api.pullRequest().headBranch();
				branchSource = "pullRequest";
				if (isMainOfAFork(api.pullRequest(), uri)) {
					// the local branch of that name follows the repository's own, not the fork's
					branch = "pr-" + number;
					branchSource = "forkMain";
				}
			} else {
				branch = "pr-" + number;
				branchSource = "fallback";
			}
			String branchRef = Constants.R_HEADS + branch;
			if (!Repository.isValidRefName(branchRef)) {
				return McpToolResult.error("'%s' is not a valid branch name.".formatted(branch));
			}
			boolean checkout = args.getBoolean("checkout", true);
			boolean dryRun = args.getBoolean("dryRun", true);

			Ref existing;
			String fromBranch;
			String fromHead;
			try {
				existing = repository.exactRef(branchRef);
				fromBranch = repository.getBranch();
				ObjectId head = repository.resolve(Constants.HEAD);
				fromHead = head == null ? null : head.name();
			} catch (IOException e) {
				throw new McpToolException("Could not read the repository", e);
			}
			boolean onBranch = branchRef.equals(fullBranch(repository));

			JsonObject result = new JsonObject()
					.put("directory", repository.getWorkTree() == null ? null : repository.getWorkTree().getAbsolutePath())
					.put("number", Integer.valueOf(number))
					.put("remote", remoteName)
					.put("remoteUrl", uri.toString())
					.put("ref", ref)
					.put("branch", branch)
					.put("branchSource", branchSource)
					.put("branchExists", Boolean.valueOf(existing != null))
					.put("fromBranch", fromBranch)
					.put("fromHead", fromHead)
					.put("pullRequest", describe(api.pullRequest()))
					.put("apiError", api.error())
					.put("apiAuthenticated", Boolean.valueOf(api.authenticated()))
					.put("dryRun", Boolean.valueOf(dryRun));

			if (dryRun) {
				return dryRun(result, uri, ref, existing, onBranch, checkout);
			}

			// No destination: a fetch writes FETCH_HEAD anyway, and JGit 7.8.1, before the fix in 8.0.0, skips the objects of an explicit one.
			FetchOperation fetch = new FetchOperation(repository, uri, List.of(new RefSpec().setSource(ref)),
					CallBudget.maxWaitSeconds(), false);
			fetch.setCredentialsProvider(new StoredCredentials());
			try {
				fetch.run(monitor);
			} catch (InvocationTargetException e) {
				Throwable cause = e.getCause() == null ? e : e.getCause();
				return McpToolResult.error("The fetch of %s from '%s' failed: %s".formatted(ref, uri, cause.getMessage()));
			}
			FetchResult fetched = fetch.getOperationResult();
			Ref advertised = fetched == null ? null : fetched.getAdvertisedRef(ref);
			if (advertised == null || advertised.getObjectId() == null) {
				return McpToolResult.error(
						"'%s' does not advertise %s, so there is no pull request %d there. Check the number and that '%s' points at the repository the pull request was opened against."
								.formatted(uri, ref, Integer.valueOf(number), remoteName));
			}
			ObjectId commitId = advertised.getObjectId();
			result.put("headSha", commitId.name());

			String branchAction;
			try {
				if (existing == null) {
					RevCommit commit;
					try (RevWalk walk = new RevWalk(repository)) {
						commit = walk.parseCommit(commitId);
					}
					new CreateLocalBranchOperation(repository, branch, commit).execute(monitor);
					branchAction = "created";
				} else if (commitId.equals(existing.getObjectId())) {
					branchAction = "unchanged";
				} else if (onBranch) {
					MergeResult merged = fastForwardCheckedOut(repository, branch, number, monitor);
					MergeStatus status = merged == null ? null : merged.getMergeStatus();
					if (status == MergeStatus.CHECKOUT_CONFLICT) {
						return McpToolResult.error(
								"The commits were fetched, but uncommitted changes in the working tree are in the way of updating the checked out branch '%s', so nothing was changed. Commit or revert them first: %s."
										.formatted(branch, merged.getCheckoutConflicts()));
					}
					branchAction = status == MergeStatus.FAST_FORWARD ? "fastForwarded"
							: status == MergeStatus.ALREADY_UP_TO_DATE ? "unchanged" : null;
				} else {
					branchAction = fastForward(repository, branchRef, existing, commitId, number);
				}
			} catch (CoreException | IOException e) {
				throw new McpToolException("The commits were fetched, but the branch '%s' could not be updated"
						.formatted(branch), e);
			}
			if (branchAction == null) {
				return McpToolResult.error(
						"The commits were fetched, but the local branch '%s' has commits that are not in the pull request, so it was left alone. Pass 'branch' to use another name."
								.formatted(branch));
			}
			result.put("branchAction", branchAction);

			if (!checkout || onBranch) {
				return McpToolResult.of(result.put("checkedOut", Boolean.valueOf(onBranch))
						.put("note", onBranch ? "The working tree was already on the branch and now has the pull request's commits."
								: "The branch was fetched and not checked out. Switch with eclipse_checkout when needed.")
						.toString());
			}
			boolean ok;
			try {
				ok = GitOperations.describe(GitOperations.checkout(repository, branch, monitor), result);
			} catch (CoreException e) {
				return McpToolResult.error("The branch '%s' was %s, but checking it out failed: %s"
						.formatted(branch, branchAction, e.getMessage()));
			}
			return McpToolResult.of(result.put("checkedOut", Boolean.valueOf(ok))
					.put("note", ok
							? "The affected projects were refreshed as part of the switch, so problem markers describe the pull request once a build has run."
							: "The branch holds the pull request, but the switch did not complete. The working tree is as it was, and the conflicting paths are listed.")
					.toString());
		}

		private static McpToolResult dryRun(JsonObject result, URIish uri, String ref, Ref existing, boolean onBranch,
				boolean checkout) {
			String remoteError = null;
			String headSha = null;
			try {
				Ref advertised = Git.lsRemoteRepository().setRemote(uri.toPrivateString())
						.setCredentialsProvider(new StoredCredentials())
						.setTimeout(CallBudget.maxWaitSeconds()).callAsMap().get(ref);
				headSha = advertised == null || advertised.getObjectId() == null ? null : advertised.getObjectId().name();
			} catch (Exception e) {
				remoteError = e.getMessage();
			}
			String branchAction;
			if (existing == null) {
				branchAction = "create";
			} else if (headSha != null && headSha.equals(existing.getObjectId().name())) {
				branchAction = "unchanged";
			} else {
				branchAction = "fastForwardIfPossible";
			}
			String note;
			if (remoteError != null) {
				note = "Nothing was fetched. The remote could not be asked whether it advertises the pull request; the fetch would fail the same way.";
			} else if (headSha == null) {
				note = "Nothing was fetched. The remote does not advertise %s, so the fetch would fail; check the number and the remote."
						.formatted(ref);
			} else {
				note = "Nothing was fetched. Pass dryRun false to fetch the pull request into the branch.";
			}
			return McpToolResult.of(result.put("headSha", headSha)
					.put("advertised", Boolean.valueOf(headSha != null))
					.put("remoteError", remoteError)
					.put("branchAction", branchAction)
					.put("wouldCheckout", Boolean.valueOf(checkout && !onBranch))
					.put("note", note)
					.toString());
		}

		/** Fast-forwards a branch that is not checked out; {@code null} when it is not an ancestor. */
		private static String fastForward(Repository repository, String branchRef, Ref existing, ObjectId commitId,
				int number) throws IOException {
			RefUpdate update = repository.updateRef(branchRef);
			update.setNewObjectId(commitId);
			update.setExpectedOldObjectId(existing.getObjectId());
			update.setRefLogMessage("fetch pull request " + number, false);
			return switch (update.update()) {
			case FAST_FORWARD -> "fastForwarded";
			case NO_CHANGE -> "unchanged";
			case REJECTED -> null;
			default -> throw new IOException("Updating the branch answered " + update.getResult());
			};
		}

		/** Whether the pull request comes from the base, main or master branch of another repository. */
		private static boolean isMainOfAFork(GitHubPullRequests.PullRequest pr, URIish remote) {
			String path = remote.getPath() == null ? "" : remote.getPath().replaceAll("(\\.git)?/*$", "");
			boolean fork = pr.headRepository() == null
					|| !("/" + path).toLowerCase(Locale.ROOT).endsWith("/" + pr.headRepository().toLowerCase(Locale.ROOT));
			return fork && (pr.headBranch().equals(pr.baseBranch()) || pr.headBranch().equals("main")
					|| pr.headBranch().equals(Constants.MASTER));
		}

		/** Fast-forwards the checked out branch through EGit, so the working tree follows. */
		private static MergeResult fastForwardCheckedOut(Repository repository, String branch, int number,
				IProgressMonitor monitor) throws CoreException {
			MergeOperation merge = new MergeOperation(repository, Constants.FETCH_HEAD);
			merge.setFastForwardMode(FastForwardMode.FF_ONLY);
			merge.setMessage("fetch pull request " + number + " into " + branch);
			GitOperations.execute(merge, monitor);
			return merge.getResult();
		}

		private static JsonObject describe(GitHubPullRequests.PullRequest pr) {
			if (pr == null) {
				return null;
			}
			return new JsonObject().put("title", pr.title()).put("state", pr.state())
					.put("draft", Boolean.valueOf(pr.draft())).put("author", pr.author())
					.put("headRepository", pr.headRepository()).put("headBranch", pr.headBranch())
					.put("headSha", pr.headSha()).put("baseBranch", pr.baseBranch()).put("url", pr.url());
		}

		private static String fullBranch(Repository repository) {
			try {
				return repository.getFullBranch();
			} catch (IOException e) {
				return null;
			}
		}

		private static String remoteNames(Repository repository) {
			try {
				return RemoteConfig.getAllRemoteConfigs(repository.getConfig()).stream().map(RemoteConfig::getName)
						.toList().toString();
			} catch (URISyntaxException e) {
				return "unreadable";
			}
		}
	}
}
