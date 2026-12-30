package com.vogella.eclipse.mcp.basic.internal;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.runtime.OperationCanceledException;
import org.eclipse.core.runtime.jobs.Job;

import com.vogella.eclipse.mcp.core.Deadline;
import com.vogella.eclipse.mcp.core.WorkspaceSync;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * What the job manager is doing right now, and waiting for it to stop.
 * <p>
 * The auto-build is not started through a tool, so the build registry cannot see it.
 */
final class WorkspaceJobs {

	/** The families worth naming, in the order a restart runs them. */
	private static final Object[][] FAMILIES = {
			{ "autoBuild", ResourcesPlugin.FAMILY_AUTO_BUILD },
			{ "manualBuild", ResourcesPlugin.FAMILY_MANUAL_BUILD },
			{ "autoRefresh", ResourcesPlugin.FAMILY_AUTO_REFRESH },
			{ "manualRefresh", ResourcesPlugin.FAMILY_MANUAL_REFRESH } };

	private WorkspaceJobs() {
	}

	/** running, waiting or none, per family, plus every other job that is not the framework's own. */
	static JsonObject snapshot() {
		JsonObject json = new JsonObject();
		boolean building = false;
		for (Object[] family : FAMILIES) {
			String state = state(family[1]);
			json.put((String) family[0], state);
			if (!state.equals("none") && ((String) family[0]).endsWith("Build")) {
				building = true;
			}
		}
		JsonArray others = new JsonArray();
		for (Job job : busy()) {
			if (!belongsToAFamily(job)) {
				others.add(new JsonObject().put("name", job.getName())
						.put("state", state(job.getState())));
			}
		}
		return json.put("building", Boolean.valueOf(building))
				.put("otherJobs", others)
				.put("idle", Boolean.valueOf(Job.getJobManager().isIdle()));
	}

	/** The same busy families and jobs as {@link #snapshot()}, by name only. */
	static JsonArray running() {
		JsonArray names = new JsonArray();
		for (Object[] family : FAMILIES) {
			if (!state(family[1]).equals("none")) {
				names.add(family[0]);
			}
		}
		for (Job job : busy()) {
			if (!belongsToAFamily(job)) {
				names.add(job.getName());
			}
		}
		return names;
	}

	/** What a wait ran into: the parts it waited for, and whether it ran out of time. */
	record Quiet(JsonArray waitedFor, boolean timedOut) {
	}

	/**
	 * Joins the build and refresh families and then waits for the remaining jobs.
	 *
	 * @return what was waited for, each with its own duration
	 */
	static Quiet waitUntilQuiet(Deadline deadline) {
		JsonArray waited = new JsonArray();
		try (JobEnds ends = new JobEnds()) {
			// repeated because a job ending in the second phase can schedule a build,
			// the auto-build after JDT's initialisation for one
			while (true) {
				if (!joinFamilies(deadline, waited)) {
					return new Quiet(waited, true);
				}
				if (!waitForOtherJobs(deadline, waited, ends)) {
					return new Quiet(waited, true);
				}
				boolean familyBusy = false;
				for (Object[] family : FAMILIES) {
					familyBusy |= !state(family[1]).equals("none");
				}
				if (!familyBusy) {
					return new Quiet(waited, false);
				}
				try {
					ends.await(50);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return new Quiet(waited, true);
				}
			}
		}
	}

	private static boolean joinFamilies(Deadline deadline, JsonArray waited) {
		for (Object[] family : FAMILIES) {
			long startedAt = Deadline.now();
			boolean wasBusy = !state(family[1]).equals("none");
			if (family[1] == ResourcesPlugin.FAMILY_AUTO_BUILD) {
				// or the join sits out the delay the platform schedules it with
				WorkspaceSync.wakeAutoBuild();
			}
			try {
				Job.getJobManager().join(family[1], deadlineMonitor(deadline));
			} catch (OperationCanceledException | InterruptedException e) {
				if (e instanceof InterruptedException) {
					Thread.currentThread().interrupt();
				}
				waited.add(entry((String) family[0], startedAt, "timeout"));
				return false;
			}
			if (wasBusy) {
				waited.add(entry((String) family[0], startedAt, "done"));
			}
		}
		return true;
	}

	private static boolean waitForOtherJobs(Deadline deadline, JsonArray waited, JobEnds ends) {
		// the rest is whatever else the restart brought up, and a name is the only
		// thing that can be said about it from here
		long startedAt = Deadline.now();
		List<String> last = List.of();
		boolean settled = false;
		// a grace period that ran into the deadline still gets its last look
		while (settled || !deadline.passed()) {
			List<String> running = new ArrayList<>();
			for (Job job : busy()) {
				if (job.getState() == Job.RUNNING && !belongsToAFamily(job)) {
					running.add(job.getName());
				}
			}
			try {
				if (running.isEmpty()) {
					if (!last.isEmpty() && !settled) {
						// a listener of the job that just ended may still schedule a follow-up
						settled = true;
						Thread.sleep(Math.min(100, deadline.leftMillis()));
						continue;
					}
					if (!last.isEmpty()) {
						waited.add(entry(String.join(", ", last), startedAt, "done"));
					}
					return true;
				}
				settled = false;
				last = running;
				if (deadline.passed()) {
					break;
				}
				ends.await(Math.min(200, deadline.leftMillis()));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
		}
		waited.add(entry(last.isEmpty() ? "jobs" : String.join(", ", last), startedAt, "timeout"));
		return false;
	}

	private static JsonObject entry(String what, long startedAt, String outcome) {
		return new JsonObject().put("what", what)
				.put("millis", Long.valueOf(Deadline.millisSince(startedAt)))
				.put("outcome", outcome);
	}

	/** A monitor that reports cancelled once the deadline has passed, which is how join takes a timeout. */
	private static IProgressMonitor deadlineMonitor(Deadline deadline) {
		return new NullProgressMonitor() {
			@Override
			public boolean isCanceled() {
				return deadline.passed();
			}
		};
	}

	private static List<Job> busy() {
		List<Job> busy = new ArrayList<>();
		for (Job job : Job.getJobManager().find(null)) {
			if (!job.isSystem() && job.getState() != Job.NONE) {
				busy.add(job);
			}
		}
		return busy;
	}

	private static boolean belongsToAFamily(Job job) {
		for (Object[] family : FAMILIES) {
			if (job.belongsTo(family[1])) {
				return true;
			}
		}
		return false;
	}

	private static String state(Object family) {
		// the constants ascend from NONE to RUNNING, so the largest is the busiest
		int state = Job.NONE;
		for (Job job : Job.getJobManager().find(family)) {
			state = Math.max(state, job.getState());
		}
		return state(state);
	}

	private static String state(int state) {
		return switch (state) {
		case Job.RUNNING -> "running";
		case Job.WAITING -> "waiting";
		case Job.SLEEPING -> "sleeping";
		default -> "none";
		};
	}
}
