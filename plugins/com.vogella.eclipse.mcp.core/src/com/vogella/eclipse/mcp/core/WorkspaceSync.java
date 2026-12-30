package com.vogella.eclipse.mcp.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IWorkspace;
import org.eclipse.core.resources.IncrementalProjectBuilder;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.runtime.OperationCanceledException;
import org.eclipse.core.runtime.ProgressMonitorWrapper;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.ISchedulingRule;
import org.eclipse.core.runtime.jobs.Job;

/**
 * Brings the workspace in line with the file system.
 * <p>
 * A client that edits files through its own shell is invisible to the IDE until the
 * workspace is refreshed, so anything derived from the resource tree, problem markers
 * above all, would otherwise be reported from a stale state.
 */
public final class WorkspaceSync {

	private WorkspaceSync() {
	}

	/** Lets an auto-build that is only scheduled run now. */
	public static void wakeAutoBuild() {
		for (Job job : Job.getJobManager().find(ResourcesPlugin.FAMILY_AUTO_BUILD)) {
			job.wakeUp();
		}
	}

	/**
	 * Waits until no auto-build is scheduled any more. The one that follows a build of the whole workspace builds
	 * nothing, and a change that reaches the workspace before it runs is never built.
	 */
	public static void passScheduledAutoBuild(IProgressMonitor monitor) {
		if (Job.getJobManager().currentRule() != null) {
			// the auto-build could not start while this thread holds its lock
			return;
		}
		Deadline deadline = Deadline.inMillis(Math.min(5000, CallBudget.leftMillis()));
		while (!deadline.passed() && (monitor == null || !monitor.isCanceled())) {
			boolean scheduled = false;
			for (Job job : Job.getJobManager().find(ResourcesPlugin.FAMILY_AUTO_BUILD)) {
				if (job.getState() == Job.SLEEPING || job.getState() == Job.WAITING) {
					scheduled = true;
					job.wakeUp();
				}
			}
			if (!scheduled) {
				return;
			}
			try {
				Thread.sleep(10);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			}
		}
	}

	/** A file or folder created outside the IDE is not in the workspace yet, so the folder that would hold it is read. */
	private static IResource known(IResource resource) {
		IResource known = resource;
		while (known != null && (known.getType() & (IResource.FILE | IResource.FOLDER)) != 0 && !known.exists()) {
			known = known.getParent();
		}
		return known;
	}

	/** Reads changes made outside the IDE into the workspace. */
	public static void refresh(IResource changed, IProgressMonitor monitor) throws CoreException {
		IResource resource = known(changed);
		if (resource != null && resource.exists()) {
			passScheduledAutoBuild(monitor);
			resource.refreshLocal(IResource.DEPTH_INFINITE, monitor);
		}
	}

