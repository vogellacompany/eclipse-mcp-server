package com.vogella.eclipse.mcp.web.internal;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Opens a web page in a browser this IDE drives, starting the browser on first use.
 */
public final class WebOpenTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_web_open";
	}

	@Override
	public String getDescription() {
		return "Loads a URL in the web page this IDE drives and waits until it settles. The first call STARTS A BROWSER (installed Chrome, Chromium or Edge, temporary profile, headless by default); connectUrl instead opens a tab in a running browser, using its profile. A 'Leave site?' prompt is accepted, discarding unsaved input.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "url":            {"type":"string","description":"http, https, file or about URL; 'localhost:3000' works."},
				    "headless":       {"type":"boolean","description":"false shows the window. Changing it restarts the browser."},
				    "browserPath":    {"type":"string","description":"Browser executable to start."},
				    "connectUrl":     {"type":"string","description":"DevTools endpoint of a browser started with --remote-debugging-port, e.g. http://localhost:9222."},
				    "timeoutSeconds": {"type":"integer","default":15,"minimum":0,"maximum":120,"description":"Wait to settle; settled false on timeout."}
				  },
				  "required": ["url"],
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		return WebPage.exclusive(() -> run(arguments));
	}

	private static McpToolResult run(Map<String, Object> arguments) {
		ToolArguments args = ToolArguments.of(arguments);
		String url = normalize(args.getString("url"));
		if (url == null) {
			return McpToolResult.error("url must be an absolute http, https, file or about address, e.g. http://localhost:8080/.");
		}
		Boolean headless = args.has("headless") ? Boolean.valueOf(args.getBoolean("headless", true)) : null;
		try {
			String connect = args.getString("connectUrl");
			String connectUrl = connect == null ? null : endpoint(connect);
			if (connect != null && connectUrl == null) {
				return McpToolResult.error("connectUrl must be the http address of a DevTools endpoint, e.g. http://localhost:9222, not "
						+ connect + ".");
			}
			WebBrowser browser = WebBrowser.start(args.getString("browserPath"), headless, connectUrl);
			long navigationStarted = System.nanoTime();
			String error = browser.navigate(url, WebPage.waitMillis(args, 15));
			if (WebBrowser.NOT_ANSWERED.equals(error)) {
				// no page script here: while a navigation waits for the server, the page answers none
				JsonObject answer = new JsonObject().put("url", url).put("settled", Boolean.FALSE)
						.put("navigationPending", Boolean.TRUE);
				WebPage.addDialogs(browser, answer);
				answer.put("navigationNote",
						"The server has not answered " + url + " yet, so the browser still shows the previous page; a server stopped at a breakpoint looks like this. The page answers no other web tool until the server does, so open it again once the server is back.");
				return McpToolResult.of(answer.toString());
			}
			if (error != null) {
				JsonObject answer = browser.describe();
				answer.put("error", error);
				WebPage.addDialogs(browser, answer);
				return McpToolResult.error("The browser could not load " + url + ": " + error
						+ ". Check that the server is running and the address is right. " + answer);
			}
			// one timeoutSeconds for loading and settling, so a slow server does not get it twice
			int asked = args.getInt("timeoutSeconds", 15, 0, 120);
			int spent = (int) java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - navigationStarted);
			Map<String, Object> rest = new java.util.HashMap<>(arguments);
			rest.put("timeoutSeconds", Integer.valueOf(asked == 0 ? 0 : Math.max(1, asked - spent)));
			JsonObject answer = WebPage.settleAndDescribe(browser, ToolArguments.of(rest), 15, null);
			Integer status = browser.documentStatus();
			if (status != null) {
				answer.put("status", status);
			}
			answer.put("browser", new JsonObject()
					.put("mode", browser.launchedHere() ? "started" : "connected")
					.put("headless", Boolean.valueOf(browser.isHeadless()))
					.put("endpoint", browser.endpoint()));
			return McpToolResult.of(answer.toString());
		} catch (IOException e) {
			return WebPage.failure(e);
		}
	}

	/** A DevTools endpoint as http://host:port, with http:// added to a bare host:port, or null when it is not one. */
	static String endpoint(String connect) {
		String candidate = connect.contains("://") ? connect : "http://" + connect;
		try {
			URI uri = new URI(candidate);
			if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
				return null;
			}
			return "http://" + uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort());
		} catch (URISyntaxException e) {
			return null;
		}
	}

	/** The address as given, with http:// added to a bare host, or null when it is not one the browser should load. */
	static String normalize(String url) {
		if (url == null) {
			return null;
		}
		if (!url.contains("://") && !url.startsWith("about:") && !url.startsWith("file:") && url.matches("[A-Za-z][A-Za-z0-9+.-]*:(?!\\d).*")) {
			// another scheme, such as mailto: or javascript:, rather than a host with a port such as localhost:8080
			return null;
		}
		String candidate = url.contains("://") || url.startsWith("about:") || url.startsWith("file:") ? url : "http://" + url;
		try {
			URI uri = new URI(candidate);
			String scheme = uri.getScheme();
			if (scheme == null) {
				return null;
			}
			return switch (scheme.toLowerCase(java.util.Locale.ROOT)) {
			case "http", "https" -> uri.getHost() == null ? null : candidate;
			case "file", "about" -> candidate;
			default -> null;
			};
		} catch (URISyntaxException e) {
			return null;
		}
	}
}
