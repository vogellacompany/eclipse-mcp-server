package com.vogella.eclipse.mcp.web.internal;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Waits until the open web page shows an element or a text, or no longer does.
 */
public final class WebWaitForTool implements IMcpTool {

	private static final long POLL_MILLIS = 100;

	@Override
	public String getName() {
		return "eclipse_web_wait_for";
	}

	@Override
	public String getDescription() {
		return "Waits until the open web page visibly shows an element, by CSS selector or role and name, or a text, or with gone until it no longer does. With both, an element must show the text. A timeout is a normal answer with met false and what was seen last. Changes nothing.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "selector":       {"type":"string","description":"CSS selector; any visible match counts. With role, the part of the page to search."},
				    "role":           {"type":"string","description":"Role as the snapshot prints it, e.g. button."},
				    "name":           {"type":"string","description":"Whole name as the snapshot prints it, with role."},
				    "text":           {"type":"string","description":"Text contained in the element, or anywhere on the page without one; case matters."},
				    "gone":           {"type":"boolean","default":false,"description":"Wait until nothing matches any more."},
				    "timeoutSeconds": {"type":"integer","default":10,"minimum":0,"maximum":120,"description":"0 checks once."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		return WebPage.exclusive(() -> run(arguments, monitor));
	}

	private static McpToolResult run(Map<String, Object> arguments, IProgressMonitor monitor) throws IOException {
		ToolArguments args = ToolArguments.of(arguments);
		String selector = args.getString("selector");
		String role = args.getString("role");
		String name = args.getString("name");
		String text = args.getString("text");
		if (selector == null && role == null && text == null) {
			return McpToolResult.error("Pass selector, role or text to wait for.");
		}
		if (name != null && role == null) {
			return McpToolResult.error("Pass role together with name, as eclipse_web_snapshot prints them.");
		}
		WebBrowser browser = WebBrowser.current();
		if (browser == null) {
			return McpToolResult.error(WebPage.NO_PAGE);
		}
		boolean gone = args.getBoolean("gone", false);
		String script = PageScripts.observe(selector, role, name, text);
		long budget = WebPage.waitMillis(args, 10);
		long started = System.nanoTime();
		int matches = 0;
		Object seen;
		boolean met = false;
		long waited;
		while (true) {
			try {
				Map<String, Object> found = WebPage.parse(browser.evaluate(script));
				if (found.get("error") instanceof String error) {
					return WebPage.refused(error);
				}
				matches = (int) WebPage.number(found.get("matches"));
				seen = found.get("seen");
				met = gone == (matches == 0);
			} catch (IOException e) {
				if (!browser.isAlive()) {
					throw e;
				}
				// a page that is navigating has no document to ask for a moment
				seen = e.getMessage();
			}
			waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
			if (met || waited >= budget || monitor != null && monitor.isCanceled()) {
				break;
			}
			try {
				Thread.sleep(Math.min(POLL_MILLIS, budget - waited));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
		}
		JsonObject answer = new JsonObject().put("met", Boolean.valueOf(met)).put("waitedMillis", Long.valueOf(waited))
				.put("matches", Integer.valueOf(matches));
		if (!met && seen != null) {
			answer.put("seen", seen);
		}
		long requested = TimeUnit.SECONDS.toMillis(args.getInt("timeoutSeconds", 10, 0, 120));
		if (!met && budget < requested) {
			answer.put("waitNote", "Waited %d of the %d seconds asked for, to answer before the server's tool call timeout; call again to go on waiting."
					.formatted(Long.valueOf(budget / 1000), Long.valueOf(requested / 1000)));
		}
		try {
			browser.location(answer);
		} catch (IOException e) {
			answer.put("pageGone", e.getMessage());
		}
		WebPage.addDialogs(browser, answer);
		return McpToolResult.of(answer.toString());
	}
}