	/**
	 * Refreshes like {@link #refresh}, but gives up once the call's budget is spent, answering why, or
	 * {@code null} when it refreshed. A job holding the workspace lock while it waits for a person, such as
	 * Organize Imports asking which import to add, would otherwise block the call until the dialog closes.
	 */
	public static String refreshWithinBudget(IResource changed, IProgressMonitor monitor) throws CoreException {
		IResource resource = known(changed);
		if (resource == null || !resource.exists()) {
			return null;
		}
		if (Job.getJobManager().currentRule() != null) {
			// a job of our own could never get a lock this thread holds
			refresh(resource, monitor);
			return null;
		}
		passScheduledAutoBuild(monitor);
		long budget = CallBudget.leftMillis();
		if (budget <= 0) {
			return "Not refreshed: the call had no time left for it; the answer may miss edits made outside the IDE.";
		}
		ISchedulingRule rule = ResourcesPlugin.getWorkspace().getRuleFactory().refreshRule(resource);
		CompletableFuture<Void> done = new CompletableFuture<>();
		Job job = Job.create("Refresh " + resource.getFullPath(), progress -> {
			try {
				resource.refreshLocal(IResource.DEPTH_INFINITE, progress);
				done.complete(null);
			} catch (Throwable e) {
				// an Error must complete the future too, or the wait blames the workspace lock
				done.completeExceptionally(e);
			}
			return Status.OK_STATUS;
		});
		job.setSystem(true);
		// waiting for the lock outside the job's run is what lets cancel() remove it
		job.setRule(rule);
		job.schedule();
		Deadline deadline = Deadline.inMillis(budget);
		try {
			while (true) {
				if (monitor != null && monitor.isCanceled()) {
					job.cancel();
					throw new OperationCanceledException();
				}
				long left = deadline.leftMillis();
				if (left <= 0 && !done.isDone()) {
					break;
				}
				try {
					done.get(Math.clamp(left, 1, 100), TimeUnit.MILLISECONDS);
					return null;
				} catch (TimeoutException e) {
					// poll the monitor again
				}
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			job.cancel();
			throw new OperationCanceledException();
		} catch (ExecutionException e) {
			switch (e.getCause()) {
			case CoreException core -> throw core;
			case RuntimeException runtime -> throw runtime;
			case Error error -> throw error;
			default -> throw new IllegalStateException(e.getCause());
			}
		}
		if (job.getState() == Job.RUNNING) {
			// left to finish, or a refresh slower than one call would never get done
			done.whenComplete((nothing, error) -> {
				if (error != null) {
					ILog.get().error("A refresh that outlasted its call failed", error);
				}
			});
			return "Not refreshed: the refresh was still running when the call's time ran out and goes on in the background; the answer may miss edits made outside the IDE.";
		}
		job.cancel();
		List<String> holders = new ArrayList<>();
		for (Job running : Job.getJobManager().find(null)) {
			if (running != job && running.getState() == Job.RUNNING && mayHold(running, rule) && holders.size() < 5) {
				holders.add(running.getName());
			}
		}
		return "Not refreshed: the workspace lock was not free in the time the call had left"
				+ (holders.isEmpty() ? "" : ", running jobs that may hold it: " + String.join(", ", holders))
				+ ". A job that waits for an answer to its dialog is a common cause; the answer may miss edits made outside the IDE.";
	}

	/** A job without a rule of its own can still hold the lock through {@code IWorkspace.run}. */
	private static boolean mayHold(Job job, ISchedulingRule rule) {
		return job.getRule() == null ? !job.isSystem() : job.getRule().isConflicting(rule);
	}

	/** {@code monitor}, also cancelled once the call's budget is spent, for a wait that has to end in time. */
	public static IProgressMonitor untilBudget(IProgressMonitor monitor) {
		Deadline deadline = Deadline.inMillis(CallBudget.leftMillis());
		return new ProgressMonitorWrapper(monitor == null ? new NullProgressMonitor() : monitor) {
			@Override
			public boolean isCanceled() {
				return super.isCanceled() || deadline.passed();
			}
		};
	}

	/**
	 * Builds and waits, restricted to {@code scope} when one is given.
	 * <p>
	 * {@code IWorkspace.build} takes no resource, so an unscoped build rebuilds every open project.
	 *
	 * @return {@code false} when the wait was cancelled, which leaves the markers stale
	 */
	public static boolean build(IProject scope, IProgressMonitor monitor) throws CoreException {
		IWorkspace workspace = ResourcesPlugin.getWorkspace();
		if (!workspace.isAutoBuilding()) {
			if (scope != null && scope.isAccessible()) {
				scope.build(IncrementalProjectBuilder.INCREMENTAL_BUILD, monitor);
			} else {
				workspace.build(IncrementalProjectBuilder.INCREMENTAL_BUILD, monitor);
			}
		}
		return waitForBuild(monitor);
	}

	/** Waits for the running and scheduled builds to finish. Returns {@code false} when cancelled. */
	public static boolean waitForBuild(IProgressMonitor monitor) {
		// the platform delays an auto-build by up to a second, which the join would sit out
		wakeAutoBuild();
		for (Object family : new Object[] { ResourcesPlugin.FAMILY_AUTO_BUILD, ResourcesPlugin.FAMILY_MANUAL_BUILD }) {
			try {
				Job.getJobManager().join(family, monitor);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			} catch (OperationCanceledException e) {
				return false;
			}
		}
		return true;
	}

	public static boolean isAutoBuilding() {
		return ResourcesPlugin.getWorkspace().isAutoBuilding();
	}
}
