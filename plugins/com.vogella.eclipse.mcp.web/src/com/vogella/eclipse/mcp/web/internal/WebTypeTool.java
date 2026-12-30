package com.vogella.eclipse.mcp.web.internal;

import java.io.IOException;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.Json;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Types text into a field of the open web page, or picks an option of a select.
 */
public final class WebTypeTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_web_type";
	}

	@Override
	public String getDescription() {
		return "TYPES into an input, textarea or contenteditable of the open web page, or picks a select option by label or value; address by ref, selector or role and name. No per-key events are sent, so check the answered value. Alerts and 'Leave site?' prompts are accepted; confirms and prompts are dismissed unless acceptDialogs.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				%s,
				    "text":           {"type":"string","description":"Text or option to pick."},
				    "force":          {"type":"boolean","default":false,"description":"Type even if another element covers the field."},
				    "clear":          {"type":"boolean","default":true,"description":"Replace the content instead of appending."},
				    "submit":         {"type":"boolean","default":false,"description":"Press Enter afterwards."},
				    "acceptDialogs":  {"type":"boolean","default":false,"description":"Accept confirms and prompts."},
				    "timeoutSeconds": {"type":"integer","default":10,"minimum":0,"maximum":120,"description":"Wait for the page to settle."}
				  },
				  "required": ["text"],
				  "additionalProperties": false
				}""".formatted(WebPage.TARGET_PROPERTIES.indent(4).stripTrailing());
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		return WebPage.exclusive(() -> run(arguments));
	}

	private static McpToolResult run(Map<String, Object> arguments) {
		ToolArguments args = ToolArguments.of(arguments);
		String text = args.getText("text");
		if (text == null) {
			return McpToolResult.error("text is required; pass an empty string with clear true to empty the field.");
		}
		WebBrowser browser = WebBrowser.current();
		if (browser == null) {
			return McpToolResult.error(WebPage.NO_PAGE);
		}
		boolean clear = args.getBoolean("clear", true);
		try {
			WebPage.Target target = WebPage.locate(browser, args, args.getBoolean("force", false));
			if (target.error() != null) {
				return WebPage.refused(target.error());
			}
			String before = String.valueOf(browser.evaluate("location.href"));
			Map<String, Object> focus = WebPage
					.parse(browser.evaluate(PageScripts.call(PageScripts.FOCUS_TARGET, String.valueOf(clear))));
			if (focus.get("error") instanceof String error) {
				return WebPage.refused(error);
			}
			browser.acceptConfirmations(args.getBoolean("acceptDialogs", false));
			try {
				browser.beginAction();
				JsonObject typed = new JsonObject();
				if (Boolean.TRUE.equals(focus.get("select"))) {
					Map<String, Object> chosen = WebPage
							.parse(browser.evaluate(PageScripts.call(PageScripts.CHOOSE_OPTION, Json.write(text))));
					if (chosen.get("error") instanceof String error) {
						return WebPage.refused(error);
					}
					typed.put("chosen", chosen.get("chosen")).put("value", chosen.get("value"));
				} else {
					if (text.isEmpty()) {
						if (clear && Boolean.TRUE.equals(focus.get("hadValue"))) {
							UserInput.press(browser, UserInput.chord("Backspace", false));
						}
					} else {
						UserInput.insertText(browser, text);
					}
					// typing raises input; change follows when a person leaves the field, which a later click or
					// submit may never do for this one, so it is raised here for handlers that validate or save on it
					browser.evaluate(
							"(() => { const el = window.__mcpTarget; if (el && el.isConnected && !el.isContentEditable && el.value !== window.__mcpBefore) el.dispatchEvent(new Event('change', {bubbles: true})); })()");
				}
				// a person picking an option does not press Enter on the select, and on a form whose default button is
				// destructive that Enter could do what nobody asked for
				boolean submitted = args.getBoolean("submit", false) && !Boolean.TRUE.equals(focus.get("select"));
				if (submitted) {
					UserInput.press(browser, UserInput.chord("Enter", false));
				}
				JsonObject answer = WebPage.settleAndDescribe(browser, args, 10, before);
				answer.put("typedInto", target.tag());
				if (target.matches() > 1) {
					answer.put("matches", Integer.valueOf(target.matches()));
				}
				if (typed.isEmpty()) {
					putValue(browser, answer);
				} else {
					answer.put("chosen", typed.remove("chosen")).put("value", typed.remove("value"));
				}
				return McpToolResult.of(answer.toString());
			} finally {
				browser.acceptConfirmations(false);
			}
		} catch (IOException e) {
			return WebPage.failure(e);
		}
	}

	/** The field's value after typing, unless a submit took the page away from it. */
	private static void putValue(WebBrowser browser, JsonObject answer) {
		try {
			Object masked = browser.evaluate(
					"(() => { const el = window.__mcpTarget; if (!el || !el.isConnected) return null; const v = el.isContentEditable ? el.innerText : el.value; return el.type === 'password' ? '*'.repeat(v.length) : v; })()");
			if (masked != null) {
				answer.put("value", masked);
			}
		} catch (IOException e) {
			// the field went away with a navigation, which the answer already reports
		}
	}
}
