package com.vogella.eclipse.mcp.ui.internal;

import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;

/**
 * Puts an ad-hoc stylesheet on top of the running IDE's theme, and takes it away
 * again.
 */
public final class ApplyCssTool implements IMcpTool {

	/** Two full re-styles of every shell, so it needs more room than the other UI tools. */
	private static final long UI_TIMEOUT_SECONDS = 25;

	@Override
	public String getName() {
		return "eclipse_apply_css";
	}

	@Override
	public String getDescription() {
		return "Applies a CSS snippet to the running IDE and re-styles every shell. CHANGES WHAT THE PERSON AT THE IDE SEES. In memory only; each call replaces the previous snippet and 'reset' takes it back. Reports rule count and parse errors. IEclipsePreferences blocks only take full effect on theme activation. Check a match with eclipse_inspect_widget.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "css":   {"type":"string","description":"Stylesheet, e.g. 'CTabFolder ToolBar {background-color: #00ff00;}'."},
				    "reset": {"type":"boolean","default":false,"description":"Remove the applied snippet. Give instead of css."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String css = args.getString("css");
		boolean reset = args.getBoolean("reset", false);
		if (css == null && !reset) {
			return McpToolResult.error("Either 'css' or 'reset' is required.");
		}
		if (css != null && reset) {
			return McpToolResult.error("Give either 'css' or 'reset', not both.");
		}
		return UiThread.call(UI_TIMEOUT_SECONDS, () -> CssStyling.apply(css, reset));
	}
}
