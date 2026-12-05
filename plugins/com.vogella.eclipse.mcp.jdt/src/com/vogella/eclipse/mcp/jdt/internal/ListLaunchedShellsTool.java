package com.vogella.eclipse.mcp.jdt.internal;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.debug.core.DebugException;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.model.IDebugTarget;
import org.eclipse.debug.core.model.IProcess;
import org.eclipse.debug.core.model.IThread;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;
import com.vogella.eclipse.mcp.jdt.internal.hotswap.ShellListAgent;

/** Lists the SWT shells of a Java application launched from this IDE. */
public final class ListLaunchedShellsTool implements IMcpTool {

	private static final int MAX_ATTACH_SECONDS = 25;

	/** Left of the attach time for the helper JVM itself. */
	private static final int HELPER_SECONDS = 8;

	private static final int JAVA_17_CLASS_VERSION = 61;

	/** SWT's PRIMARY_MODAL, APPLICATION_MODAL and SYSTEM_MODAL. */
	private static final int MODAL = 1 << 15 | 1 << 16 | 1 << 17;

	private record Target(long pid, ILaunch launch, IProcess process) {
		String name() {
			return "%d (%s)".formatted(Long.valueOf(pid), process.getLabel()); //$NON-NLS-1$
		}
	}

	@Override
	public String getName() {
		return "eclipse_list_launched_shells"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Lists the SWT shells of a Java application launched from this IDE (Java 17+), and whether its UI thread answers; if not, its stack. LOADS A JAVA AGENT INTO THE LAUNCHED JVM, which stays until that JVM exits."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "pid":              {"type":"integer","description":"Process id of the launch; optional when one Java launch is running."},
				    "uiTimeoutSeconds": {"type":"integer","default":5,"minimum":1,"maximum":15,"description":"Wait for the UI thread."},
				    "maxResults":       {"type":"integer","default":100,"minimum":1,"maximum":1000}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		int pid = args.getInt("pid", 0, 0, Integer.MAX_VALUE); //$NON-NLS-1$
		int uiTimeout = args.getInt("uiTimeoutSeconds", 5, 1, 15); //$NON-NLS-1$
		int maxResults = args.getInt("maxResults", 100, 1, 1000); //$NON-NLS-1$
		List<Target> running = running();
		if (pid == 0 && running.isEmpty()) {
			return McpToolResult.of(new JsonObject().put("displays", new JsonArray()).put("total", Integer.valueOf(0)) //$NON-NLS-1$ //$NON-NLS-2$
					.put("note", "No Java application launched from this IDE is running.").toString()); //$NON-NLS-1$ //$NON-NLS-2$
		}
		List<Target> matching = running.stream().filter(target -> pid == 0 || target.pid() == pid).toList();
		if (matching.size() != 1) {
			String known = running.isEmpty() ? "none" : String.join(", ", running.stream().map(Target::name).toList()); //$NON-NLS-1$ //$NON-NLS-2$
			return McpToolResult.error("Pass the 'pid' of one running Java launch of this IDE. Running: " + known); //$NON-NLS-1$
		}
		Target target = matching.get(0);
		if (suspended(target.launch())) {
			return McpToolResult.error(
					"The launch is suspended in the debugger, so it cannot answer; resume it with eclipse_debug_control."); //$NON-NLS-1$
		}
		int attachSeconds = Math.min(MAX_ATTACH_SECONDS, CallBudget.maxWaitSeconds());
		int uiMillis = Math.max(1, Math.min(uiTimeout, attachSeconds - HELPER_SECONDS)) * 1000;
		Properties found = attach(target.pid(), uiMillis, attachSeconds);
		if (found.getProperty("error") != null) { //$NON-NLS-1$
			throw new McpToolException("The agent failed in the launched JVM: " + found.getProperty("error")); //$NON-NLS-1$ //$NON-NLS-2$
		}
		return McpToolResult.of(describe(target, found, maxResults).toString());
	}

	/** Only Java processes: attaching signals the target, which can kill any other program. */
	private static List<Target> running() {
		List<Target> targets = new ArrayList<>();
		for (ILaunch launch : DebugPlugin.getDefault().getLaunchManager().getLaunches()) {
			for (IProcess process : launch.getProcesses()) {
				String pid = process.getAttribute(IProcess.ATTR_PROCESS_ID);
				if (!process.isTerminated() && pid != null
						&& "java".equals(process.getAttribute(IProcess.ATTR_PROCESS_TYPE))) { //$NON-NLS-1$
					targets.add(new Target(Long.parseLong(pid), launch, process));
				}
			}
		}
		return targets;
	}

