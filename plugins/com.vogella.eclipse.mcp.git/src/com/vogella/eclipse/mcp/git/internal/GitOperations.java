package com.vogella.eclipse.mcp.git.internal;

import java.util.List;

import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.runtime.jobs.ISchedulingRule;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.egit.core.op.BranchOperation;
import org.eclipse.egit.core.op.IEGitOperation;
import org.eclipse.jgit.api.CheckoutResult;
import org.eclipse.jgit.lib.Repository;

import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/** Runs EGit operations that change the working tree and reports what a checkout came to. */
final class GitOperations {

	private GitOperations() {
	}

	/** Runs the operation, which can be cancelled while it waits for the workspace but not once it has begun. */
	static void execute(IEGitOperation operation, IProgressMonitor monitor) throws CoreException {
		ISchedulingRule rule = operation.getSchedulingRule();
		Job.getJobManager().beginRule(rule, monitor);
		try {
			// JGit stops at a cancelled monitor between two files, which leaves the working tree half switched
			operation.execute(new NullProgressMonitor());
		} finally {
			Job.getJobManager().endRule(rule);
		}
	}

	/** Switches to the target through EGit, which also refreshes the projects. */
	static CheckoutResult checkout(Repository repository, String target, IProgressMonitor monitor) throws CoreException {
		BranchOperation operation = new BranchOperation(repository, target);
		execute(operation, monitor);
		return operation.getResult(repository);
	}

	/** Adds the status and the paths in the way to the answer, and tells whether the branch was switched. */
	static boolean describe(CheckoutResult outcome, JsonObject result) {
		if (outcome == null) {
			return true;
		}
		// JGit has moved HEAD by then and only could not remove some files
		boolean leftovers = outcome.getStatus() == CheckoutResult.Status.NONDELETED;
		result.put("checkoutStatus", outcome.getStatus().name())
				.put("conflicts", array(outcome.getConflictList()))
				.put("undeleted", leftovers ? array(outcome.getUndeletedList()) : null);
		return leftovers || outcome.getStatus() == CheckoutResult.Status.OK;
	}

	private static JsonArray array(List<String> paths) {
		JsonArray array = new JsonArray();
		if (paths != null) {
			paths.forEach(array::add);
		}
		return array;
	}
}
