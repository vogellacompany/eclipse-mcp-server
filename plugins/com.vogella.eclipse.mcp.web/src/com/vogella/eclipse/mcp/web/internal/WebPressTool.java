package com.vogella.eclipse.mcp.web.internal;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Presses keys and shortcuts at the focus of the open web page and types text there, such as opening the command
 * palette of an attached VS Code window and typing a command into it, which acts on keys rather than on one field.
 */
public final class WebPressTool implements IMcpTool {

	/** How long a shortcut gets to move the focus, such as to the input of a quick pick it opens, before text is typed. */
	private static final long FOCUS_MOVE_MILLIS = 1_000;

	/** The most chords of one call, so a runaway sequence cannot hold the page for the whole call. */
	private static final int MAX_CHORDS = 50;

	/** The focused element, looked up through open shadow roots, for the answer. */
	private static final String FOCUSED = """
			(() => {
			  let el = document.activeElement;
			  while (el && el.shadowRoot && el.shadowRoot.activeElement) el = el.shadowRoot.activeElement;
			  if (!el || el === document.body) return null;
			  const name = el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.getAttribute('title') || '';
			  return el.tagName.toLowerCase() + (el.id ? '#' + el.id : '') + (name ? ' "' + name.slice(0, 80) + '"' : '');
			})()"""; //$NON-NLS-1$

	/**
	 * Resolves once the page changed nothing for 150 ms, or after the given milliseconds, so Enter picks from the list that typing filtered
	 * rather than the one before it, as in VS Code's quick open, which searches files after each key.
	 */
	private static final String DOM_QUIET = """
			new Promise(done => {
			  let timer;
			  const observer = new MutationObserver(() => { clearTimeout(timer); timer = setTimeout(finish, 150); });
			  const finish = () => { observer.disconnect(); clearTimeout(limit); done(true); };
			  const limit = setTimeout(() => { observer.disconnect(); clearTimeout(timer); done(false); }, %d);
			  observer.observe(document, {subtree: true, childList: true, characterData: true, attributes: true});
			  timer = setTimeout(finish, 150);
			})"""; //$NON-NLS-1$

	@Override
	public String getName() {
		return "eclipse_web_press"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "PRESSES keys at the focus of the open web page, then types text there and presses Enter if asked: shortcuts such as Control+Shift+P or Mod+P (Meta on a Mac, Control elsewhere), chords separated by spaces such as 'Control+K Control+O', named keys such as Enter, Escape, ArrowDown, F5. Real key events, so an attached VS Code reacts to its keybindings: keys 'Mod+Shift+P', text 'Toggle Zen Mode', submit true runs a command."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "keys":           {"type":"string","description":"Chords separated by spaces, e.g. 'Mod+Shift+P' or 'Escape' or 'ArrowDown ArrowDown Enter'."},
				    "text":           {"type":"string","description":"Text typed at the focus after the keys, once they moved it."},
				    "submit":         {"type":"boolean","default":false,"description":"Press Enter at the end."},
				    "acceptDialogs":  {"type":"boolean","default":false,"description":"Accept confirms and prompts."},
				    "timeoutSeconds": {"type":"integer","default":5,"minimum":0,"maximum":120,"description":"Wait for the page to settle."}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		return WebPage.exclusive(() -> run(arguments));
	}

	private static McpToolResult run(Map<String, Object> arguments) {
		ToolArguments args = ToolArguments.of(arguments);
		String keys = args.getString("keys"); //$NON-NLS-1$
		String text = args.getText("text"); //$NON-NLS-1$
		boolean submit = args.getBoolean("submit", false); //$NON-NLS-1$
		if ((keys == null || keys.isBlank()) && (text == null || text.isEmpty()) && !submit) {
			return McpToolResult.error("Pass keys, such as 'Mod+Shift+P' or 'Enter', text to type, or submit."); //$NON-NLS-1$
		}
		WebBrowser browser = WebBrowser.current();
		if (browser == null) {
			return McpToolResult.error(WebPage.NO_PAGE);
		}
		try {
			List<UserInput.Chord> chords = new ArrayList<>();
			if (keys != null && !keys.isBlank()) {
				boolean mac = Boolean.TRUE.equals(browser.evaluate("/Mac/.test(navigator.platform)")); //$NON-NLS-1$
				for (String spelled : keys.trim().split("\\s+")) { //$NON-NLS-1$
					try {
						chords.add(UserInput.chord(spelled, mac));
					} catch (IllegalArgumentException e) {
						return McpToolResult.error(e.getMessage());
					}
				}
				if (chords.size() > MAX_CHORDS) {
					return McpToolResult.error("At most " + MAX_CHORDS + " chords in one call, not " + chords.size() + "."); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				}
			}
			String before = String.valueOf(browser.evaluate("location.href")); //$NON-NLS-1$
			browser.acceptConfirmations(args.getBoolean("acceptDialogs", false)); //$NON-NLS-1$
			try {
				boolean typing = text != null && !text.isEmpty();
				Object focusBefore = typing && !chords.isEmpty() ? browser.evaluate(FOCUSED) : null;
				for (UserInput.Chord chord : chords) {
					UserInput.press(browser, chord);
				}
				if (typing) {
					if (!chords.isEmpty()) {
						awaitFocusMove(browser, focusBefore);
					}
					UserInput.insertText(browser, text);
				}
				if (submit) {
					if (typing) {
						long wait = Math.min(2_000, Math.max(0, com.vogella.eclipse.mcp.core.CallBudget.leftMillis() / 4));
						browser.evaluate(DOM_QUIET.formatted(Long.valueOf(wait)));
					}
					UserInput.press(browser, UserInput.chord("Enter", false)); //$NON-NLS-1$
				}
				JsonObject answer = WebPage.settleAndDescribe(browser, args, 5, before);
				if (!chords.isEmpty() || submit) {
					answer.put("pressed", Integer.valueOf(chords.size() + (submit ? 1 : 0))); //$NON-NLS-1$
				}
				try {
					Object focused = browser.evaluate(FOCUSED);
					if (focused != null) {
						answer.put("focused", focused); //$NON-NLS-1$
					}
				} catch (IOException e) {
					// a key that navigated away leaves no focus to report
				}
				return McpToolResult.of(answer.toString());
			} finally {
				browser.acceptConfirmations(false);
			}
		} catch (IOException e) {
			return WebPage.failure(e);
		}
	}

	/** Waits briefly for the keys to move the focus, since a quick pick or dialog a shortcut opens takes it a moment later. */
	private static void awaitFocusMove(WebBrowser browser, Object before) throws IOException {
		long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS
				.toNanos(Math.min(FOCUS_MOVE_MILLIS, Math.max(0, com.vogella.eclipse.mcp.core.CallBudget.leftMillis() / 4)));
		while (System.nanoTime() < deadline) {
			if (!java.util.Objects.equals(before, browser.evaluate(FOCUSED))) {
				return;
			}
			try {
				Thread.sleep(25);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			}
		}
	}
}
