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

	/** Reads changes made outside the IDE into the workspace. */
	public static void refresh(IResource resource, IProgressMonitor monitor) throws CoreException {
		if (resource != null && resource.exists()) {
			resource.refreshLocal(IResource.DEPTH_INFINITE, monitor);
		}
	}

	/**
	 * Refreshes like {@link #refresh}, but gives up once the call's budget is spent, answering why, or
	 * {@code null} when it refreshed. A job holding the workspace lock while it waits for a person, such as
	 * Organize Imports asking which import to add, would otherwise block the call until the dialog closes.
	 */
	public static String refreshWithinBudget(IResource resource, IProgressMonitor monitor) throws CoreException {
		if (resource == null || !resource.exists()) {
			return null;
		}
		if (Job.getJobManager().currentRule() != null) {
			// a job of our own could never get a lock this thread holds
			refresh(resource, monitor);
			return null;
		}
		long budget = CallBudget.leftMillis();
		if (budget <= 0) {
			return "Not refreshed: the call had no time left for it; the answer may miss edits made outside the IDE."; //$NON-NLS-1$
		}
		ISchedulingRule rule = ResourcesPlugin.getWorkspace().getRuleFactory().refreshRule(resource);
		CompletableFuture<Void> done = new CompletableFuture<>();
		Job job = Job.create("Refresh " + resource.getFullPath(), progress -> { //$NON-NLS-1$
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
		long deadline = System.currentTimeMillis() + budget;
		try {
			while (true) {
				if (monitor != null && monitor.isCanceled()) {
					job.cancel();
					throw new OperationCanceledException();
				}
				long left = deadline - System.currentTimeMillis();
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
					ILog.get().error("A refresh that outlasted its call failed", error); //$NON-NLS-1$
				}
			});
			return "Not refreshed: the refresh was still running when the call's time ran out and goes on in the background; the answer may miss edits made outside the IDE."; //$NON-NLS-1$
		}
		job.cancel();
		List<String> holders = new ArrayList<>();
		for (Job running : Job.getJobManager().find(null)) {
			if (running != job && running.getState() == Job.RUNNING && mayHold(running, rule) && holders.size() < 5) {
				holders.add(running.getName());
			}
		}
		return "Not refreshed: the workspace lock was not free in the time the call had left" //$NON-NLS-1$
				+ (holders.isEmpty() ? "" : ", running jobs that may hold it: " + String.join(", ", holders)) //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				+ ". A job that waits for an answer to its dialog is a common cause; the answer may miss edits made outside the IDE."; //$NON-NLS-1$
	}

	/** A job without a rule of its own can still hold the lock through {@code IWorkspace.run}. */
	private static boolean mayHold(Job job, ISchedulingRule rule) {
		return job.getRule() == null ? !job.isSystem() : job.getRule().isConflicting(rule);
	}

	/** {@code monitor}, also cancelled once the call's budget is spent, for a wait that has to end in time. */
	public static IProgressMonitor untilBudget(IProgressMonitor monitor) {
		long deadline = System.currentTimeMillis() + CallBudget.leftMillis();
		return new ProgressMonitorWrapper(monitor == null ? new NullProgressMonitor() : monitor) {
			@Override
			public boolean isCanceled() {
				return super.isCanceled() || System.currentTimeMillis() > deadline;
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

	/** Waits for the running builds to finish. Returns {@code false} when cancelled. */
	public static boolean waitForBuild(IProgressMonitor monitor) {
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
