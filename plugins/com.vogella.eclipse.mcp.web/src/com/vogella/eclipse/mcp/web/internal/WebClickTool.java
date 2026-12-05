package com.vogella.eclipse.mcp.web.internal;

import java.io.IOException;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Clicks an element of the open web page with real mouse events.
 */
public final class WebClickTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_web_click"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "CLICKS an element of the open web page, by ref or CSS selector, then waits to settle. A covered element is refused. Alerts and 'Leave site?' prompts are accepted (unsaved input is discarded); confirms and prompts are dismissed unless acceptDialogs."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				%s,
				    "doubleClick":    {"type":"boolean","default":false},
				    "force":          {"type":"boolean","default":false,"description":"Click even if covered (the cover receives it), inert or opening a new tab."},
				    "acceptDialogs":  {"type":"boolean","default":false,"description":"Accept confirms and prompts."},
				    "timeoutSeconds": {"type":"integer","default":10,"minimum":0,"maximum":120,"description":"Wait for the page to settle."}
				  },
				  "additionalProperties": false
				}""".formatted(WebPage.TARGET_PROPERTIES.indent(4).stripTrailing()); //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		return WebPage.exclusive(() -> run(arguments));
	}

	private static McpToolResult run(Map<String, Object> arguments) {
		ToolArguments args = ToolArguments.of(arguments);
		WebBrowser browser = WebBrowser.current();
		if (browser == null) {
			return McpToolResult.error(WebPage.NO_PAGE);
		}
		try {
			WebPage.Target target = WebPage.locate(browser, args, args.getBoolean("force", false)); //$NON-NLS-1$
			if (target.error() != null) {
				return WebPage.refused(target.error());
			}
			if (target.disabled()) {
				return WebPage.refused("The " + target.tag() //$NON-NLS-1$
						+ " is disabled, so the browser would not deliver a click to it; the page usually enables it once a form is complete."); //$NON-NLS-1$
			}
			if (target.fileInput()) {
				return WebPage.refused(
						"The element is a file input or a label for one. A click opens the system's file chooser, which these tools cannot see or answer, so it is refused; choosing files for an upload is not supported."); //$NON-NLS-1$
			}
			if (target.newTab() != null && !args.getBoolean("force", false)) { //$NON-NLS-1$
				return WebPage.refused("The link opens " + target.newTab() //$NON-NLS-1$
						+ " in a new tab, which these tools do not follow, and it would push this page into the background. Call eclipse_web_open with that url to go there, or pass force to click anyway."); //$NON-NLS-1$
			}
			String before = String.valueOf(browser.evaluate("location.href")); //$NON-NLS-1$
			browser.acceptConfirmations(args.getBoolean("acceptDialogs", false)); //$NON-NLS-1$
			try {
				UserInput.click(browser, target.x(), target.y(), args.getBoolean("doubleClick", false) ? 2 : 1); //$NON-NLS-1$
				JsonObject answer = WebPage.settleAndDescribe(browser, args, 10, before);
				answer.put("clicked", target.tag()); //$NON-NLS-1$
				if (target.matches() > 1) {
					answer.put("matches", Integer.valueOf(target.matches())); //$NON-NLS-1$
				}
				return McpToolResult.of(answer.toString());
			} finally {
				browser.acceptConfirmations(false);
			}
		} catch (IOException e) {
			return WebPage.failure(e);
		}
	}
}
