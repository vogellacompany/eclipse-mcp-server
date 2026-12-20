package com.vogella.eclipse.mcp.basic.internal;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.FileLocations;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Runs a command in an absolute directory and captures its output.
 */
public final class RunCommandTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_run_command";
	}

	@Override
	public String getDescription() {
		return "RUNS ARBITRARY CODE: a command with the rights of the user running the IDE. Returns a commandId to poll with eclipse_get_command_output. stdout and stderr are merged; the last 2000 lines are kept. On Linux and macOS it runs with the environment of the user's interactive shell, read from $SHELL's startup files, so tools set up there (SDKMAN, nvm) are on PATH; on Windows it keeps the IDE's. environmentSource says which.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "command":   {"type":"string","description":"Shell command line."},
				    "args":      {"type":"array","items":{"type":"string"},"description":"Command and arguments without a shell; takes precedence over command."},
				    "directory": {"type":"string","description":"Absolute working directory."},
				    "environment": {"type":"object","additionalProperties":{"type":"string"},"description":"Extra environment variables."},
				    "wait":      {"type":"boolean","default":false,"description":"Wait instead of returning a handle; only for commands taking seconds."},
				    "timeoutSeconds": {"type":"integer","default":25,"minimum":1,"maximum":3600,"description":"Wait limit, also bounded by the server call timeout."}
				  },
				  "required": ["directory"],
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String directoryName = args.getString("directory");
		if (directoryName == null || directoryName.isBlank()) {
			return McpToolResult.error("Give the absolute 'directory' to run in.");
		}
		List<String> command = command(arguments, args);
		if (command.isEmpty()) {
			return McpToolResult.error("Give 'command' as a line, or 'args' as a list.");
		}
		Path directory;
		try {
			directory = Path.of(directoryName.strip());
		} catch (InvalidPathException e) {
			return McpToolResult.error("'%s' is not a valid file system path: %s".formatted(directoryName, e.getReason()));
		}
		if (!directory.isAbsolute()) {
			return McpToolResult.error("'%s' is not absolute. Give the full path.".formatted(directoryName));
		}
		if (!Files.isDirectory(directory)) {
			return McpToolResult.error("There is no directory at '%s'.".formatted(directory));
		}
		CommandRegistry.Execution execution = CommandRegistry.getInstance().start(command, directory,
				environment(arguments));
		int requested = args.getInt("timeoutSeconds", 25, 1, 3600);
		int bounded = CallBudget.boundedWaitSeconds(requested);
		boolean wait = args.getBoolean("wait", false);
		if (wait) {
			execution.await(bounded * 1000L);
		}
		JsonObject json = CommandOutput.describe(execution, 100);
		if (execution.isRunning()) {
			String clamped = !wait ? null : CallBudget.clampNote(requested, bounded,
					"eclipse_get_command_output with this commandId");
			json.put("note", clamped == null
					? "Still running. Poll eclipse_get_command_output with this commandId, and pass cancel to stop it."
					: clamped);
		}
		return McpToolResult.of(json.toString());
	}

	private static List<String> command(Map<String, Object> arguments, ToolArguments args) {
		if (arguments != null && arguments.get("args") instanceof List<?> list && !list.isEmpty()) {
			List<String> values = new ArrayList<>();
			list.forEach(value -> values.add(String.valueOf(value)));
			return values;
		}
		String line = args.getString("command");
		if (line == null || line.isBlank()) {
			return List.of();
		}
		// through a shell, because the point of the string form is that a caller can
		// write the command line it would type
		return FileLocations.isWindows() ? List.of("cmd.exe", "/c", line)
				: List.of("/bin/sh", "-c", line);
	}

	private static Map<String, String> environment(Map<String, Object> arguments) {
		if (arguments == null || !(arguments.get("environment") instanceof Map<?, ?> map)) {
			return Map.of();
		}
		Map<String, String> values = new LinkedHashMap<>();
		map.forEach((key, value) -> values.put(String.valueOf(key), String.valueOf(value)));
		return values;
	}

	/** Shared shape of a command handle, so the two tools cannot describe one differently. */
	static final class CommandOutput {

		private CommandOutput() {
		}

		static JsonObject describe(CommandRegistry.Execution execution, int tailLines) {
			JsonArray command = new JsonArray();
			execution.command().forEach(command::add);
			List<String> tail = execution.tail(tailLines);
			JsonObject json = new JsonObject().put("commandId", execution.id())
					.put("command", command)
					.put("directory", execution.directory())
					.put("state", execution.state())
					.put("exitCode", execution.isRunning() ? null : Integer.valueOf(execution.exitCode()))
					.put("elapsedMillis", Long.valueOf(execution.elapsedMillis()))
					.put("droppedLines", Integer.valueOf(execution.droppedLines()))
					.put("output", String.join("\n", tail));
			// not known yet while the shell is still being read
			if (!execution.environmentSource().isEmpty()) {
				json.put("environmentSource", execution.environmentSource());
			}
			return json;
		}
	}
}