	private static boolean suspended(ILaunch launch) {
		for (IDebugTarget target : launch.getDebugTargets()) {
			if (target.isSuspended()) {
				return true;
			}
			try {
				for (IThread thread : target.getThreads()) {
					if (thread.isSuspended()) {
						return true;
					}
				}
			} catch (DebugException e) {
				// a target that cannot list its threads is left to the attach timeout
			}
		}
		return false;
	}

	private static Properties attach(long pid, int uiMillis, int attachSeconds) throws McpToolException {
		try {
			Path jar = HotSwapSupport.writeAgentJar("shell-list-agent.jar", ShellListAgent.class.getName(), //$NON-NLS-1$
					JAVA_17_CLASS_VERSION);
			Path result = Files.createTempFile(HotSwapSupport.stateDirectory(), "shells", ".properties"); //$NON-NLS-1$ //$NON-NLS-2$
			try {
				HotSwapSupport.runHelper(HotSwapSupport.defaultJava(), jar, pid, uiMillis + "," + result, //$NON-NLS-1$
						attachSeconds);
				Properties found = new Properties();
				try (Reader in = Files.newBufferedReader(result, StandardCharsets.UTF_8)) {
					found.load(in);
				}
				if (found.isEmpty()) {
					throw new McpToolException("The agent wrote no result; see the launch's stderr."); //$NON-NLS-1$
				}
				return found;
			} finally {
				Files.deleteIfExists(result);
			}
		} catch (IOException e) {
			throw new McpToolException("Could not exchange files with the agent", e); //$NON-NLS-1$
		}
	}

	private static JsonObject describe(Target target, Properties found, int maxResults) {
		JsonArray displays = new JsonArray();
		int total = 0;
		for (int d = 0; d < number(found, "displays"); d++) { //$NON-NLS-1$
			String prefix = "d" + d + '.'; //$NON-NLS-1$
			JsonObject display = new JsonObject().put("thread", found.getProperty(prefix + "thread")) //$NON-NLS-1$ //$NON-NLS-2$
					.put("responding", Boolean.valueOf(found.getProperty(prefix + "responding"))); //$NON-NLS-1$ //$NON-NLS-2$
			for (String key : List.of("threadState", "stack", "error")) { //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				if (found.getProperty(prefix + key) != null) {
					display.put(key, found.getProperty(prefix + key));
				}
			}
			if (found.getProperty(prefix + "shells") != null) { //$NON-NLS-1$
				JsonArray shells = new JsonArray();
				for (int s = 0; s < number(found, prefix + "shells"); s++, total++) { //$NON-NLS-1$
					if (total < maxResults) {
						shells.add(shell(found, prefix + 's' + s + '.'));
					}
				}
				display.put("shells", shells); //$NON-NLS-1$
			}
			displays.add(display);
		}
		JsonObject json = new JsonObject().put("pid", Long.valueOf(target.pid())) //$NON-NLS-1$
				.put("label", target.process().getLabel()) //$NON-NLS-1$
				.put("swtLoaded", Boolean.valueOf(found.getProperty("swt"))) //$NON-NLS-1$ //$NON-NLS-2$
				.put("displays", displays) //$NON-NLS-1$
				.put("total", Integer.valueOf(total)) //$NON-NLS-1$
				.put("truncated", Boolean.valueOf(total > maxResults)); //$NON-NLS-1$
		if (displays.size() == 0) {
			json.put("note", "The launched JVM has no SWT display (yet)."); //$NON-NLS-1$ //$NON-NLS-2$
		}
		return json;
	}

	private static JsonObject shell(Properties found, String key) {
		JsonObject bounds = new JsonObject();
		for (String field : List.of("x", "y", "width", "height")) { //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$
			bounds.put(field, Integer.valueOf(number(found, key + field)));
		}
		return new JsonObject().put("title", found.getProperty(key + "title")) //$NON-NLS-1$ //$NON-NLS-2$
				.put("visible", Boolean.valueOf(found.getProperty(key + "visible"))) //$NON-NLS-1$ //$NON-NLS-2$
				.put("active", Boolean.valueOf(found.getProperty(key + "active"))) //$NON-NLS-1$ //$NON-NLS-2$
				.put("modal", Boolean.valueOf((number(found, key + "style") & MODAL) != 0)) //$NON-NLS-1$ //$NON-NLS-2$
				.put("bounds", bounds); //$NON-NLS-1$
	}

	private static int number(Properties found, String key) {
		return Integer.parseInt(found.getProperty(key, "0")); //$NON-NLS-1$
	}
}
