package com.vogella.eclipse.mcp.pde.internal;

import java.util.Map;

import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.pde.core.target.ITargetDefinition;
import org.eclipse.pde.core.target.ITargetHandle;
import org.eclipse.pde.core.target.ITargetPlatformService;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Resolves a target definition and makes it the active target platform.
 */
public final class SetTargetPlatformTool implements IMcpTool {

	/** Below the default tool call timeout, so that waiting returns an answer rather than being killed. */
	private static final int DEFAULT_TIMEOUT_SECONDS = 25;

	@Override
	public String getName() {
		return "eclipse_set_target_platform"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Resolves a target definition and activates it. CHANGES THE IDE: plug-in classpaths and problem markers change, and a JRE named by the target PERMANENTLY replaces the workspace default VM. Not a dry run; use resolveOnly to only check. A slow resolve answers state 'running'; poll eclipse_get_target_platform."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "file":             {"type":"string","description":".target file, workspace or absolute path."},
				    "memento":          {"type":"string","description":"Target handle memento, instead of file."},
				    "resolveOnly":      {"type":"boolean","default":false,"description":"Resolve without activating."},
				    "wait":             {"type":"boolean","default":true,"description":"Wait for the job."},
				    "timeoutSeconds":   {"type":"integer","default":25,"minimum":1,"maximum":3600,"description":"Wait before answering 'running'; the job continues."},
				    "includeLocations": {"type":"boolean","default":true,"description":"Report locations with status."},
				    "maxProblems":      {"type":"integer","default":50,"minimum":1,"maximum":1000,"description":"Unresolved bundles reported."},
			    "maxResults":       {"type":"integer","default":100,"minimum":1,"maximum":1000,"description":"Locations reported."}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String file = args.getString("file"); //$NON-NLS-1$
		String memento = args.getString("memento"); //$NON-NLS-1$
		if (file == null && memento == null) {
			return McpToolResult.error("Name the target definition with 'file' or 'memento'."); //$NON-NLS-1$
		}
		boolean resolveOnly = args.getBoolean("resolveOnly", false); //$NON-NLS-1$
		boolean wait = args.getBoolean("wait", true); //$NON-NLS-1$
		int timeoutSeconds = args.getInt("timeoutSeconds", DEFAULT_TIMEOUT_SECONDS, 1, 3600); //$NON-NLS-1$
		boolean includeLocations = args.getBoolean("includeLocations", true); //$NON-NLS-1$
		int maxProblems = args.getInt("maxProblems", 50, 1, 1000); //$NON-NLS-1$
		int maxResults = args.getInt("maxResults", 100, 1, 1000); //$NON-NLS-1$

		return TargetPlatforms.with(service -> {
			String named = file == null ? memento : file;
			ITargetHandle handle;
			try {
				handle = TargetPlatforms.handle(service, file, memento);
			} catch (CoreException e) {
				return McpToolResult.error("Could not read that target definition: " + e.getMessage()); //$NON-NLS-1$
			}
			if (handle == null || !handle.exists()) {
				return McpToolResult.error(
						"No target definition at '%s'. Give a workspace path such as /target-platform/example.target, an absolute file system path, or a memento from eclipse_get_target_platform with includeKnown." //$NON-NLS-1$
								.formatted(named));
			}
			ITargetDefinition definition;
			try {
				definition = handle.getTargetDefinition();
			} catch (CoreException e) {
				return McpToolResult.error("That target definition could not be read: " + e.getMessage()); //$NON-NLS-1$
			}

			TargetLoad load = TargetLoad.start(named, definition, resolveOnly, previous(service));
			String waitNote = null;
			if (wait) {
				int bounded = CallBudget.boundedWaitSeconds(timeoutSeconds);
				boolean finished = false;
				try {
					finished = load.await(bounded);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				waitNote = finished ? null : CallBudget.clampNote(timeoutSeconds, bounded, "eclipse_get_target_platform"); //$NON-NLS-1$
			}
			JsonObject answer = load.toJson(includeLocations, maxProblems, maxResults);
			if (waitNote != null) {
				answer.put("waitNote", waitNote); //$NON-NLS-1$
			}
			return McpToolResult.of(answer.toString());
		});
	}

	private static JsonObject previous(ITargetPlatformService service) {
		try {
			ITargetDefinition active = service.getWorkspaceTargetDefinition();
			return service.getWorkspaceTargetHandle() == null || active == null ? null
					: new JsonObject().put("name", active.getName()) //$NON-NLS-1$
							.put("memento", TargetPlatforms.memento(active.getHandle())); //$NON-NLS-1$
		} catch (CoreException e) {
			return null;
		}
	}
}
