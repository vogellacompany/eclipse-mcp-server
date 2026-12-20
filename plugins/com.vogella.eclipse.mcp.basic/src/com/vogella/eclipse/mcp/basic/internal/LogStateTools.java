package com.vogella.eclipse.mcp.basic.internal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;
import org.osgi.framework.FrameworkUtil;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.LogClearedHandlers;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.PlatformLogFile;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Resets what the Error Log reports, by marking a point in it or by clearing it.
 */
public final class LogStateTools {

	static final String MARKER_PREFIX = "mcplog";

	private LogStateTools() {
	}

	static Path logFile() {
		var location = Platform.getLogFileLocation();
		return location == null ? null : location.toFile().toPath();
	}

	/** The rotated sibling Eclipse moves the log to when it grows. */
	static Path rotatedFile(Path log) {
		return log.resolveSibling(log.getFileName().toString() + ".bak");
	}

	/** Records a point in the log, so that "everything after this" needs no clock. */
	public static final class Mark implements IMcpTool {

		@Override
		public String getName() {
			return "eclipse_mark_log";
		}

		@Override
		public String getDescription() {
			return "Returns a marker for the current end of the Error Log. Changes nothing. Pass it to eclipse_get_log_entries to read only later entries.";
		}

		@Override
		public String getInputSchema() {
			return """
					{"type":"object","properties":{},"additionalProperties":false}""";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			Path log = logFile();
			if (log == null) {
				return McpToolResult.error("This platform has no log file location.");
			}
			long position = 0;
			try {
				position = Files.exists(log) ? Files.size(log) : 0;
			} catch (IOException e) {
				return McpToolResult.error("Could not measure the log at %s: %s".formatted(log, e.getMessage()));
			}
			long at = System.currentTimeMillis();
			return McpToolResult.of(new JsonObject().put("marker", "%s-%d-%d".formatted(MARKER_PREFIX,
					Long.valueOf(position), Long.valueOf(at)))
					.put("logFile", log.toString())
					.put("position", Long.valueOf(position))
					.put("markedAt", Long.valueOf(at))
					.put("note",
							"Pass this as 'marker' to eclipse_get_log_entries to see only what was logged after this point.")
					.toString());
		}
	}

	/** Deletes the log, the way the Error Log view's own delete action does. */
	public static final class Clear implements IMcpTool {

		@Override
		public String getName() {
			return "eclipse_clear_log";
		}

		@Override
		public String getDescription() {
			return "DELETES THE ERROR LOG IRREVERSIBLY, including earlier sessions. Dry run by default.";
		}

		@Override
		public String getInputSchema() {
			return """
					{
					  "type": "object",
					  "properties": {
					    "dryRun":         {"type":"boolean","default":true,"description":"Report only, delete nothing."},
					    "includeRotated": {"type":"boolean","default":true,"description":"Also remove .log.bak."}
					  },
					  "additionalProperties": false
					}""";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			boolean dryRun = args.getBoolean("dryRun", true);
			boolean includeRotated = args.getBoolean("includeRotated", true);
			Path log = logFile();
			if (log == null) {
				return McpToolResult.error("This platform has no log file location.");
			}
			Path rotated = rotatedFile(log);

			JsonObject result = new JsonObject().put("logFile", log.toString())
					.put("dryRun", Boolean.valueOf(dryRun));
			JsonArray files = new JsonArray();
			int entries = count(log);
			long bytes = size(log);
			if (Files.exists(log)) {
				files.add(log.toString());
			}
			if (includeRotated && Files.exists(rotated)) {
				files.add(rotated.toString());
				entries += count(rotated);
				bytes += size(rotated);
			}
			result.put("files", files).put("entriesDiscarded", Integer.valueOf(entries))
					.put("bytes", Long.valueOf(bytes));
			if (files.size() == 0) {
				return McpToolResult.of(result.put("cleared", Boolean.FALSE)
						.put("note", "There is no log file to clear.").toString());
			}
			if (dryRun) {
				return McpToolResult.of(result.put("cleared", Boolean.FALSE)
						.put("note",
								"Nothing was deleted. Pass dryRun false to clear it, or use eclipse_mark_log to keep it.")
						.toString());
			}

			JsonArray failed = new JsonArray();
			try {
				Files.deleteIfExists(log);
			} catch (IOException e) {
				failed.add(log.toString());
			}
			if (includeRotated) {
				try {
					Files.deleteIfExists(rotated);
				} catch (IOException e) {
					failed.add(rotated.toString());
				}
			}
			if (failed.size() > 0) {
				return McpToolResult.of(result.put("cleared", Boolean.FALSE).put("couldNotDelete", failed).toString());
			}
			// before the probe entry of verify() is written, so that what the view shows
			// and what the file holds end up the same
			JsonObject uiUpdate = LogClearedHandlers.notifyCleared();
			result.put("cleared", Boolean.TRUE);
			if (uiUpdate != null) {
				result.put("errorLogView", uiUpdate);
			}
			return McpToolResult.of(result.put("stillLogging", verify()).toString());
		}

