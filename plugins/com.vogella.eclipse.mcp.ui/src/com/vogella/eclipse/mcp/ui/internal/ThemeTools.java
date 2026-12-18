package com.vogella.eclipse.mcp.ui.internal;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Lists the registered themes and switches the active one, through the same
 * reflective engine access {@code CssStyling} uses.
 */
public final class ThemeTools {

	/** Two full re-styles of every shell, so it needs the room ApplyCssTool needs. */
	private static final long UI_TIMEOUT_SECONDS = 25;

	private ThemeTools() {
	}

	/** Lists every theme the engine has registered. */
	public static final class ListThemes implements IMcpTool {

		@Override
		public String getName() {
			return "eclipse_list_themes";
		}

		@Override
		public String getDescription() {
			return "Lists the IDE's registered CSS themes (id, label) and the active one. READ ONLY.";
		}

		@Override
		public String getInputSchema() {
			return """
					{
					  "type": "object",
					  "properties": {
					    "maxResults":{"type":"integer","default":200,"minimum":1,"maximum":1000}
					  },
					  "additionalProperties": false
					}""";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			int maxResults = args.getInt("maxResults", 200, 1, 1000);
			return UiThread.call(UI_TIMEOUT_SECONDS, () -> CssStyling.listThemes(maxResults));
		}
	}

	/** Switches the active theme. */
	public static final class SetTheme implements IMcpTool {

		@Override
		public String getName() {
			return "eclipse_set_theme";
		}

		@Override
		public String getDescription() {
			return "Switches the IDE theme. CHANGES WHAT THE USER SEES, across restarts unless persist is false. Answers previousThemeId. A theme from a bundle installed this session needs a restart first. Applying a theme drops CSS snippets applied on top.";
		}

		@Override
		public String getInputSchema() {
			return """
					{
					  "type": "object",
					  "properties": {
					    "theme":{"type":"string","description":"Theme id or label."},
					    "persist":{"type":"boolean","default":true,"description":"Keep across restarts."}
					  },
					  "required": ["theme"],
					  "additionalProperties": false
					}""";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			String wanted = args.getString("theme");
			if (wanted == null) {
				return McpToolResult.error("The argument 'theme' is required. Use eclipse_list_themes.");
			}
			boolean persist = args.getBoolean("persist", true);
			UiThread.TimedOutcome outcome = UiThread.timed(UI_TIMEOUT_SECONDS, () -> CssStyling.switchTheme(wanted,
					persist));
			if (outcome.error() != null) {
				return McpToolResult.error(outcome.error());
			}
			if (outcome.timedOut()) {
				return McpToolResult.of(new JsonObject().put("switched", Boolean.FALSE)
						.put("theme", wanted)
						.put("timedOut", Boolean.TRUE)
						.put("note", "The switch did not finish within %d seconds, because a theme change restyles every shell. It may have completed anyway; ask eclipse_list_themes which theme is active before retrying."
								.formatted(Long.valueOf(UI_TIMEOUT_SECONDS)))
						.toString());
			}
			return McpToolResult.of(outcome.value().toString());
		}
	}

	/** Registers a theme from a stylesheet on disk, for this session only. */
	public static final class RegisterTheme implements IMcpTool {

		@Override
		public String getName() {
			return "eclipse_register_theme";
		}

		@Override
		public String getDescription() {
			return "Registers a theme from a stylesheet on disk so it can be selected without a restart. MODIFIES THIS SESSION'S THEME REGISTRY ONLY; gone after a restart.";
		}

		@Override
		public String getInputSchema() {
			return """
					{
					  "type": "object",
					  "properties": {
					    "id":{"type":"string"},
					    "label":{"type":"string"},
					    "css":{"type":"string","description":"File path or file: URI; read on each activation, so keep the file."}
					  },
					  "required": ["id","label","css"],
					  "additionalProperties": false
					}""";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			String id = args.getString("id");
			String label = args.getString("label");
			String css = args.getString("css");
			if (id == null || label == null || css == null) {
				return McpToolResult.error("The arguments 'id', 'label' and 'css' are all required.");
			}
			String stylesheetUri = stylesheetUri(css);
			if (stylesheetUri == null) {
				return McpToolResult.error("No stylesheet at '%s'.".formatted(css));
			}
			return UiThread.call(UI_TIMEOUT_SECONDS, () -> CssStyling.registerTheme(id, label, stylesheetUri));
		}

		/**
		 * Turns a bare path into an absolute file URI; a URI with a scheme passes
		 * through. The scheme is two characters at least, because a one letter one is
		 * a Windows drive: {@code C:\themes\dark.css} otherwise reads as a URI and
		 * is handed to the CSS engine unchanged, which finds nothing there.
		 */
		private static String stylesheetUri(String css) {
			if (!css.matches("(?i)[a-z][a-z0-9+.-]+:.*")) {
				Path path = Path.of(css);
				if (!Files.exists(path)) {
					return null;
				}
				return path.toAbsolutePath().toUri().toString();
			}
			return css;
		}
	}
}
