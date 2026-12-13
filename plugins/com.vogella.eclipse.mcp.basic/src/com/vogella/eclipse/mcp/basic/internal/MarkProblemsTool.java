package com.vogella.eclipse.mcp.basic.internal;

import java.util.Map;
import java.util.Set;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.WorkspaceSync;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Records the current problems, so a later call can report only what changed.
 */
public final class MarkProblemsTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_mark_problems"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Returns a marker of the current problems. Changes nothing. Passed to eclipse_get_problems it limits the answer to what appeared or went away since. Build, mark, edit, build again, then compare. Only the last few markers are kept."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{"type":"object","properties":{},"additionalProperties":false}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		// deliberately no build and no refresh: this records the state as it is, and
		// making it current is the caller's decision through eclipse_get_problems or
		// eclipse_build, which is where the cost belongs. A running build is waited for,
		// or the marker would hold half of its markers
		boolean waited = BuildCounter.waitForBuilds(WorkspaceSync.untilBudget(monitor));
		Set<String> problems = GetProblemsTool.allProblemKeys();
		// counted after the read, so a build finishing during it errs towards the
		// staleness warning rather than towards a clean diff
		long builds = BuildCounter.finished();
		String marker = ProblemBaselines.take(problems, builds);
		return McpToolResult.of(new JsonObject().put("marker", marker) //$NON-NLS-1$
				.put("problems", Integer.valueOf(problems.size())) //$NON-NLS-1$
				.put("waitedForBuild", Boolean.valueOf(waited)) //$NON-NLS-1$
				.put("note", !waited //$NON-NLS-1$
						? "A build was still pending when the call's time ran out, so this baseline may lack some of its problems; take a new marker once it has finished." //$NON-NLS-1$
						: "Pass this as 'marker' to eclipse_get_problems to see only what changed since. Nothing was built or refreshed, so the baseline is the state as it stands once a running build finished.") //$NON-NLS-1$
				.toString());
	}
}
