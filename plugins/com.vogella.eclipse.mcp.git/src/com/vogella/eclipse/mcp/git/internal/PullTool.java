package com.vogella.eclipse.mcp.git.internal;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.SubMonitor;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.egit.core.RepositoryUtil;
import org.eclipse.egit.core.op.BranchOperation;
import org.eclipse.egit.core.op.FetchOperation;
import org.eclipse.egit.core.op.MergeOperation;
import org.eclipse.jgit.api.CheckoutResult;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeCommand.FastForwardMode;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.ConfigConstants;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.RepositoryState;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.revwalk.RevWalkUtils;
import org.eclipse.jgit.transport.FetchResult;
import org.eclipse.jgit.transport.NetRCCredentialsProvider;
import org.eclipse.jgit.transport.RemoteConfig;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Fetches repositories and fast-forwards their main branch through EGit.
 */
public final class PullTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_pull";
	}

	@Override
	public String getDescription() {
		return "Fetches and FAST-FORWARDS the default or given branch of one or all EGit repositories. CHANGES THE REPOSITORIES AND POSSIBLY THE WORKING TREE; DRY RUN unless dryRun is false. Never merges, rebases, discards or pushes; repositories that cannot be fast-forwarded are skipped and reported. Credentials only from SSH agent, passphrase-less key or .netrc. A long run answers with a runId.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "all":            {"type":"boolean","default":false,"description":"Update every repository registered with EGit."},
				    "project":        {"type":"string","description":"Project whose repository to update."},
				    "directory":      {"type":"string","description":"Working tree or .git directory."},
				    "remote":         {"type":"string","default":"origin","description":"A single remote is used when omitted."},
				    "branch":         {"type":"string","description":"Defaults to the remote's default branch, else main or master."},
				    "checkout":       {"type":"boolean","default":false,"description":"Also switch to the branch."},
				    "dryRun":         {"type":"boolean","default":true},
				    "timeoutSeconds": {"type":"integer","default":25,"minimum":0,"description":"Wait before answering with a runId."},
				    "maxResults":     {"type":"integer","default":100,"minimum":1,"maximum":1000,"description":"Repositories listed."},
				    "runId":          {"type":"string","description":"Read an earlier run instead of starting one."},
				    "cancel":         {"type":"boolean","default":false,"description":"With runId, cancel that run."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		if (!EGit.isAvailable()) {
			return McpToolResult.error(EGit.unavailable());
		}
		// the JGit types live in a nested class, which is only loaded and verified once EGit is known to be there
		return Pull.call(arguments, monitor);
	}

	private static final class Pull {

		private static final int KEPT_RUNS = 20;

		private static final AtomicInteger IDS = new AtomicInteger();

		private static final Map<String, Run> RUNS = new LinkedHashMap<>();

		private record Request(String remote, String branch, boolean checkout, boolean dryRun) {
		}

		private static final class Run extends Job {

			private final String id = "pull-" + IDS.incrementAndGet();

			private final List<String> targets;

			private final Request request;

			private final List<JsonObject> done = new ArrayList<>();

			private volatile boolean finished;

			private volatile boolean cancelled;

			Run(List<String> targets, Request request) {
				super("Updating git repositories");
				this.targets = targets;
				this.request = request;
			}

			@Override
			protected IStatus run(IProgressMonitor monitor) {
				SubMonitor progress = SubMonitor.convert(monitor, targets.size());
				try {
					for (String target : targets) {
						if (progress.isCanceled()) {
							cancelled = true;
							return Status.CANCEL_STATUS;
						}
						JsonObject entry = update(target, request, progress.split(1, SubMonitor.SUPPRESS_ISCANCELED));
						synchronized (done) {
							done.add(entry);
						}
					}
					return Status.OK_STATUS;
				} finally {
					finished = true;
				}
			}

			JsonObject report(int maxResults) {
				// read the flag first, so that a finished run is never reported with entries missing
				boolean ended = finished || getState() == Job.NONE;
				JsonArray repositories = new JsonArray();
				int completed;
				synchronized (done) {
					done.stream().limit(maxResults).forEach(repositories::add);
					completed = done.size();
				}
				JsonObject result = new JsonObject().put("runId", id)
						.put("dryRun", Boolean.valueOf(request.dryRun()))
						.put("running", Boolean.valueOf(!ended))
						.put("cancelled", Boolean.valueOf(cancelled || ended && completed < targets.size()))
						.put("total", Integer.valueOf(targets.size()))
						.put("completed", Integer.valueOf(completed))
						.put("truncated", Boolean.valueOf(completed > repositories.size()))
						.put("repositories", repositories);
				if (!ended) {
					result.put("note", "Still running. Call eclipse_pull again with this runId.");
				}
				return result;
			}
		}

		static McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
			ToolArguments args = ToolArguments.of(arguments);
			int wait = CallBudget.boundedWaitSeconds(args.getInt("timeoutSeconds", 25, 0, 3600));
			int maxResults = args.getInt("maxResults", 100, 1, 1000);
			String runId = args.getString("runId");
			Run run;
			if (runId != null) {
				synchronized (RUNS) {
					run = RUNS.get(runId);
				}
				if (run == null) {
					return McpToolResult.error("There is no run '%s'.".formatted(runId));
				}
				if (args.getBoolean("cancel", false)) {
					run.cancel();
				}
			} else {
				List<String> targets;
				if (args.getBoolean("all", false)) {
					targets = List.copyOf(RepositoryUtil.INSTANCE.getConfiguredRepositories());
				} else {
					RepositoryLookup.Result found = RepositoryLookup.find(args.getString("project"),
							args.getString("directory"));
					if (found.failed()) {
						return McpToolResult.error(RepositoryLookup.NO_REPOSITORY + " Or pass 'all' true.");
					}
					targets = List.of(found.repository().getDirectory().getAbsolutePath());
				}
				Request request = new Request(args.getString("remote"), args.getString("branch"),
						args.getBoolean("checkout", false), args.getBoolean("dryRun", true));
				synchronized (RUNS) {
					for (Run other : RUNS.values()) {
						if (!request.dryRun() && !other.request.dryRun() && other.getState() != Job.NONE) {
							return McpToolResult.error("Run '%s' is still updating repositories. Read or cancel it first."
									.formatted(other.id));
						}
					}
					run = new Run(targets, request);
					RUNS.put(run.id, run);
					var oldest = RUNS.values().iterator();
					while (RUNS.size() > KEPT_RUNS && oldest.hasNext()) {
						if (oldest.next().getState() == Job.NONE) {
							oldest.remove();
						}
					}
					run.schedule();
				}
			}
			if (wait > 0) {
				try {
					run.join(wait * 1000L, monitor);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				} catch (org.eclipse.core.runtime.OperationCanceledException e) {
					// the run goes on, and the answer carries its id
				}
			}
			return McpToolResult.of(run.report(maxResults).toString());
		}

		private static JsonObject update(String target, Request request, IProgressMonitor monitor) {
			JsonObject entry = new JsonObject().put("repository", target);
			try {
				Repository repository = EGit.lookup(null, target);
				if (repository == null) {
					return outcome(entry, "failed", "That is not a git repository.");
				}
				if (!repository.isBare()) {
					entry.put("repository", repository.getWorkTree().getAbsolutePath());
				}
				return update(repository, entry, request, monitor);
			} catch (InvocationTargetException e) {
				Throwable cause = e.getCause() == null ? e : e.getCause();
				return outcome(entry, "failed", "The fetch failed: " + cause.getMessage());
			} catch (Exception e) {
				// one failing repository must not stop the others
				return outcome(entry, "failed", String.valueOf(e.getMessage()));
			}
		}

		private static JsonObject update(Repository repository, JsonObject entry, Request request,
				IProgressMonitor monitor)
				throws Exception {
			List<RemoteConfig> remotes = RemoteConfig.getAllRemoteConfigs(repository.getConfig()).stream()
					.filter(remote -> !remote.getURIs().isEmpty()).toList();
			String wanted = request.remote() == null ? Constants.DEFAULT_REMOTE_NAME : request.remote();
			RemoteConfig remote = remotes.stream().filter(r -> r.getName().equals(wanted)).findFirst()
					.orElse(request.remote() == null && remotes.size() == 1 ? remotes.get(0) : null);
			if (remote == null) {
				return outcome(entry, "skipped", "There is no remote '%s'.".formatted(wanted));
			}
			entry.put("remote", remote.getName());

			Map<String, Ref> advertised = null;
			FetchResult fetched = null;
			if (request.dryRun()) {
				try (Git git = new Git(repository)) {
					advertised = git.lsRemote().setRemote(remote.getName())
							.setCredentialsProvider(new NetRCCredentialsProvider())
							.setTimeout(CallBudget.maxWaitSeconds()).callAsMap();
				}
			} else {
				FetchOperation fetch = new FetchOperation(repository, remote, CallBudget.maxWaitSeconds(), false);
				// answers nothing it was not configured with, so that no prompt can open a dialog
				fetch.setCredentialsProvider(new NetRCCredentialsProvider());
				fetch.run(monitor);
				fetched = fetch.getOperationResult();
			}

			String branch = request.branch();
			if (branch == null) {
				branch = defaultBranch(repository, remote.getName(), advertised, fetched);
			}
			if (branch == null) {
				return outcome(entry, "skipped", "The remote has neither a default branch, main nor master.");
			}
			String remoteRef = Constants.R_HEADS + branch;
			Ref there = advertised != null ? advertised.get(remoteRef)
					: fetched == null ? null : fetched.getAdvertisedRef(remoteRef);
			entry.put("branch", branch);
			if (there == null || there.getObjectId() == null) {
				return outcome(entry, "skipped", "The remote has no branch '%s'.".formatted(branch));
			}
			ObjectId newId = there.getObjectId();
			String localRef = Constants.R_HEADS + branch;
			Ref local = repository.exactRef(localRef);
			boolean current = !repository.isBare() && localRef.equals(repository.getFullBranch());
			boolean switching = request.checkout() && !current && !repository.isBare();
			entry.put("currentBranch", repository.getBranch())
					.put("from", local == null ? null : local.getObjectId().name())
					.put("to", newId.name());

			boolean moves = local == null || !newId.equals(local.getObjectId());
			if (local == null && !request.checkout()) {
				return outcome(entry, "skipped", "There is no local branch '%s'. Pass checkout true to create it."
						.formatted(branch));
			}
			if (local != null && moves) {
				if (!repository.getObjectDatabase().has(newId)) {
					if (!request.dryRun()) {
						return outcome(entry, "failed", "The fetch did not bring the remote commit; check the fetch refspec.");
					}
					entry.put("fastForwardChecked", Boolean.FALSE);
				} else {
					try (RevWalk walk = new RevWalk(repository)) {
						RevCommit mine = walk.parseCommit(local.getObjectId());
						RevCommit theirs = walk.parseCommit(newId);
						int ahead = RevWalkUtils.count(walk, mine, theirs);
						int behind = RevWalkUtils.count(walk, theirs, mine);
						if (ahead > 0 && behind > 0 && (cutShort(repository, mine, theirs) || cutShort(repository, theirs, mine))) {
							return outcome(entry, "skipped",
									"cannot determine: shallow clone whose history ends before the two sides meet. Run 'git fetch --unshallow %s' and pull again."
											.formatted(remote.getName()));
						}
						entry.put("ahead", Integer.valueOf(ahead)).put("behind", Integer.valueOf(behind));
						if (ahead > 0 && behind > 0) {
							return outcome(entry, "skipped", "diverged");
						}
						if (ahead > 0) {
							if (!switching) {
								return outcome(entry, "skipped", "ahead of the remote");
							}
							moves = false;
						}
					}
				}
			}
			if (!moves && !switching) {
				return outcome(entry, "upToDate", null);
			}
			if (switching || current && moves) {
				if (repository.getRepositoryState() != RepositoryState.SAFE) {
					return outcome(entry, "skipped", "The repository is in state " + repository.getRepositoryState());
				}
				try (Git git = new Git(repository)) {
					if (git.status().call().hasUncommittedChanges()) {
						return outcome(entry, "skipped", "dirty: uncommitted changes to tracked files");
					}
				}
			}
			if (!current) {
				String other = checkedOutIn(repository, localRef);
				if (other != null) {
					return outcome(entry, "skipped", "'%s' is checked out in another worktree: %s".formatted(branch, other));
				}
			}
			if (request.dryRun()) {
				return outcome(entry, moves ? "wouldUpdate" : "wouldCheckout", null);
			}
			if (moves) {
				if (current) {
					MergeOperation merge = new MergeOperation(repository, newId.name());
					merge.setFastForwardMode(FastForwardMode.FF_ONLY);
					merge.execute(monitor);
					MergeResult merged = merge.getResult();
					if (merged == null || !merged.getMergeStatus().isSuccessful()) {
						return outcome(entry, "failed", "The fast-forward answered "
								+ (merged == null ? "nothing" : merged.getMergeStatus() + " " + merged.getFailingPaths()));
					}
				} else {
					moveRef(repository, localRef, local, newId);
					if (local == null) {
						StoredConfig config = repository.getConfig();
						config.setString(ConfigConstants.CONFIG_BRANCH_SECTION, branch, ConfigConstants.CONFIG_KEY_REMOTE,
								remote.getName());
						config.setString(ConfigConstants.CONFIG_BRANCH_SECTION, branch, ConfigConstants.CONFIG_KEY_MERGE,
								localRef);
						config.save();
					}
				}
			}
			if (switching) {
				BranchOperation operation = new BranchOperation(repository, localRef);
				operation.execute(monitor);
				CheckoutResult checkout = operation.getResult(repository);
				if (checkout != null && checkout.getStatus() != CheckoutResult.Status.OK) {
					return outcome(entry, "failed", "%sThe checkout answered %s %s".formatted(
							moves ? "The branch was updated. " : "", checkout.getStatus(), checkout.getConflictList()));
				}
				entry.put("checkedOut", Boolean.TRUE);
			}
			return outcome(entry, moves ? "updated" : "checkedOut", null);
		}

		/** Whether a shallow boundary ends the history of {@code from} before it reaches that of {@code other}. */
		private static boolean cutShort(Repository repository, ObjectId from, ObjectId other) throws IOException {
			var shallow = repository.getObjectDatabase().getShallowCommits();
			if (shallow.isEmpty()) {
				return false;
			}
			try (RevWalk walk = new RevWalk(repository)) {
				walk.markStart(walk.parseCommit(from));
				walk.markUninteresting(walk.parseCommit(other));
				for (RevCommit commit : walk) {
					if (shallow.contains(commit)) {
						return true;
					}
				}
			}
			return false;
		}

		private static void moveRef(Repository repository, String localRef, Ref local, ObjectId newId)
				throws IOException {
			RefUpdate update = repository.updateRef(localRef);
			update.setNewObjectId(newId);
			update.setExpectedOldObjectId(local == null ? ObjectId.zeroId() : local.getObjectId());
			update.setRefLogMessage("eclipse_pull: fast-forward", false);
			RefUpdate.Result result = update.update();
			if (result != RefUpdate.Result.NEW && result != RefUpdate.Result.FAST_FORWARD) {
				throw new IOException("Updating the branch answered " + result);
			}
		}

		private static String defaultBranch(Repository repository, String remote, Map<String, Ref> advertised,
				FetchResult fetched) throws IOException, GitAPIException {
			Ref there = advertised != null ? advertised.get(Constants.HEAD)
					: fetched == null ? null : fetched.getAdvertisedRef(Constants.HEAD);
			if (there != null && there.isSymbolic() && there.getTarget().getName().startsWith(Constants.R_HEADS)) {
				return there.getTarget().getName().substring(Constants.R_HEADS.length());
			}
			// only a fallback: git writes it when it clones and does not follow a renamed default branch
			String prefix = Constants.R_REMOTES + remote + "/";
			Ref head = repository.exactRef(prefix + Constants.HEAD);
			if (head != null && head.isSymbolic() && head.getTarget().getName().startsWith(prefix)) {
				return head.getTarget().getName().substring(prefix.length());
			}
			for (String name : List.of("main", Constants.MASTER)) {
				if (advertised != null ? advertised.containsKey(Constants.R_HEADS + name)
						: fetched != null && fetched.getAdvertisedRef(Constants.R_HEADS + name) != null) {
					return name;
				}
			}
			return null;
		}

		/** The other worktree of this repository that has the branch checked out, or {@code null}. */
		private static String checkedOutIn(Repository repository, String localRef) throws IOException {
			Path own = repository.getDirectory().toPath().toRealPath();
			Path common = repository.getCommonDirectory().toPath();
			List<Path> gitDirs = new ArrayList<>();
			if (!repository.isBare()) {
				gitDirs.add(common);
			}
			File[] linked = common.resolve("worktrees").toFile().listFiles(File::isDirectory);
			if (linked != null) {
				for (File directory : linked) {
					gitDirs.add(directory.toPath());
				}
			}
			for (Path gitDir : gitDirs) {
				Path head = gitDir.resolve(Constants.HEAD);
				if (Files.isRegularFile(head) && !gitDir.toRealPath().equals(own)
						&& Files.readString(head).strip().equals("ref: " + localRef)) {
					return gitDir.toString();
				}
			}
			return null;
		}

		private static JsonObject outcome(JsonObject entry, String status, String reason) {
			entry.put("status", status);
			if (reason != null) {
				entry.put("reason", reason);
			}
			return entry;
		}
	}
}
