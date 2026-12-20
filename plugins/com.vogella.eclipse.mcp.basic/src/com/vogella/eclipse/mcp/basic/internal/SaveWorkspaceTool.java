package com.vogella.eclipse.mcp.basic.internal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.Deadline;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Saves the workspace on demand, the way shutting down does.
 */
public final class SaveWorkspaceTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_save_workspace";
	}

	@Override
	public String getDescription() {
		return "Saves the workspace and reports the status of each save participant. MODIFIES THE WORKSPACE METADATA; a full save also PRUNES LOCAL HISTORY, deleting file versions. Dry run by default. For timing compare saveMillis, not waitedForRuleMillis; repeated saves are much cheaper than the first.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "mode":           {"type":"string","enum":["full","snapshot"],"default":"full","description":"full: the exit-time save, prunes history. snapshot: only changes, no pruning."},
				    "timeoutSeconds": {"type":"integer","default":25,"minimum":1,"maximum":600,"description":"Then answers with state running; the save continues."},
				    "dryRun":         {"type":"boolean","default":true,"description":"Report what a save would do; false saves."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		boolean full = !"snapshot".equals(args.getString("mode", "full"));
		int timeoutSeconds = CallBudget.boundedWaitSeconds(args.getInt("timeoutSeconds", 25, 1, 600));
		if (args.getBoolean("dryRun", true)) {
			return McpToolResult.of(preview(full).toString());
		}

		CountDownLatch done = new CountDownLatch(1);
		IStatus[] outcome = new IStatus[1];
		// the wait for the rule and the save itself, kept apart: a save that queues
		// behind a build reports the build in its duration otherwise
		long[] saveMillis = new long[1];
		long[] waitedForRule = new long[1];
		JsonObject before = WorkspaceJobs.snapshot();
		long requestedAt = Deadline.now();
		Job job = Job.create("MCP workspace save", progress -> {
			waitedForRule[0] = Deadline.millisSince(requestedAt);
			long startedAt = Deadline.now();
			try {
				outcome[0] = ResourcesPlugin.getWorkspace().save(full, progress);
			} catch (CoreException e) {
				outcome[0] = e.getStatus();
			} finally {
				saveMillis[0] = Deadline.millisSince(startedAt);
				done.countDown();
			}
			return Status.OK_STATUS;
		});
		// the root rule is what the save takes internally; asking for it here means
		// the job queues behind other workspace work instead of fighting it
		job.setRule(ResourcesPlugin.getWorkspace().getRoot());
		job.setUser(false);
		job.schedule();

		boolean finished;
		try {
			finished = done.await(timeoutSeconds, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return McpToolResult.error("Interrupted while waiting for the save.");
		}
		JsonObject result = new JsonObject().put("mode", full ? "full" : "snapshot")
				.put("jobsWhenRequested", before);
		if (!finished) {
			return McpToolResult.of(result.put("state", "running")
					.put("waitedSeconds", Integer.valueOf(timeoutSeconds))
					.put("note",
							"Still saving after %d seconds, and it holds the workspace rule until it finishes, so anything else touching the workspace waits. Ask again with a longer timeoutSeconds to see the outcome."
									.formatted(Integer.valueOf(timeoutSeconds)))
					.toString());
		}
		return McpToolResult.of(result.put("state", "done")
				.put("saveMillis", Long.valueOf(saveMillis[0]))
				.put("waitedForRuleMillis", Long.valueOf(waitedForRule[0]))
				.put("elapsedMillis", Long.valueOf(saveMillis[0] + waitedForRule[0]))
				.put("status", describe(outcome[0]))
				.put("note", note(full) + timing(waitedForRule[0], before))
				.toString());
	}

	/**
	 * What a save would work on, since a save has no list of items to show.
	 * <p>
	 * A full save prunes local history by the workspace policy, so the figures show how much history that touches.
	 */
	private static JsonObject preview(boolean full) {
		var workspace = ResourcesPlugin.getWorkspace();
		var description = workspace.getDescription();
		int open = 0;
		for (var project : workspace.getRoot().getProjects()) {
			if (project.isOpen()) {
				open++;
			}
		}
		JsonObject json = new JsonObject().put("mode", full ? "full" : "snapshot")
				.put("dryRun", Boolean.TRUE)
				.put("projects", new JsonObject().put("total",
						Integer.valueOf(workspace.getRoot().getProjects().length)).put("open", Integer.valueOf(open)))
				.put("markers", markers())
				.put("autoBuilding", Boolean.valueOf(workspace.isAutoBuilding()))
				.put("jobs", WorkspaceJobs.snapshot());
		if (full) {
			json.put("localHistory", history(description));
		}
		return json.put("note", "Nothing was saved. " + note(full) + " Pass dryRun false to carry it out.");
	}

	/** The markers a full save writes out, which is the bulk of visitAndSave. */
	private static Object markers() {
		try {
			return Integer.valueOf(ResourcesPlugin.getWorkspace().getRoot()
					.findMarkers(null, true, org.eclipse.core.resources.IResource.DEPTH_INFINITE).length);
		} catch (CoreException | RuntimeException e) {
			return null;
		}
	}

	/**
	 * How much local history there is and what the policy would keep, which is the
	 * part of a full save that deletes something.
	 */
	private static JsonObject history(org.eclipse.core.resources.IWorkspaceDescription description) {
		JsonObject json = new JsonObject()
				.put("maxFileStates", Integer.valueOf(description.getMaxFileStates()))
				.put("maxFileStateSize", Long.valueOf(description.getMaxFileStateSize()))
				.put("longevityDays", Long.valueOf(description.getFileStateLongevity() / (24L * 60 * 60 * 1000)));
		var location = ResourcesPlugin.getWorkspace().getRoot().getLocation();
		if (location == null) {
			return json;
		}
		Path store = location.toFile().toPath()
				.resolve(".metadata/.plugins/org.eclipse.core.resources/.history");
		if (!Files.isDirectory(store)) {
			return json.put("bytes", Long.valueOf(0)).put("files", Integer.valueOf(0));
		}
		long bytes = 0;
		int files = 0;
		try (var walk = Files.walk(store)) {
			for (var it = walk.filter(Files::isRegularFile).iterator(); it.hasNext();) {
				files++;
				bytes += it.next().toFile().length();
			}
		} catch (IOException | RuntimeException e) {
			return json.put("note", "The history store could not be measured: " + e.getMessage());
		}
		return json.put("bytes", Long.valueOf(bytes)).put("files", Integer.valueOf(files))
				.put("note",
						"A full save applies the policy above to these files and deletes what falls outside it. That is the one part of a save that removes something a person might want back.");
	}

	/** Says whether the number can be compared with another one. */
	private static String timing(long waitedForRule, JsonObject before) {
		if (waitedForRule < 200) {
			return " The save took the workspace rule immediately, so saveMillis is the save alone.";
		}
		return " It waited %d ms for the workspace rule before saving anything, which is time that belongs to whatever held the rule, a build above all; jobsWhenRequested says what was running. Compare saveMillis, not elapsedMillis."
				.formatted(Long.valueOf(waitedForRule));
	}

	private static String note(boolean full) {
		if (full) {
			return "This was the full save an exit performs: the tree, the markers and the sync info of every project were rewritten, the snapshots were reset and the local history was pruned by policy. Running it again measures the same work, which is what makes it usable for profiling; each run also does that work for real.";
		}
		return "A snapshot appends what changed since the last full save and prunes nothing, so it is cheap and is what the workspace does on its own from time to time.";
	}

	/**
	 * The status with its children.
	 * <p>
	 * Save participants are merged, so a plug-in that complains while saving appears here by name.
	 */
	private static JsonObject describe(IStatus status) {
		if (status == null) {
			return null;
		}
		JsonObject json = new JsonObject().put("severity", severity(status.getSeverity()))
				.put("plugin", status.getPlugin())
				.put("message", status.getMessage());
		if (status.getException() != null) {
			json.put("exception", String.valueOf(status.getException()));
		}
		if (status.getChildren().length > 0) {
			JsonArray children = new JsonArray();
			for (IStatus child : status.getChildren()) {
				children.add(describe(child));
			}
			json.put("children", children);
		}
		return json;
	}

	private static String severity(int severity) {
		return switch (severity) {
		case IStatus.ERROR -> "error";
		case IStatus.WARNING -> "warning";
		case IStatus.INFO -> "info";
		case IStatus.CANCEL -> "cancel";
		default -> "ok";
		};
	}
}
