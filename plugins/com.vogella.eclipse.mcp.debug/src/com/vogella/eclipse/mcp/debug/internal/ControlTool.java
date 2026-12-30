package com.vogella.eclipse.mcp.debug.internal;

import java.util.Map;
import java.util.Set;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.debug.core.DebugException;
import org.eclipse.debug.core.model.IDebugTarget;
import org.eclipse.debug.core.model.IThread;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Resumes, steps, suspends, terminates or disconnects a debug session, and
 * reports where the program ended up.
 */
public final class ControlTool implements IMcpTool {

	/** Actions on the whole target, which need no suspended thread; suspend is asked of a running program. */
	private static final Set<String> TARGET_ACTIONS = Set.of("terminate", "disconnect", "resumeAll", "suspend");

	private static final Set<String> ACTIONS = Set.of("resume", "stepOver", "stepInto", "stepReturn", "suspend",
			"terminate", "disconnect", "close", "resumeAll");

	@Override
	public String getName() {
		return "eclipse_debug_control";
	}

	@Override
	public String getDescription() {
		return "Controls a debug session: step, resume, suspend, terminate, disconnect or close. CHANGES THE STATE OF THE DEBUGGED PROGRAM; terminate KILLS THE PROCESS without a workspace save. close shuts a workbench application down cleanly, falling back to terminate; check the answer for which happened. suspend stops all threads (undo with resumeAll). Run-mode launches only support terminate. After resume, step or suspend it waits for the next suspend; timedOut on resume usually means still running, terminated that the program ended.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "required": ["action"],
				  "properties": {
				    "sessionId":            {"type":"string","description":"Defaults to the only live session started by MCP. A hand-started session must be named."},
				    "action":               {"type":"string","enum":["resume","resumeAll","stepOver","stepInto","stepReturn","suspend","terminate","disconnect","close"]},
				    "closeWaitSeconds":     {"type":"integer","default":20,"minimum":1,"maximum":120,"description":"close: wait for exit before falling back."},
				    "fallbackToTerminate":  {"type":"boolean","default":true,"description":"close: kill the process if it does not exit."},
				    "breakpoint":           {"type":"string","description":"close: typeName:line where the UI thread is stopped (default in WorkbenchAdvisor), or 'none' if a thread is already stopped."},
				    "breakpointWaitSeconds":{"type":"integer","default":60,"minimum":1,"maximum":300,"description":"close: wait for that breakpoint."},
				    "thread":               {"type":"string","description":"Defaults to the single suspended thread."},
				    "waitForSuspendSeconds":{"type":"integer","default":20,"minimum":0,"maximum":25,"description":"Wait for the next suspend; 0 answers at once."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String action = args.getString("action");
		if (action == null || !ACTIONS.contains(action)) {
			return McpToolResult.error("'action' is one of %s%s.".formatted(String.join(", ", ACTIONS.stream().sorted().toList()),
					action == null ? "" : ", not '" + action + "'"));
		}
		boolean waitAfter = action.equals("resume") || action.equals("suspend") || action.startsWith("step");
		int waitSeconds = args.getInt("waitForSuspendSeconds", waitAfter ? 20 : 0, 0, 25);

		try {
			DebugSessionRegistry.Session session = DebugSupport.requireSession(args.getString("sessionId"));
			// terminate acts on the launch, which a run mode session has while it has
			// no debug target at all. Demanding one up front refused to end a process
			// that was still running, and the refusal said it had ended
			IDebugTarget target = DebugSupport.liveTarget(session);
			if (target == null && !action.equals("terminate")) {
				throw DebugSupport.noTarget(session);
			}
			IThread thread = null;
			if (action.equals("close")) {
				return McpToolResult.of(GracefulClose
						.close(session, args.getInt("closeWaitSeconds", 20, 1, 120),
								args.getBoolean("fallbackToTerminate", true),
								args.getString("breakpoint"),
								args.getInt("breakpointWaitSeconds", 60, 1, 300))
						.toString());
			}
			if (!TARGET_ACTIONS.contains(action)) {
				thread = DebugSupport.requireThread(target, args.getString("thread"));
			}
			DebugSessionRegistry.SuspendSignal signal = null;
			if (waitSeconds > 0) {
				signal = DebugSessionRegistry.getInstance().onNextSuspend(session);
			}
			perform(session, target, thread, action);

			int waited = CallBudget.boundedWaitSeconds(waitSeconds);
			boolean arrived = signal != null && signal.await(waited);
			JsonObject json = DebugSupport.sessionJson(session, 50);
			json.put("action", action);
			if (signal != null) {
				boolean nowSuspended = session.suspended();
				if (session.terminated()) {
					json.put("timedOut", Boolean.FALSE).put("waitNote", "The program ended.");
				} else if (!arrived && (thread != null || !nowSuspended)) {
					json.put("timedOut", Boolean.TRUE).put("waitNote",
							action.equals("resume")
									? "No suspend within %d seconds; the program most likely kept running.".formatted(Integer.valueOf(waited))
									: action.equals("suspend")
											? "The suspend was requested, but the program did not report suspended within %d seconds.".formatted(Integer.valueOf(waited))
											: "No suspend within %d seconds.".formatted(Integer.valueOf(waited)));
				} else {
					json.put("timedOut", Boolean.FALSE);
					// after a suspend every thread is stopped, and threads already names each one's location
					if (!action.equals("suspend")) {
						json.put("location", locationOf(session, thread));
					}
				}
			}
			return McpToolResult.of(json.toString());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new McpToolException("Interrupted while waiting for the suspend.", e);
		} catch (DebugException e) {
			throw new McpToolException("Could not %s: %s".formatted(action, e.getMessage()), e);
		} catch (DebugSupport.Refusal e) {
			return McpToolResult.error(e.getMessage());
		}
	}

	/** Where the thread that stopped last is, or else the one acted on, or else any that is suspended. */
	private static String locationOf(DebugSessionRegistry.Session session, IThread acted) {
		for (IThread stopped : new IThread[] { session.suspendedThread(), acted }) {
			String location = stopped != null && stopped.isSuspended() ? DebugSupport.location(stopped) : null;
			if (location != null) {
				return location;
			}
		}
		var target = DebugSupport.liveTarget(session);
		if (target == null) {
			return null;
		}
		for (IThread candidate : DebugSupport.threads(target)) {
			if (candidate.isSuspended()) {
				String location = DebugSupport.location(candidate);
				if (location != null) {
					return location;
				}
			}
		}
		return null;
	}

	private static void perform(DebugSessionRegistry.Session session, IDebugTarget target, IThread thread, String action)
			throws DebugException {
		switch (action) {
		case "resumeAll" -> target.resume();
		case "resume" -> {
			if (thread != null && thread.isSuspended()) {
				thread.resume();
			} else if (!target.isSuspended()) {
				throw new DebugSupport.Refusal("Nothing is suspended here; there is nothing to resume.");
			} else {
				target.resume();
			}
		}
		case "suspend" -> {
			if (target.isSuspended()) {
				throw new DebugSupport.Refusal("The program is already suspended.");
			}
			target.suspend();
		}
		case "stepOver" -> {
			if (!thread.canStepOver()) {
				throw cannot("step over");
			}
			thread.stepOver();
		}
		case "stepInto" -> {
			if (!thread.canStepInto()) {
				throw cannot("step into");
			}
			thread.stepInto();
		}
		case "stepReturn" -> {
			if (!thread.canStepReturn()) {
				throw cannot("step return");
			}
			thread.stepReturn();
		}
		case "terminate" -> terminate(session);
		case "disconnect" -> target.disconnect();
		default -> throw new IllegalStateException(action);
		}
	}

	private static DebugSupport.Refusal cannot(String what) {
		return new DebugSupport.Refusal(
				"Cannot %s from here; the thread has to be suspended at a steppable frame.".formatted(what));
	}

	private static void terminate(DebugSessionRegistry.Session session) throws DebugException {
		var launch = session.launch();
		if (launch == null) {
			throw new DebugSupport.Refusal("This session has nothing running to terminate.");
		}
		if (!launch.canTerminate()) {
			throw new DebugSupport.Refusal("This session cannot be terminated; it has probably ended already.");
		}
		launch.terminate();
	}
}
