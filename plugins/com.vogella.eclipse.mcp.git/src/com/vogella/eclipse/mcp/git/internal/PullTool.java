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
		return "eclipse_pull"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Brings the main (or master, or given) branch of one repository, or of all repositories registered with EGit, up to date with its remote: a fetch followed by a FAST-FORWARD ONLY update. CHANGES THE REPOSITORIES AND, WHERE THAT BRANCH IS CHECKED OUT OR checkout IS SET, THE WORKING TREE, and runs as a DRY RUN unless dryRun is set to false; the dry run asks the remote but fetches nothing. Nothing is ever merged, rebased, discarded or pushed: a diverged or ahead branch, a working tree with uncommitted changes to tracked files that would have to change, and a branch checked out in another worktree are skipped and reported per repository. It goes through EGit, so the affected projects refresh, and no dialog is opened: only credentials from an SSH agent, an SSH key without passphrase or .netrc are used, and a repository needing more fails. A run that outlasts the wait answers with a runId; call again with that runId to read the rest. Needs EGit installed."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "all":            {"type":"boolean","default":false,"description":"Update every repository registered with EGit."},
				    "project":        {"type":"string","description":"Project whose repository to update."},
				    "directory":      {"type":"string","description":"Working tree or .git directory of the repository to update."},
				    "remote":         {"type":"string","default":"origin","description":"Remote to update from. A repository with a single remote uses that one when this is left out."},
				    "branch":         {"type":"string","description":"Branch to update. Defaults to the remote's default branch, else main, else master."},
				    "checkout":       {"type":"boolean","default":false,"description":"Also switch the working tree to the branch."},
				    "dryRun":         {"type":"boolean","default":true,"description":"Report what would happen without fetching or changing anything."},
				    "timeoutSeconds": {"type":"integer","default":25,"minimum":0,"description":"How long to wait before answering with a runId."},
				    "maxResults":     {"type":"integer","default":100,"minimum":1,"maximum":1000,"description":"Most repositories listed; total counts all of them."},
				    "runId":          {"type":"string","description":"Read an earlier run instead of starting one."},
				    "cancel":         {"type":"boolean","default":false,"description":"With runId, cancel that run."}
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
		return Pull.call(arguments, monitor);
	}

	private static final class Pull {

		private static final int KEPT_RUNS = 20;

		private static final AtomicInteger IDS = new AtomicInteger();

		private static final Map<String, Run> RUNS = new LinkedHashMap<>();

		private record Request(String remote, String branch, boolean checkout, boolean dryRun) {
		}

		private static final class Run extends Job {

			private final String id = "pull-" + IDS.incrementAndGet(); //$NON-NLS-1$

			private final List<String> targets;

			private final Request request;

			private final List<JsonObject> done = new ArrayList<>();

			private volatile boolean finished;

			private volatile boolean cancelled;

			Run(List<String> targets, Request request) {
				super("Updating git repositories"); //$NON-NLS-1$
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
				JsonObject result = new JsonObject().put("runId", id) //$NON-NLS-1$
						.put("dryRun", Boolean.valueOf(request.dryRun())) //$NON-NLS-1$
						.put("running", Boolean.valueOf(!ended)) //$NON-NLS-1$
						.put("cancelled", Boolean.valueOf(cancelled || ended && completed < targets.size())) //$NON-NLS-1$
						.put("total", Integer.valueOf(targets.size())) //$NON-NLS-1$
						.put("completed", Integer.valueOf(completed)) //$NON-NLS-1$
						.put("truncated", Boolean.valueOf(completed > repositories.size())) //$NON-NLS-1$
						.put("repositories", repositories); //$NON-NLS-1$
				if (!ended) {
					result.put("note", "Still running. Call eclipse_pull again with this runId."); //$NON-NLS-1$ //$NON-NLS-2$
				}
				return result;
			}
		}

		static McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
			ToolArguments args = ToolArguments.of(arguments);
			int wait = CallBudget.boundedWaitSeconds(args.getInt("timeoutSeconds", 25, 0, 3600)); //$NON-NLS-1$
			int maxResults = args.getInt("maxResults", 100, 1, 1000); //$NON-NLS-1$
			String runId = args.getString("runId"); //$NON-NLS-1$
			Run run;
			if (runId != null) {
				synchronized (RUNS) {
					run = RUNS.get(runId);
				}
				if (run == null) {
					return McpToolResult.error("There is no run '%s'.".formatted(runId)); //$NON-NLS-1$
				}
				if (args.getBoolean("cancel", false)) { //$NON-NLS-1$
					run.cancel();
				}
			} else {
				List<String> targets;
				if (args.getBoolean("all", false)) { //$NON-NLS-1$
					targets = List.copyOf(RepositoryUtil.INSTANCE.getConfiguredRepositories());
				} else {
					RepositoryLookup.Result found = RepositoryLookup.find(args.getString("project"), //$NON-NLS-1$
							args.getString("directory")); //$NON-NLS-1$
					if (found.failed()) {
						return McpToolResult.error(RepositoryLookup.NO_REPOSITORY + " Or pass 'all' true."); //$NON-NLS-1$
					}
					targets = List.of(found.repository().getDirectory().getAbsolutePath());
				}
				Request request = new Request(args.getString("remote"), args.getString("branch"), //$NON-NLS-1$ //$NON-NLS-2$
						args.getBoolean("checkout", false), args.getBoolean("dryRun", true)); //$NON-NLS-1$ //$NON-NLS-2$
				synchronized (RUNS) {
					for (Run other : RUNS.values()) {
						if (!request.dryRun() && !other.request.dryRun() && other.getState() != Job.NONE) {
							return McpToolResult.error("Run '%s' is still updating repositories. Read or cancel it first." //$NON-NLS-1$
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
			JsonObject entry = new JsonObject().put("repository", target); //$NON-NLS-1$
			try {
				Repository repository = EGit.lookup(null, target);
				if (repository == null) {
					return outcome(entry, "failed", "That is not a git repository."); //$NON-NLS-1$ //$NON-NLS-2$
				}
				if (!repository.isBare()) {
					entry.put("repository", repository.getWorkTree().getAbsolutePath()); //$NON-NLS-1$
				}
				return update(repository, entry, request, monitor);
			} catch (InvocationTargetException e) {
				Throwable cause = e.getCause() == null ? e : e.getCause();
				return outcome(entry, "failed", "The fetch failed: " + cause.getMessage()); //$NON-NLS-1$ //$NON-NLS-2$
			} catch (Exception e) {
				// one failing repository must not stop the others
				return outcome(entry, "failed", String.valueOf(e.getMessage())); //$NON-NLS-1$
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
				return outcome(entry, "skipped", "There is no remote '%s'.".formatted(wanted)); //$NON-NLS-1$ //$NON-NLS-2$
			}
			entry.put("remote", remote.getName()); //$NON-NLS-1$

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
				return outcome(entry, "skipped", "The remote has neither a default branch, main nor master."); //$NON-NLS-1$ //$NON-NLS-2$
			}
			String remoteRef = Constants.R_HEADS + branch;
			Ref there = advertised != null ? advertised.get(remoteRef)
					: fetched == null ? null : fetched.getAdvertisedRef(remoteRef);
			entry.put("branch", branch); //$NON-NLS-1$
			if (there == null || there.getObjectId() == null) {
				return outcome(entry, "skipped", "The remote has no branch '%s'.".formatted(branch)); //$NON-NLS-1$ //$NON-NLS-2$
			}
			ObjectId newId = there.getObjectId();
			String localRef = Constants.R_HEADS + branch;
			Ref local = repository.exactRef(localRef);
			boolean current = !repository.isBare() && localRef.equals(repository.getFullBranch());
			boolean switching = request.checkout() && !current && !repository.isBare();
			entry.put("currentBranch", repository.getBranch()) //$NON-NLS-1$
					.put("from", local == null ? null : local.getObjectId().name()) //$NON-NLS-1$
					.put("to", newId.name()); //$NON-NLS-1$

			boolean moves = local == null || !newId.equals(local.getObjectId());
			if (local == null && !request.checkout()) {
				return outcome(entry, "skipped", "There is no local branch '%s'. Pass checkout true to create it." //$NON-NLS-1$ //$NON-NLS-2$
						.formatted(branch));
			}
			if (local != null && moves) {
				if (!repository.getObjectDatabase().has(newId)) {
					if (!request.dryRun()) {
						return outcome(entry, "failed", "The fetch did not bring the remote commit; check the fetch refspec."); //$NON-NLS-1$ //$NON-NLS-2$
					}
					entry.put("fastForwardChecked", Boolean.FALSE); //$NON-NLS-1$
				} else {
					try (RevWalk walk = new RevWalk(repository)) {
						RevCommit mine = walk.parseCommit(local.getObjectId());
						RevCommit theirs = walk.parseCommit(newId);
						int ahead = RevWalkUtils.count(walk, mine, theirs);
						int behind = RevWalkUtils.count(walk, theirs, mine);
						if (ahead > 0 && behind > 0 && (cutShort(repository, mine, theirs) || cutShort(repository, theirs, mine))) {
							return outcome(entry, "skipped", //$NON-NLS-1$
									"cannot determine: shallow clone whose history ends before the two sides meet. Run 'git fetch --unshallow %s' and pull again." //$NON-NLS-1$
											.formatted(remote.getName()));
						}
						entry.put("ahead", Integer.valueOf(ahead)).put("behind", Integer.valueOf(behind)); //$NON-NLS-1$ //$NON-NLS-2$
						if (ahead > 0 && behind > 0) {
							return outcome(entry, "skipped", "diverged"); //$NON-NLS-1$ //$NON-NLS-2$
						}
						if (ahead > 0) {
							if (!switching) {
								return outcome(entry, "skipped", "ahead of the remote"); //$NON-NLS-1$ //$NON-NLS-2$
							}
							moves = false;
						}
					}
				}
			}
			if (!moves && !switching) {
				return outcome(entry, "upToDate", null); //$NON-NLS-1$
			}
			if (switching || current && moves) {
				if (repository.getRepositoryState() != RepositoryState.SAFE) {
					return outcome(entry, "skipped", "The repository is in state " + repository.getRepositoryState()); //$NON-NLS-1$ //$NON-NLS-2$
				}
				try (Git git = new Git(repository)) {
					if (git.status().call().hasUncommittedChanges()) {
						return outcome(entry, "skipped", "dirty: uncommitted changes to tracked files"); //$NON-NLS-1$ //$NON-NLS-2$
					}
				}
			}
			if (!current) {
				String other = checkedOutIn(repository, localRef);
				if (other != null) {
					return outcome(entry, "skipped", "'%s' is checked out in another worktree: %s".formatted(branch, other)); //$NON-NLS-1$ //$NON-NLS-2$
				}
			}
			if (request.dryRun()) {
				return outcome(entry, moves ? "wouldUpdate" : "wouldCheckout", null); //$NON-NLS-1$ //$NON-NLS-2$
			}
			if (moves) {
				if (current) {
					MergeOperation merge = new MergeOperation(repository, newId.name());
					merge.setFastForwardMode(FastForwardMode.FF_ONLY);
					merge.execute(monitor);
					MergeResult merged = merge.getResult();
					if (merged == null || !merged.getMergeStatus().isSuccessful()) {
						return outcome(entry, "failed", "The fast-forward answered " //$NON-NLS-1$ //$NON-NLS-2$
								+ (merged == null ? "nothing" : merged.getMergeStatus() + " " + merged.getFailingPaths())); //$NON-NLS-1$ //$NON-NLS-2$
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
					return outcome(entry, "failed", "%sThe checkout answered %s %s".formatted( //$NON-NLS-1$ //$NON-NLS-2$
							moves ? "The branch was updated. " : "", checkout.getStatus(), checkout.getConflictList())); //$NON-NLS-1$ //$NON-NLS-2$
				}
				entry.put("checkedOut", Boolean.TRUE); //$NON-NLS-1$
			}
			return outcome(entry, moves ? "updated" : "checkedOut", null); //$NON-NLS-1$ //$NON-NLS-2$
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
			update.setRefLogMessage("eclipse_pull: fast-forward", false); //$NON-NLS-1$
			RefUpdate.Result result = update.update();
			if (result != RefUpdate.Result.NEW && result != RefUpdate.Result.FAST_FORWARD) {
				throw new IOException("Updating the branch answered " + result); //$NON-NLS-1$
			}
		}

		private static String defaultBranch(Repository repository, String remote, Map<String, Ref> advertised,
				FetchResult fetched) throws IOException, GitAPIException {
			String prefix = Constants.R_REMOTES + remote + "/"; //$NON-NLS-1$
			Ref head = repository.exactRef(prefix + Constants.HEAD);
			if (head != null && head.isSymbolic() && head.getTarget().getName().startsWith(prefix)) {
				return head.getTarget().getName().substring(prefix.length());
			}
			Ref there = advertised != null ? advertised.get(Constants.HEAD)
					: fetched == null ? null : fetched.getAdvertisedRef(Constants.HEAD);
			if (there != null && there.isSymbolic() && there.getTarget().getName().startsWith(Constants.R_HEADS)) {
				return there.getTarget().getName().substring(Constants.R_HEADS.length());
			}
			for (String name : List.of("main", Constants.MASTER)) { //$NON-NLS-1$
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
			File[] linked = common.resolve("worktrees").toFile().listFiles(File::isDirectory); //$NON-NLS-1$
			if (linked != null) {
				for (File directory : linked) {
					gitDirs.add(directory.toPath());
				}
			}
			for (Path gitDir : gitDirs) {
				Path head = gitDir.resolve(Constants.HEAD);
				if (Files.isRegularFile(head) && !gitDir.toRealPath().equals(own)
						&& Files.readString(head).strip().equals("ref: " + localRef)) { //$NON-NLS-1$
					return gitDir.toString();
				}
			}
			return null;
		}

		private static JsonObject outcome(JsonObject entry, String status, String reason) {
			entry.put("status", status); //$NON-NLS-1$
			if (reason != null) {
				entry.put("reason", reason); //$NON-NLS-1$
			}
			return entry;
		}
	}
}
