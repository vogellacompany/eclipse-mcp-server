package com.vogella.eclipse.mcp.debug.internal;

import java.nio.file.Files;
import java.util.Arrays;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.debug.core.DebugException;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.model.IProcess;
import org.eclipse.debug.core.model.IStreamMonitor;
import org.eclipse.debug.core.model.IStreamsProxy;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reads the console output of the processes of a debug session, and on request the platform log of a launched
 * Eclipse application.
 */
public final class GetLaunchOutputTool implements IMcpTool {

	/** Cap per stream, so one endless line cannot make the answer unbounded. */
	private static final int MAX_CHARS = 200_000;

	@Override
	public String getName() {
		return "eclipse_get_launch_output";
	}

	@Override
	public String getDescription() {
		return "Reads the last stdout and stderr lines of a launch's processes, with terminated and exitValue. includeLog adds the launched Eclipse/RCP application's .metadata/.log, where such applications report errors. Read-only.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "sessionId": {"type":"string","description":"Optional when exactly one session is live or exists."},
				    "pattern":   {"type":"string","description":"Regex filtering lines and log entries."},
				    "tailLines": {"type":"integer","default":200,"minimum":1,"maximum":5000,"description":"Lines kept per stream."},
				    "includeLog": {"type":"boolean","default":false,"description":"Also read the launched application's platform log."},
				    "logAllRuns": {"type":"boolean","default":false,"description":"With includeLog, include other runs too."},
				    "maxResults": {"type":"integer","default":50,"minimum":1,"maximum":500,"description":"With includeLog, log entries returned."},
				    "includeStackTraces": {"type":"boolean","default":true,"description":"With includeLog, include stack traces."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		int tailLines = args.getInt("tailLines", 200, 1, 5000);
		int maxResults = args.getInt("maxResults", 50, 1, 500);
		boolean includeLog = args.getBoolean("includeLog", false);
		Pattern pattern = null;
		if (args.getString("pattern") != null) {
			try {
				pattern = Pattern.compile(args.getString("pattern"));
			} catch (PatternSyntaxException e) {
				throw new McpToolException("pattern is not a valid regular expression: %s".formatted(e.getDescription()));
			}
		}
		DebugSessionRegistry.Session session = select(DebugSessionRegistry.getInstance(),
				args.getString("sessionId"));
		ILaunch launch = session.launch();
		JsonArray processes = new JsonArray();
		if (launch != null) {
			for (IProcess process : launch.getProcesses()) {
				processes.add(describe(process, tailLines, pattern));
			}
		}
		JsonObject json = new JsonObject().put("sessionId", session.id())
				.put("terminated", Boolean.valueOf(session.terminated()))
				.put("processes", processes);
		if (includeLog) {
			json.put("log", LaunchedApplicationLog.describe(launch, args.getBoolean("logAllRuns", false), pattern,
					maxResults, args.getBoolean("includeStackTraces", true)));
		} else {
			LaunchedApplicationLog.Workspace workspace = LaunchedApplicationLog.workspaceOf(launch);
			if (workspace.path() != null && Files.exists(workspace.logFile())) {
				json.put("logNote", "The launched application has its own log at %s; pass includeLog to read it."
						.formatted(workspace.logFile()));
			}
		}
		if (processes.size() == 0) {
			json.put("note", "No process is registered for this launch yet, or none was started.");
		}
		return McpToolResult.of(json.toString());
	}

	private static DebugSessionRegistry.Session select(DebugSessionRegistry registry, String sessionId)
			throws McpToolException {
		if (sessionId != null) {
			DebugSessionRegistry.Session session = registry.find(sessionId);
			if (session == null) {
				throw new McpToolException("No debug session '%s'. Known ids, oldest first: %s".formatted(sessionId,
						String.join(", ", registry.ids())));
			}
			return session;
		}
		DebugSessionRegistry.Session live = registry.singleLive();
		if (live != null) {
			return live;
		}
		var all = registry.all();
		if (all.size() == 1) {
			return all.get(0);
		}
		throw new McpToolException(
				"Pass 'sessionId'. Known ids, oldest first: %s".formatted(String.join(", ", registry.ids())));
	}

	private static JsonObject describe(IProcess process, int tailLines, Pattern pattern) {
		JsonObject entry = new JsonObject().put("label", process.getLabel())
				.put("pid", process.getAttribute(IProcess.ATTR_PROCESS_ID))
				.put("terminated", Boolean.valueOf(process.isTerminated()));
		if (process.isTerminated()) {
			try {
				entry.put("exitValue", Integer.valueOf(process.getExitValue()));
			} catch (DebugException e) {
				// a process that cannot say how it ended still ended
			}
		}
		IStreamsProxy streams = process.getStreamsProxy();
		if (streams == null) {
			return entry.put("note", "This process has no console streams, so its output is not captured.");
		}
		return entry.put("stdout", tail(streams.getOutputStreamMonitor(), tailLines, pattern))
				.put("stderr", tail(streams.getErrorStreamMonitor(), tailLines, pattern));
	}

	/** Everything the launch's processes printed so far, both streams. */
	static String contents(ILaunch launch) {
		StringBuilder text = new StringBuilder();
		if (launch != null) {
			for (IProcess process : launch.getProcesses()) {
				IStreamsProxy streams = process.getStreamsProxy();
				if (streams != null) {
					for (IStreamMonitor monitor : new IStreamMonitor[] { streams.getOutputStreamMonitor(),
							streams.getErrorStreamMonitor() }) {
						if (monitor != null && monitor.getContents() != null) {
							text.append(monitor.getContents()).append('\n');
						}
					}
				}
			}
		}
		return text.toString();
	}

	private static JsonObject tail(IStreamMonitor monitor, int tailLines, Pattern pattern) {
		String contents = monitor == null || monitor.getContents() == null ? "" : monitor.getContents();
		String[] lines = contents.isEmpty() ? new String[0] : contents.split("\\R", -1);
		int count = lines.length;
		if (count > 0 && lines[count - 1].isEmpty()) {
			count--;
		}
		if (pattern != null) {
			lines = Arrays.stream(lines, 0, count).filter(line -> pattern.matcher(line).find()).toArray(String[]::new);
			count = lines.length;
		}
		int from = Math.max(0, count - tailLines);
		String text = String.join("\n", Arrays.copyOfRange(lines, from, count));
		boolean cut = false;
		while (text.length() > MAX_CHARS && from < count - 1) {
			// whole lines only, so returned counts exactly what text holds
			text = text.substring(lines[from].length() + 1);
			from++;
			cut = true;
		}
		if (text.length() > MAX_CHARS) {
			text = text.substring(text.length() - MAX_CHARS);
			cut = true;
		}
		return new JsonObject().put("total", Integer.valueOf(count))
				.put("returned", Integer.valueOf(count - from))
				.put("truncated", Boolean.valueOf(from > 0 || cut))
				.put("text", text);
	}
}
