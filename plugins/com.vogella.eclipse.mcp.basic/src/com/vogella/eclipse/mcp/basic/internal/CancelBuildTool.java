package com.vogella.eclipse.mcp.basic.internal;

import java.util.Map;

import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.jobs.IJobManager;
import org.eclipse.core.runtime.jobs.Job;

import com.vogella.eclipse.mcp.core.Deadline;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Stops the builds that are running, this server's own and the workspace's.
 */
public final class CancelBuildTool implements IMcpTool {

	/** How long to watch for a cancelled job to actually end. */
	private static final int DEFAULT_WAIT = 5;

	@Override
	public String getName() {
		return "eclipse_cancel_build";
	}

	@Override
	public String getDescription() {
		return "CANCELS WORK IN PROGRESS: running tool builds, auto-build and manual builds, which can leave the workspace partly built. Cancelling is only a request; the answer says per job whether it ended. Auto-build starts again on the next change while enabled.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "waitSeconds": {"type":"integer","default":5,"minimum":0,"maximum":20,"description":"How long to watch for the jobs to end."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		int waitSeconds = ToolArguments.of(arguments).getInt("waitSeconds", DEFAULT_WAIT, 0, 20);
		JsonArray cancelled = new JsonArray();

		for (BuildRegistry.Build build : BuildRegistry.getInstance().running()) {
			if (build.cancel()) {
				cancelled.add(new JsonObject().put("what", "eclipse_build")
						.put("buildId", build.id())
						.put("kind", build.kind()));
			}
		}
		IJobManager jobs = Job.getJobManager();
		int platformJobs = cancelFamily(jobs, ResourcesPlugin.FAMILY_MANUAL_BUILD, "manual build", cancelled)
				+ cancelFamily(jobs, ResourcesPlugin.FAMILY_AUTO_BUILD, "auto-build", cancelled);

		boolean autoBuilding = ResourcesPlugin.getWorkspace().isAutoBuilding();
		JsonObject result = new JsonObject().put("cancelled", cancelled)
				.put("autoBuildEnabled", Boolean.valueOf(autoBuilding));
		if (cancelled.isEmpty()) {
			return McpToolResult.of(result
					.put("note", autoBuilding
							? "Nothing was building, so nothing was cancelled. Auto-build is on, so a build starts by itself at the next change."
							: "Nothing was building, so nothing was cancelled.")
					.toString());
		}
		if (waitSeconds > 0) {
			awaitEnd(jobs, waitSeconds);
		}
		int stillRunning = activeBuilds(jobs);
		result.put("waitedSeconds", Integer.valueOf(waitSeconds))
				.put("stillRunning", Integer.valueOf(stillRunning))
				.put("note", note(stillRunning, platformJobs, autoBuilding));
		return McpToolResult.of(result.toString());
	}

	private static String note(int stillRunning, int platformJobs, boolean autoBuilding) {
		StringBuilder note = new StringBuilder();
		if (stillRunning > 0) {
			note.append(
					"%d build job had not ended when the wait was up. Cancelling only takes effect where a builder checks its monitor, so one that does not check runs to the end of its current work; ask again to see whether it stopped. "
							.formatted(Integer.valueOf(stillRunning)));
		} else if (platformJobs > 0) {
			note.append("The workspace build jobs had ended by the time of answering. ");
		}
		note.append(
				"A cancelled build leaves the workspace partly built, so error and warning counts mean nothing until something builds again. ");
		if (autoBuilding) {
			note.append(
					"Auto-build is ON, so the next change starts a build again. To stop that, set description.autobuilding to false under org.eclipse.core.resources through eclipse_set_preference, which applies it through the workspace description.");
		} else {
			note.append("Auto-build is off, so nothing starts a build by itself.");
		}
		return note.toString();
	}

	private static int cancelFamily(IJobManager jobs, Object family, String what, JsonArray cancelled) {
		Job[] found = jobs.find(family);
		for (Job job : found) {
			job.cancel();
			cancelled.add(new JsonObject().put("what", what)
					.put("job", job.getName()));
		}
		return found.length;
	}

	/** The platform's build jobs plus the ones {@code eclipse_build} started, which belong to no platform family. */
	private static int activeBuilds(IJobManager jobs) {
		return jobs.find(ResourcesPlugin.FAMILY_MANUAL_BUILD).length + jobs.find(ResourcesPlugin.FAMILY_AUTO_BUILD).length
				+ BuildRegistry.getInstance().running().size();
	}

	/** Watches rather than joins: joining a build job waits for it to finish, which is the opposite of the point. */
	private static void awaitEnd(IJobManager jobs, int waitSeconds) {
		Deadline deadline = Deadline.inSeconds(waitSeconds);
		try (JobEnds ends = new JobEnds()) {
			while (!deadline.passed()) {
				if (activeBuilds(jobs) == 0) {
					return;
				}
				ends.await(Math.min(100, deadline.leftMillis()));
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
