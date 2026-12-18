package com.vogella.eclipse.mcp.debug.internal;

import java.util.Map;

import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.debug.core.model.ILineBreakpoint;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.debug.core.IJavaBreakpoint;
import org.eclipse.jdt.debug.core.IJavaExceptionBreakpoint;
import org.eclipse.jdt.debug.core.IJavaLineBreakpoint;
import org.eclipse.jdt.debug.core.JDIDebugModel;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Creates, updates or removes a Java breakpoint. The only thing it changes is the
 * IDE's breakpoint list, which Eclipse keeps across restarts; no file is written.
 */
public final class SetBreakpointTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_set_breakpoint";
	}

	@Override
	public String getDescription() {
		return "Creates, updates or removes a Java line breakpoint (type plus line) or exception breakpoint (exception). CHANGES THE IDE'S BREAKPOINT LIST. installed false means it will not be hit (yet), e.g. no executable code on that line.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "type":         {"type":"string","description":"Fully qualified type name; required unless id is given."},
				    "line":         {"type":"integer","minimum":1,"description":"1-based."},
				    "exception":    {"type":"string","description":"Fully qualified exception type; excludes line. When creating, pass it in type too."},
				    "caught":       {"type":"boolean","default":false,"description":"Exception: suspend where caught."},
				    "uncaught":     {"type":"boolean","default":true,"description":"Exception: suspend where uncaught."},
				    "condition":    {"type":"string","description":"Java expression; line breakpoints only."},
				    "hitCount":     {"type":"integer","minimum":0,"description":"Suspend on the nth hit; 0 is every hit."},
				    "suspendPolicy":{"type":"string","enum":["thread","vm"],"default":"thread"},
				    "enabled":      {"type":"boolean","default":true},
				    "remove":       {"type":"boolean","default":false,"description":"Remove the matching breakpoint or the one with id."},
				    "id":           {"type":"string","description":"Id of an existing breakpoint."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String id = args.getString("id");
		boolean remove = args.getBoolean("remove", false);
		String typeName = args.getString("type");
		int line = args.getInt("line", -1, -1, Integer.MAX_VALUE);
		String exception = args.getString("exception");

		if (exception != null && line > 0) {
			return McpToolResult
					.error("'line' and 'exception' are mutually exclusive: one call sets one kind of breakpoint.");
		}
		if (remove && id == null && exception == null && (typeName == null || line <= 0)) {
			return McpToolResult.error("Removal needs 'id', 'type' with 'line', or 'exception'.");
		}
		String policy = args.getString("suspendPolicy");
		if (policy != null && !"thread".equals(policy) && !"vm".equals(policy)) {
			return McpToolResult.error("'suspendPolicy' is 'thread' or 'vm', not '%s'.".formatted(policy));
		}
		if (!remove) {
			if (id == null && exception == null && (typeName == null || line <= 0)) {
				return McpToolResult.error(
						"A line breakpoint needs 'type' and 'line'; an exception breakpoint needs 'exception'; an existing one can be named with 'id'.");
			}
		}

		try {
			IJavaBreakpoint existing = findExisting(id, exception != null ? exception : typeName,
					line > 0 && exception == null ? line : -1, exception != null);
			if (existing == null && id != null) {
				return McpToolResult.error("No breakpoint with id '%s'. Known ids come from eclipse_list_breakpoints."
						.formatted(id));
			}
			String targetTypeName = exception != null ? exception : typeName;
			if (remove) {
				if (existing == null) {
					return McpToolResult.error("No breakpoint matches %s. Nothing was removed.".formatted(where(targetTypeName, Math.max(line, 0))));
				}
				existing.delete();
				return McpToolResult.of(new JsonObject().put("removed", Boolean.TRUE)
						.put("id", ListBreakpointsTool.idOf(existing)).put("typeName", targetTypeName).toString());
			}
			if (existing != null) {
				update(existing, args, line);
				return answer(Boolean.FALSE, Boolean.TRUE, existing, targetTypeName);
			}
			IResource resource = resourceForType(targetTypeName);
			IJavaBreakpoint created = exception != null
					? JDIDebugModel.createExceptionBreakpoint(resource, exception, args.getBoolean("caught", false),
							args.getBoolean("uncaught", true), true, true, null)
					: JDIDebugModel.createLineBreakpoint(resource, targetTypeName, line, -1, -1,
							args.getInt("hitCount", 0, 0, 1_000_000), true, null);
			applyCommon(created, args, true);
			if (created instanceof IJavaLineBreakpoint lineBp && args.getString("condition") != null) {
				setCondition(lineBp, args.getString("condition"));
			}
			return answer(Boolean.TRUE, Boolean.FALSE, created, targetTypeName);
		} catch (DebugSupport.Refusal e) {
			return McpToolResult.error(e.getMessage());
		} catch (CoreException e) {
			throw new McpToolException("Could not set the breakpoint: %s".formatted(e.getMessage()), e);
		}
	}

	private static String where(String typeName, int line) {
		return line > 0 ? "%s:%d".formatted(typeName, Integer.valueOf(line)) : typeName;
	}

	private static IJavaBreakpoint findExisting(String id, String typeName, int line, boolean exceptionKind)
			throws CoreException {
		for (IJavaBreakpoint breakpoint : ListBreakpointsTool.javaBreakpoints()) {
			if (id != null) {
				if (id.equals(ListBreakpointsTool.idOf(breakpoint))) {
					return breakpoint;
				}
				continue;
			}
			if (typeName == null || !typeName.equals(breakpoint.getTypeName())) {
				continue;
			}
			if (exceptionKind != breakpoint instanceof IJavaExceptionBreakpoint) {
				continue;
			}
			if (line > 0 && !(breakpoint instanceof ILineBreakpoint lineBp && lineBp.getLineNumber() == line)) {
				continue;
			}
			return breakpoint;
		}
		return null;
	}

	private void update(IJavaBreakpoint existing, ToolArguments args, int line) throws CoreException {
		// a move to another line is a different breakpoint: refuse it rather than guess,
		// because updating would silently leave the old position armed as well
		if (existing instanceof ILineBreakpoint lineBp && args.has("line")
				&& lineBp.getLineNumber() != line) {
			throw new DebugSupport.Refusal(
					"Breakpoint %s sits on line %d, not %d. Remove it and set the new line, so no stale position is left behind."
							.formatted(ListBreakpointsTool.idOf(existing), Integer.valueOf(lineBp.getLineNumber()),
									Integer.valueOf(line)));
		}
		applyCommon(existing, args, args.has("enabled"));
		if (existing instanceof IJavaLineBreakpoint lineBp && args.getString("condition") != null) {
			setCondition(lineBp, args.getString("condition"));
		}
		if (existing instanceof IJavaExceptionBreakpoint exception) {
			if (args.has("caught")) {
				exception.setCaught(args.getBoolean("caught", false));
			}
			if (args.has("uncaught")) {
				exception.setUncaught(args.getBoolean("uncaught", true));
			}
		}
	}

	/**
	 * JDT evaluates a condition only while it is enabled, and a new breakpoint starts with it
	 * disabled, so storing the expression alone would suspend on every hit. A blank condition
	 * stays disabled, so the breakpoint list does not report one in effect.
	 */
	private static void setCondition(IJavaLineBreakpoint breakpoint, String condition) throws CoreException {
		breakpoint.setCondition(condition);
		breakpoint.setConditionEnabled(!condition.isBlank());
		breakpoint.setConditionSuspendOnTrue(true);
	}

	/** Applies what both create and update share; defaults apply only on create. */
	private void applyCommon(IJavaBreakpoint breakpoint, ToolArguments args, boolean applyDefaults)
			throws CoreException {
		if (applyDefaults) {
			breakpoint.setEnabled(args.getBoolean("enabled", true));
		}
		if (args.has("hitCount")) {
			breakpoint.setHitCount(args.getInt("hitCount", 0, 0, 1_000_000));
		}
		String policy = args.getString("suspendPolicy");
		if ("vm".equals(policy)) {
			breakpoint.setSuspendPolicy(IJavaBreakpoint.SUSPEND_VM);
		} else if ("thread".equals(policy)) {
			breakpoint.setSuspendPolicy(IJavaBreakpoint.SUSPEND_THREAD);
		}
	}

	private McpToolResult answer(Boolean created, Boolean updated, IJavaBreakpoint breakpoint, String askedFor)
			throws CoreException, McpToolException {
		JsonObject json = ListBreakpointsTool.toJson(breakpoint);
		json.put("created", created).put("updated", updated);
		if (askedFor != null) {
			json.put("askedFor", askedFor);
		}
		if (!breakpoint.isInstalled()) {
			boolean sessionRunning = DebugSupport.anyLiveTarget();
			json.put("note", sessionRunning
					? "The breakpoint is NOT installed although a debug session is running. For a line breakpoint this almost always means the chosen line carries no executable code, so it will never be hit. Move it to a statement."
					: "The breakpoint is NOT installed yet because no debug session is running; that is expected and it will install when one starts. If it is still not installed then, the chosen line probably carries no executable code, and it will never be hit.");
		}
		return McpToolResult.of(json.toString());
	}

	/**
	 * The file a breakpoint is attached to: the source file where the workspace has
	 * the type, the workspace root otherwise, which is what JDIDebugModel expects
	 * for a type that lives in a jar.
	 */
	static IResource resourceForType(String typeName) {
		for (org.eclipse.core.resources.IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
			if (!project.isAccessible()) {
				continue;
			}
			try {
				if (!project.hasNature(JavaCore.NATURE_ID)) {
					continue;
				}
				IJavaProject javaProject = JavaCore.create(project);
				IType type = javaProject.findType(typeName);
				// a binary hit may be build output or a jar; neither gives a file to attach to,
				// so only a source compilation unit counts as found
				if (type != null && type.getCompilationUnit() != null && type.getResource() != null) {
					return type.getResource();
				}
			} catch (CoreException e) {
				// this project cannot answer; the next one might
			}
		}
		return ResourcesPlugin.getWorkspace().getRoot();
	}
}
