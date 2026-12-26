package com.vogella.eclipse.mcp.pde.internal;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.OperationCanceledException;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.IJobChangeEvent;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.core.runtime.jobs.JobChangeAdapter;
import org.eclipse.pde.core.target.ITargetDefinition;
import org.eclipse.pde.core.target.LoadTargetDefinitionJob;

import com.vogella.eclipse.mcp.core.Deadline;
import com.vogella.eclipse.mcp.core.Stopwatch;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * One run of "resolve this target definition, then make it the active target
 * platform", kept so that a call which outlives the tool call timeout can still
 * be polled.
 */
final class TargetLoad {

	private static final String ACTIVE_NOTE = "This is now the active target platform. Every plug-in project compiles against it without a changed file, so run eclipse_build with kind full and read its builderFailures before believing any error count.";

	private static final String JRE_NOTE = " The target names a JRE, which became the workspace default VM: projects without an execution environment follow it, and activating another target does not undo that.";

	private static TargetLoad current;

	private final String target;
	private final ITargetDefinition definition;
	private final boolean resolveOnly;
	private final JsonObject previous;
	private final Stopwatch clock = new Stopwatch();
	private final CountDownLatch finished = new CountDownLatch(1);

	private volatile String state = "running";
	private volatile long resolveMillis;
	private volatile IStatus resolveStatus;
	private volatile IStatus loadStatus;
	private volatile Job job;

	private TargetLoad(String target, ITargetDefinition definition, boolean resolveOnly, JsonObject previous) {
		this.target = target;
		this.definition = definition;
		this.resolveOnly = resolveOnly;
		this.previous = previous;
	}

	/** Starts the work as a job. Any run still going is cancelled first, as PDE does. */
	static synchronized TargetLoad start(String target, ITargetDefinition definition, boolean resolveOnly,
			JsonObject previous) {
		if (current != null && current.isRunning() && current.job != null) {
			current.job.cancel();
		}
		TargetLoad load = new TargetLoad(target, definition, resolveOnly, previous);
		Job job = new Job("Resolving target platform " + (definition.getName() == null ? target : definition.getName())) {
			@Override
			protected IStatus run(IProgressMonitor monitor) {
				return load.run(monitor);
			}
		};
		load.job = job;
		current = load;
		job.schedule();
		return load;
	}

	static synchronized TargetLoad current() {
		return current;
	}

	boolean isRunning() {
		return finished.getCount() > 0;
	}

	boolean await(int seconds) throws InterruptedException {
		return finished.await(seconds, TimeUnit.SECONDS);
	}

	private IStatus run(IProgressMonitor monitor) {
		try {
			long resolveStartedAt = Deadline.now();
			resolveStatus = definition.resolve(monitor);
			resolveMillis = Deadline.millisSince(resolveStartedAt);
			if (monitor.isCanceled()) {
				return end("cancelled", Status.CANCEL_STATUS);
			}
			if (resolveStatus != null && resolveStatus.getSeverity() == IStatus.ERROR) {
				return end("failed", Status.OK_STATUS);
			}
			if (resolveOnly) {
				return end("resolved", Status.OK_STATUS);
			}
			loadStatus = load(monitor);
			if (loadStatus == null || loadStatus.getSeverity() == IStatus.CANCEL) {
				return end("cancelled", Status.CANCEL_STATUS);
			}
			return end(loadStatus.getSeverity() == IStatus.ERROR ? "failed" : "done", Status.OK_STATUS);
		} catch (OperationCanceledException e) {
			return end("cancelled", Status.CANCEL_STATUS);
		} catch (RuntimeException e) {
			loadStatus = Status.error(String.valueOf(e.getMessage()), e);
			return end("failed", Status.OK_STATUS);
		}
	}

	/** Runs PDE's own load job and waits for it, so that its result is reportable. */
	private IStatus load(IProgressMonitor monitor) {
		CountDownLatch loaded = new CountDownLatch(1);
		IStatus[] result = new IStatus[1];
		Job[] loadJob = new Job[1];
		// through PDE's static load(), because that is what cancels a competing load
		// and gives the job the scheduling rule that keeps two resolves apart
		LoadTargetDefinitionJob.load(definition, new JobChangeAdapter() {
			@Override
			public void scheduled(IJobChangeEvent event) {
				loadJob[0] = event.getJob();
			}

			@Override
			public void done(IJobChangeEvent event) {
				result[0] = event.getResult();
				loaded.countDown();
			}
		});
		try {
			while (!loaded.await(250, TimeUnit.MILLISECONDS)) {
				if (monitor.isCanceled()) {
					if (loadJob[0] != null) {
						loadJob[0].cancel();
					}
					return Status.CANCEL_STATUS;
				}
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return Status.CANCEL_STATUS;
		}
		return result[0];
	}

	private IStatus end(String finalState, IStatus jobResult) {
		state = finalState;
		clock.stop();
		finished.countDown();
		return jobResult;
	}

	/** Whether this run loaded the definition {@code other} names, which is when a description of it can be reused. */
	boolean isFor(ITargetDefinition other) {
		String mine = TargetPlatforms.memento(definition.getHandle());
		return mine != null && other != null && mine.equals(TargetPlatforms.memento(other.getHandle()));
	}

	JsonObject toJson(boolean includeLocations, int maxProblems, int maxResults) {
		return toJson(includeLocations, maxProblems, maxResults, null);
	}

	/** Leaves the definition out when it is {@code active}, which the caller describes itself. */
	JsonObject toJson(boolean includeLocations, int maxProblems, int maxResults, ITargetDefinition active) {
		JsonObject json = new JsonObject().put("target", target)
				.put("state", state)
				.put("resolveOnly", resolveOnly)
				.put("elapsedMillis", clock.millis())
				.put("resolveMillis", resolveMillis == 0 ? null : Long.valueOf(resolveMillis))
				.put("resolveStatus", TargetPlatforms.status(resolveStatus))
				.put("loadStatus", TargetPlatforms.status(loadStatus))
				.put("previous", previous);
		if (isRunning()) {
			json.put("note",
					"Still resolving. Resolving a target that is not cached downloads from its p2 repositories and can take many minutes. Poll it with eclipse_get_target_platform.");
			return json;
		}
		// the caller already describes the active one
		if (active == null || !isFor(active)) {
			json.put("definition", TargetPlatforms.describe(definition, includeLocations, maxProblems, maxResults));
		}
		if ("done".equals(state)) {
			json.put("note", definition.getJREContainer() == null ? ACTIVE_NOTE : ACTIVE_NOTE + JRE_NOTE);
		}
		return json;
	}
}
