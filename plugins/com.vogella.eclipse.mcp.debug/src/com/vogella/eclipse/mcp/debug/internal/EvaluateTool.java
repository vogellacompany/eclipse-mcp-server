package com.vogella.eclipse.mcp.debug.internal;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.debug.core.DebugException;
import org.eclipse.debug.core.model.IStackFrame;
import org.eclipse.debug.core.model.IThread;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.debug.core.IJavaDebugTarget;
import org.eclipse.jdt.debug.core.IJavaStackFrame;
import org.eclipse.jdt.debug.core.IJavaThread;
import org.eclipse.jdt.debug.eval.EvaluationManager;
import org.eclipse.jdt.debug.eval.IAstEvaluationEngine;
import org.eclipse.jdt.debug.eval.IEvaluationListener;
import org.eclipse.jdt.debug.eval.IEvaluationResult;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Evaluates a Java expression in a stack frame of the debugged program, through
 * the AST evaluation engine JDT's own display view uses.
 */
public final class EvaluateTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_debug_evaluate";
	}

	@Override
	public String getDescription() {
		return "Evaluates a Java expression in a frame of a suspended thread. RUNS CODE INSIDE THE DEBUGGED PROGRAM, side effects included. Compile errors come back in problems; timedOut leaves the evaluation running.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "required": ["expression"],
				  "properties": {
				    "sessionId":      {"type":"string","description":"Defaults to the only live session started by MCP."},
				    "expression":     {"type":"string","description":"Java expression or statement."},
				    "thread":         {"type":"string","description":"Defaults to the single suspended thread."},
				    "frame":          {"type":"integer","default":0,"minimum":0,"maximum":500,"description":"0 is the top."},
				    "timeoutSeconds": {"type":"integer","default":10,"minimum":1,"maximum":20},
				    "maxValueLength": {"type":"integer","default":500,"minimum":10,"maximum":100000}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String expression = args.getString("expression");
		if (expression == null) {
			return ToolErrors.missingArgument("expression");
		}
		int maxValueLength = args.getInt("maxValueLength", 500, 10, 100_000);
		int timeout = CallBudget.boundedWaitSeconds(args.getInt("timeoutSeconds", 10, 1, 20));
		try {
			DebugSessionRegistry.Session session = DebugSupport.requireSession(args.getString("sessionId"));
			var target = DebugSupport.target(session);
			IThread thread = DebugSupport.requireThread(target, args.getString("thread"));
			if (!(thread instanceof IJavaThread javaThread) || !javaThread.isSuspended()) {
				throw new DebugSupport.Refusal(
						"Evaluation needs a suspended thread; '%s' is not.".formatted(DebugSupport.name(thread)));
			}
			IStackFrame[] stack = javaThread.getStackFrames();
			int frameIndex = args.getInt("frame", 0, 0, 500);
			if (frameIndex >= stack.length || !(stack[frameIndex] instanceof IJavaStackFrame frame)) {
				throw new DebugSupport.Refusal("Frame %d does not exist; '%s' has %d frames.".formatted(
						Integer.valueOf(frameIndex), DebugSupport.name(thread), Integer.valueOf(stack.length)));
			}
			IJavaProject project = projectOf(frame, session);
			if (project == null) {
				throw new DebugSupport.Refusal(
						"No workspace project can supply the types for this frame's class, so there is nothing to compile the expression against. The launch configuration names no project and no open Java project on the workspace resolves the declaring type; open the project that contains it, or evaluate in a frame whose class is in the workspace.");
			}

			IAstEvaluationEngine engine = EvaluationManager.newAstEvaluationEngine(project,
					(IJavaDebugTarget) target);
			try {
				CountDownLatch done = new CountDownLatch(1);
				EvaluationResultBox box = new EvaluationResultBox();
				IEvaluationListener listener = result -> {
					box.result = result;
					done.countDown();
				};
				// explicit user-visible evaluation, not an implicit one like a watch expression
				engine.evaluate(expression, frame, listener, org.eclipse.debug.core.DebugEvent.EVALUATION, false);
				boolean finished = done.await(timeout, TimeUnit.SECONDS);
				if (!finished || box.result == null) {
					return McpToolResult.of(new JsonObject().put("sessionId", session.id())
							.put("expression", expression).put("timedOut", Boolean.TRUE)
							.put("note", "No result within %d seconds; the evaluation may still be queued or running."
									.formatted(Integer.valueOf(timeout)))
							.toString());
				}
				return McpToolResult.of(answer(session, expression, box.result, maxValueLength).toString());
			} finally {
				engine.dispose();
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new McpToolException("Interrupted while waiting for the evaluation.", e);
		} catch (DebugException e) {
			throw new McpToolException("Could not evaluate '%s': %s".formatted(expression, e.getMessage()), e);
		} catch (DebugSupport.Refusal e) {
			return McpToolResult.error(e.getMessage());
		}
	}

	private static final class EvaluationResultBox {

		volatile IEvaluationResult result;
	}

	private JsonObject answer(DebugSessionRegistry.Session session, String expression, IEvaluationResult result,
			int maxValueLength) {
		JsonObject json = new JsonObject().put("sessionId", session.id()).put("expression", expression)
				.put("timedOut", Boolean.FALSE);
		JsonArray problems = new JsonArray();
		for (String message : result.getErrorMessages()) {
			problems.add(message);
		}
		json.put("problems", problems);
		if (result.getException() != null) {
			String message = result.getException().getMessage();
			json.put("exception", message == null || message.isBlank() ? String.valueOf(result.getException())
					: message);
		}
		if (!result.hasErrors() && result.getValue() != null) {
			String full = DebugSupport.valueString(result.getValue(), Integer.MAX_VALUE);
			json.put("declaredType", referenceType(result)).put("valueTruncated", Boolean.valueOf(full.length() > maxValueLength));
			json.put("value", full.length() > maxValueLength ? full.substring(0, maxValueLength) : full);
		}
		return json;
	}

	private static String referenceType(IEvaluationResult result) {
		try {
			return result.getValue().getReferenceTypeName();
		} catch (DebugException | RuntimeException e) {
			return null;
		}
	}

	/**
	 * The project whose classpath can compile an expression against this frame.
	 * <p>
	 * The launch configuration is asked first, because it names the project the
	 * caller launched and answers without touching the workspace. The scan is the
	 * fallback for a launch whose configuration names no project.
	 */
	static IJavaProject projectOf(IJavaStackFrame frame, DebugSessionRegistry.Session session) {
		IJavaProject fromLaunch = launchProject(session);
		if (fromLaunch != null) {
			return fromLaunch;
		}
		String typeName;
		try {
			typeName = frame.getDeclaringTypeName();
		} catch (org.eclipse.debug.core.DebugException e) {
			return null;
		}
		return projectDeclaring(typeName);
	}

	/**
	 * The Java project that declares the type a stack frame names, or for a library
	 * type the first project that has it on its classpath.
	 * <p>
	 * The debug model names a generic type with its type parameters, as in
	 * {@code p.Box<T>}, which {@code IJavaProject.findType} does not resolve for a
	 * top-level type, so the parameters are cut off first. A project that sees a
	 * workspace type through a project dependency answers with the project that
	 * owns it, so the expression compiles against the declaring project whatever
	 * the scan order.
	 */
	public static IJavaProject projectDeclaring(String declaringTypeName) {
		String typeName = withoutTypeParameters(declaringTypeName);
		for (var project : org.eclipse.core.resources.ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
			// one project that cannot answer must not end the scan: findType throws for a
			// project without the Java nature
			try {
				if (!project.isAccessible() || !project.hasNature(org.eclipse.jdt.core.JavaCore.NATURE_ID)) {
					continue;
				}
				IJavaProject javaProject = org.eclipse.jdt.core.JavaCore.create(project);
				org.eclipse.jdt.core.IType type = javaProject == null ? null : javaProject.findType(typeName);
				if (type != null) {
					return type.getJavaProject();
				}
			} catch (org.eclipse.core.runtime.CoreException e) {
				continue;
			}
		}
		return null;
	}

	/** The type name up to its type parameters: {@code p.Box<K,V>} becomes {@code p.Box}. */
	static String withoutTypeParameters(String typeName) {
		int open = typeName.indexOf('<');
		return open < 0 ? typeName : typeName.substring(0, open);
	}

	/** The project the launch configuration names, when it names one that exists. */
	private static IJavaProject launchProject(DebugSessionRegistry.Session session) {
		try {
			var launch = session.launch();
			var configuration = launch == null ? null : launch.getLaunchConfiguration();
			if (configuration == null) {
				return null;
			}
			String name = configuration.getAttribute(
					org.eclipse.jdt.launching.IJavaLaunchConfigurationConstants.ATTR_PROJECT_NAME, (String) null);
			if (name == null || name.isBlank()) {
				return null;
			}
			var project = org.eclipse.core.resources.ResourcesPlugin.getWorkspace().getRoot().getProject(name);
			if (!project.isAccessible() || !project.hasNature(org.eclipse.jdt.core.JavaCore.NATURE_ID)) {
				return null;
			}
			return org.eclipse.jdt.core.JavaCore.create(project);
		} catch (org.eclipse.core.runtime.CoreException | RuntimeException e) {
			return null;
		}
	}
}
