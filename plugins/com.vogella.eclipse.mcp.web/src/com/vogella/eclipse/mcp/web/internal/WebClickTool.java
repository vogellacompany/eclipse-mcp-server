package com.vogella.eclipse.mcp.web.internal;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.Deadline;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Clicks an element of the open web page with real mouse events.
 */
public final class WebClickTool implements IMcpTool {

	/** How long the page gets to react to the pointer before it is checked that the element is still under it. */
	private static final long AIM_MILLIS = 50;
	/** How long an element the page keeps drawing anew is followed. */
	private static final long REDRAW_MILLIS = 3000;

	private static final int AIM_ATTEMPTS = 10;

	@Override
	public String getName() {
		return "eclipse_web_click";
	}

	@Override
	public String getDescription() {
		return "CLICKS an element of the open web page, by ref, CSS selector or role and name, then waits to settle; button right opens the page's own context menu, none only hovers. A covered element is refused. Alerts and 'Leave site?' prompts are accepted (unsaved input is discarded); confirms and prompts are dismissed unless acceptDialogs.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				%s,
				    "button":         {"type":"string","enum":["left","right","none"],"default":"left"},
				    "doubleClick":    {"type":"boolean","default":false},
				    "force":          {"type":"boolean","default":false,"description":"Click even if covered (the cover receives it), inert or opening a new tab."},
				    "acceptDialogs":  {"type":"boolean","default":false,"description":"Accept confirms and prompts."},
				    "timeoutSeconds": {"type":"integer","default":10,"minimum":0,"maximum":120,"description":"Wait for the page to settle."}
				  },
				  "additionalProperties": false
				}""".formatted(WebPage.TARGET_PROPERTIES.indent(4).stripTrailing());
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		return WebPage.exclusive(() -> run(arguments));
	}

	private static McpToolResult run(Map<String, Object> arguments) {
		ToolArguments args = ToolArguments.of(arguments);
		String button = args.getString("button", "left");
		if (!List.of("left", "right", "none").contains(button)) {
			return McpToolResult.error("button must be left, right or none, not " + button + ".");
		}
		boolean left = "left".equals(button);
		boolean hover = "none".equals(button);
		if (!left && args.getBoolean("doubleClick", false)) {
			return McpToolResult.error("doubleClick is for the left button only.");
		}
		WebBrowser browser = WebBrowser.current();
		if (browser == null) {
			return McpToolResult.error(WebPage.NO_PAGE);
		}
		try {
			boolean force = args.getBoolean("force", false);
			WebPage.Target target = WebPage.locate(browser, args, force);
			String refusal = refusal(target, left, force);
			if (refusal != null) {
				return WebPage.refused(refusal);
			}
			String before = String.valueOf(browser.evaluate("location.href"));
			browser.acceptConfirmations(args.getBoolean("acceptDialogs", false));
			try {
				browser.beginAction();
				Aim aim = aim(browser, target);
				int redrawn = 0;
				Deadline deadline = Deadline.inMillis(Math.min(REDRAW_MILLIS, CallBudget.leftMillis() / 2));
				// nothing was pressed yet, so an element the page drew anew is looked up again; a ref names the old one
				while (aim.gone() && args.getString("ref") == null && !deadline.passed()) {
					target = WebPage.locate(browser, args, force);
					if (target.error() != null) {
						pause();
						continue;
					}
					redrawn++;
					refusal = refusal(target, left, force);
					if (refusal != null) {
						return WebPage.refused(refusal);
					}
					aim = aim(browser, target);
				}
				if (target.error() != null) {
					return WebPage.refused("The element was removed from the page once the pointer was over it and did not come back, so nothing was pressed. "
							+ target.error());
				}
				if (aim.gone() || aim.problem() != null && !force) {
					return WebPage.refused("The " + target.tag() + " " + aim.problem() + " once the pointer was over it, so "
							+ (hover ? "it is not hovered." : "nothing was pressed."));
				}
				Map<String, Object> pressed = Map.of();
				if (!hover) {
					browser.evaluate(PageScripts.WATCH_PRESS);
					try {
						UserInput.click(browser, aim.x(), aim.y(), button, args.getBoolean("doubleClick", false) ? 2 : 1);
					} catch (IOException e) {
						if (browser.isAlive()) {
							throw e;
						}
						// the click did its work and took the page with it
						return McpToolResult.of(new JsonObject().put("clicked", target.tag()).put("pageGone", e.getMessage()).toString());
					}
					pressed = pressSeen(browser);
				}
				JsonObject answer = WebPage.settleAndDescribe(browser, args, 10, before);
				answer.put(hover ? "hovered" : "clicked", target.tag());
				if (redrawn > 0) {
					answer.put("redrawn", Integer.valueOf(redrawn));
				}
				if (Boolean.FALSE.equals(pressed.get("mousedown"))) {
					answer.put("missed", Boolean.TRUE).put("missedNote",
							"The press arrived at " + pressed.get("other") + " instead of the element.");
				} else if (left && Boolean.TRUE.equals(pressed.get("mousedown")) && !Boolean.TRUE.equals(pressed.get("click"))) {
					answer.put("clickCompleted", Boolean.FALSE).put("clickNote",
							"The element took the press but no click followed on it"
									+ (pressed.get("other") == null ? "" : ", since the release arrived at " + pressed.get("other"))
									+ ". That is normal for one that acts on the press, such as a button that opens a menu; otherwise the page moved or replaced it.");
				}
				if (target.matches() > 1) {
					answer.put("matches", Integer.valueOf(target.matches()));
				}
				return McpToolResult.of(answer.toString());
			} finally {
				browser.acceptConfirmations(false);
			}
		} catch (IOException e) {
			return WebPage.failure(e);
		}
	}

	/** Why the element cannot be clicked, or {@code null}. */
	private static String refusal(WebPage.Target target, boolean left, boolean force) {
		if (target.error() != null) {
			return target.error();
		}
		if (left && target.disabled()) {
			return "The " + target.tag()
					+ " is disabled, so the browser would not deliver a click to it; the page usually enables it once a form is complete.";
		}
		if (left && target.fileInput()) {
			return "The element is a file input or a label for one. A click opens the system's file chooser, which these tools cannot see or answer, so it is refused; choosing files for an upload is not supported.";
		}
		if (left && target.newTab() != null && !force) {
			return "The link opens " + target.newTab()
					+ " in a new tab, which these tools do not follow, and it would push this page into the background. Call eclipse_web_open with that url to go there, or pass force to click anyway.";
		}
		return null;
	}

	/** Where to press, and why it would miss the element, or {@code null}. */
	private record Aim(double x, double y, String problem, boolean gone) {
	}

	private static void pause() throws IOException {
		try {
			Thread.sleep(AIM_MILLIS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted before the element was pressed", e);
		}
	}

	/** Moves the pointer over the element and follows it until it stays, since a page can move it on hover or scroll. */
	private static Aim aim(WebBrowser browser, WebPage.Target target) throws IOException {
		double x = target.x();
		double y = target.y();
		for (int attempt = 0; attempt < AIM_ATTEMPTS; attempt++) {
			UserInput.move(browser, x, y);
			pause();
			Map<String, Object> now = WebPage.parse(browser.evaluate(PageScripts.AIM));
			if (Boolean.TRUE.equals(now.get("gone"))) {
				return new Aim(x, y, "was removed from the page", true);
			}
			double nowX = WebPage.number(now.get("x"));
			double nowY = WebPage.number(now.get("y"));
			if (Math.abs(nowX - x) < 1 && Math.abs(nowY - y) < 1) {
				return new Aim(x, y, Boolean.TRUE.equals(now.get("outside")) ? "was outside the visible part of the page"
						: now.get("coveredBy") instanceof String cover ? "was covered by " + cover : null, false);
			}
			x = nowX;
			y = nowY;
		}
		return new Aim(x, y, "kept moving", false);
	}

	/** Which events arrived at the element; empty when the click took the page away. */
	private static Map<String, Object> pressSeen(WebBrowser browser) {
		try {
			return WebPage.parse(browser.evaluate(PageScripts.PRESS_SEEN));
		} catch (IOException e) {
			return Map.of();
		}
	}
}