		/**
		 * Writes one entry and reads it back.
		 * <p>
		 * A delete can leave the framework appending to a file nothing can reach, so the result is checked here.
		 */
		private static JsonObject verify() {
			String probe = "Error Log cleared through eclipse_clear_log";
			ILog.get().info(probe);
			Path log = logFile();
			JsonObject verified = new JsonObject();
			try {
				if (log == null || !Files.exists(log)) {
					return verified.put("verified", Boolean.FALSE)
							.put("warning",
									"The log file did not reappear after an entry was written, so the framework may still be writing to the deleted file. Restart the IDE to be sure logging works.");
				}
				boolean found = Files.readString(log).contains(probe);
				return verified.put("verified", Boolean.valueOf(found))
						.put("warning", found ? null
								: "An entry written after the clear was not readable back from the log file.");
			} catch (IOException e) {
				return verified.put("verified", Boolean.FALSE).put("warning", String.valueOf(e.getMessage()));
			}
		}

		private static int count(Path file) {
			try {
				return Files.exists(file) ? PlatformLogFile.read(file).size() : 0;
			} catch (IOException e) {
				return 0;
			}
		}

		private static long size(Path file) {
			try {
				return Files.exists(file) ? Files.size(file) : 0;
			} catch (IOException e) {
				return 0;
			}
		}
	}

	/** Writes one entry into the Error Log, and proves that it arrived. */
	public static final class Write implements IMcpTool {

		private static final Set<String> SEVERITIES = Set.of("info", "warning", "error");

		@Override
		public String getName() {
			return "eclipse_log_status";
		}

		@Override
		public String getDescription() {
			return "WRITES TO THE USER'S ERROR LOG one entry, for testing log tooling or marking a run. verified says it was read back.";
		}

		@Override
		public String getInputSchema() {
			return """
					{
					  "type": "object",
					  "required": ["message"],
					  "properties": {
					    "message":           {"type":"string"},
					    "severity":          {"type":"string","enum":["info","warning","error"],"default":"info"},
					    "pluginId":          {"type":"string","description":"Defaults to the bundle of this tool."},
					    "includeStackTrace": {"type":"boolean","default":false,"description":"Attach a throwable."}
					  },
					  "additionalProperties": false
					}""";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			String message = args.getString("message");
			if (message == null) {
				return ToolErrors.missingArgument("message");
			}
			String severityName = args.getString("severity", "info");
			if (!SEVERITIES.contains(severityName)) {
				return McpToolResult.error("Unknown severity '%s', expected one of info, warning, error."
						.formatted(severityName));
			}
			int severity = severityOf(severityName);
			String pluginId = args.getString("pluginId",
					FrameworkUtil.getBundle(LogStateTools.class).getSymbolicName());
			boolean includeStackTrace = args.getBoolean("includeStackTrace", false);

			ILog.get().log(new Status(severity, pluginId, message, includeStackTrace ? new Exception(message) : null));

			JsonObject answer = new JsonObject().put("written", Boolean.TRUE)
					.put("severity", severityName)
					.put("pluginId", pluginId)
					.put("stackTrace", Boolean.valueOf(includeStackTrace));
			JsonObject verified = verify(message, pluginId, severity);
			answer.put("verified", verified.remove("verified"));
			Object warning = verified.remove("warning");
			if (warning != null) {
				answer.put("warning", warning);
			}
			return McpToolResult.of(answer.put("note",
					"Read the log with eclipse_get_log_entries; take a marker with eclipse_mark_log first to scope a later read to what came after this entry.").toString());
		}

		/**
		 * Reads the newest entries back from the log file and looks for this one.
		 * <p>
		 * {@link ILog} returns normally even when the file is unreachable, so arrival is proven by reading it back.
		 */
		private static JsonObject verify(String message, String pluginId, int severity) {
			Path log = logFile();
			if (log == null || !Files.exists(log)) {
				return new JsonObject().put("verified", Boolean.FALSE).put("warning",
						"The log file did not appear after an entry was written, so the entry may be going nowhere.");
			}
			try {
				List<PlatformLogFile.Entry> entries = PlatformLogFile.read(log);
				for (int i = entries.size() - 1; i >= 0; i--) {
					PlatformLogFile.Entry entry = entries.get(i);
					if (entry.severity() == severity && pluginId.equals(entry.plugin()) && message.equals(entry.message())) {
						return new JsonObject().put("verified", Boolean.TRUE);
					}
				}
				return new JsonObject().put("verified", Boolean.FALSE).put("warning",
						"The entry was written but could not be read back from the log file.");
			} catch (IOException e) {
				return new JsonObject().put("verified", Boolean.FALSE).put("warning", String.valueOf(e.getMessage()));
			}
		}

		private static int severityOf(String severity) {
			return switch (severity) {
			case "info" -> IStatus.INFO;
			case "warning" -> IStatus.WARNING;
			default -> IStatus.ERROR;
			};
		}
	}
}
