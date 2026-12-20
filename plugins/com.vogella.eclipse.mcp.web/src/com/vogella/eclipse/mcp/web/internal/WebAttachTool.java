package com.vogella.eclipse.mcp.web.internal;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Attaches the web tools to a page that is already open in a running Chromium or Electron application, such as a VS
 * Code window, without loading anything into it, so the other web tools snapshot, click, type into and capture it.
 */
public final class WebAttachTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_web_attach";
	}

	@Override
	public String getDescription() {
		return "Attaches the web tools to a page already open in an app started with --remote-debugging-port: an Electron app such as VS Code (code --remote-debugging-port=9222), or a tab of Chrome or Edge. Nothing is loaded; the other eclipse_web_* tools then act on that page, and eclipse_web_close only lets go of it. With several pages, pass target; the answer lists them.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "connectUrl": {"type":"string","description":"DevTools endpoint, e.g. http://localhost:9222."},
				    "target":     {"type":"string","description":"Page id, or part of its title or url, e.g. the folder a VS Code window shows. Needed when there are several pages."}
				  },
				  "required": ["connectUrl"],
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		return WebPage.exclusive(() -> run(arguments));
	}

	private static McpToolResult run(Map<String, Object> arguments) {
		ToolArguments args = ToolArguments.of(arguments);
		String connect = args.getString("connectUrl");
		String endpoint = connect == null ? null : WebOpenTool.endpoint(connect);
		if (endpoint == null) {
			return McpToolResult.error("connectUrl must be the http address of a DevTools endpoint, e.g. http://localhost:9222"
					+ (connect == null ? "." : ", not " + connect + "."));
		}
		String target = args.getString("target");
		if (target != null && target.isBlank()) {
			target = null;
		}
		try {
			WebBrowser browser = WebBrowser.attach(endpoint, target);
			JsonObject answer = browser.describe();
			Map<String, Object> view = WebPage
					.parse(browser.evaluate("JSON.stringify({width: innerWidth, height: innerHeight})"));
			answer.put("width", Long.valueOf(Math.round(WebPage.number(view.get("width")))))
					.put("height", Long.valueOf(Math.round(WebPage.number(view.get("height")))));
			answer.put("browser", new JsonObject().put("mode", "attached").put("endpoint", browser.endpoint())
					.put("target", browser.targetId()));
			List<Map<String, Object>> pages = WebBrowser.pageTargets(endpoint);
			if (pages.size() > 1) {
				answer.put("pages", WebBrowser.describeTargets(pages));
			}
			answer.put("note",
					"eclipse_web_open never loads a url into this page; it starts a page of its own and lets go of this one, which stays open.");
			WebPage.addDialogs(browser, answer);
			return McpToolResult.of(answer.toString());
		} catch (IOException e) {
			return WebPage.failure(e);
		}
	}
}
