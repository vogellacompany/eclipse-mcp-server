package com.vogella.eclipse.mcp.web.internal;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.Json;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * What the web tools share: finding the open page, addressing an element, waiting for the page to settle and the
 * common part of every answer.
 */
final class WebPage {

	/** How long nothing may be loading before the page counts as settled. */
	static final long QUIET_MILLIS = 500;

	/** The longest wait for animations, so a page whose styles never stop changing does not hold every action. */
	private static final long ANIMATION_MILLIS = 3_000;

	static final String NO_PAGE = "No web page is open. Call eclipse_web_open with a url first."; //$NON-NLS-1$

	/** The schema members for addressing one element, shared by every tool that acts on one. */
	static final String TARGET_PROPERTIES = """
			"ref":      {"type":"string","description":"The element's ref from the last eclipse_web_snapshot, e.g. 'e12'. Preferred: it names exactly what the snapshot showed."},
			"selector": {"type":"string","description":"A CSS selector instead of ref, e.g. '#login' or 'form button[type=submit]'. The first match is used, and 'matches' in the answer says how many there were when more than one matched."}"""; //$NON-NLS-1$

	private static final ReentrantLock CALLS = new ReentrantLock();

	private static final int ANSWER_SECONDS = 2;

	private WebPage() {
	}

	/** The location of an element, or the error to answer with. */
	record Target(double x, double y, double width, double height, double scrollX, double scrollY, String tag,
			int matches, boolean disabled, boolean fileInput, String newTab, String error) {
	}

	/** Parses the JSON a page script answered with. */
	@SuppressWarnings("unchecked")
	static Map<String, Object> parse(Object scriptResult) throws IOException {
		if (scriptResult instanceof String text && Json.parse(text) instanceof Map<?, ?> map) {
			return (Map<String, Object>) map;
		}
		throw new IOException("The page script answered " + scriptResult + " instead of JSON."); //$NON-NLS-1$ //$NON-NLS-2$
	}

	/**
	 * Locates the element named by {@code ref} or {@code selector} and scrolls it into view. Refuses an element that is
	 * covered by another one, which a click would hit instead, unless {@code force} is set.
	 */
	static Target locate(WebBrowser browser, ToolArguments args, boolean force) throws IOException {
		String ref = args.getString("ref"); //$NON-NLS-1$
		String selector = args.getString("selector"); //$NON-NLS-1$
		if (ref == null && selector == null) {
			return failed("Pass ref, from eclipse_web_snapshot, or a CSS selector."); //$NON-NLS-1$
		}
		Map<String, Object> found = parse(browser.evaluate(PageScripts.locate(ref, ref == null ? selector : null)));
		if (found.get("error") instanceof String error) { //$NON-NLS-1$
			return failed(error);
		}
		double width = number(found.get("width")); //$NON-NLS-1$
		double height = number(found.get("height")); //$NON-NLS-1$
		String tag = String.valueOf(found.get("tag")); //$NON-NLS-1$
		if (width == 0 && height == 0) {
			return failed("The " + tag + " has no size on the page, so it cannot be clicked or seen; it may be collapsed or off screen."); //$NON-NLS-1$ //$NON-NLS-2$
		}
		if (!force && Boolean.TRUE.equals(found.get("inert"))) { //$NON-NLS-1$
			return failed("The " + tag + " is inside an inert part of the page, which takes no clicks or typing, usually because a modal dialog is open. Deal with the dialog first."); //$NON-NLS-1$ //$NON-NLS-2$
		}
		if (!force && found.get("coveredBy") instanceof String covered) { //$NON-NLS-1$
			return failed("The " + tag + " is covered by " + covered //$NON-NLS-1$ //$NON-NLS-2$
					+ ", which would receive a click instead and keeps a user from reaching it, often a dialog, banner or overlay. Deal with that first, or pass force: a click then goes to that point, where the covering element gets it, and typing goes into the field anyway."); //$NON-NLS-1$
		}
		return new Target(number(found.get("x")), number(found.get("y")), width, height, number(found.get("scrollX")), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				number(found.get("scrollY")), tag, (int) number(found.get("matches")), //$NON-NLS-1$ //$NON-NLS-2$
				Boolean.TRUE.equals(found.get("disabled")), Boolean.TRUE.equals(found.get("fileInput")), //$NON-NLS-1$ //$NON-NLS-2$
				found.get("newTab") instanceof String url ? url : null, null); //$NON-NLS-1$
	}

	/** The box of an element in document coordinates, in CSS pixels, or the error to answer with. */
	record Bounds(double left, double top, double width, double height, String tag, int matches, String error) {
	}

	/** Where the element named by {@code ref} or {@code selector} is, without scrolling to it. */
	static Bounds boundsOf(WebBrowser browser, String ref, String selector) throws IOException {
		if (ref == null && selector == null) {
			return new Bounds(0, 0, 0, 0, null, 0, "Pass ref, from eclipse_web_snapshot, or a CSS selector."); //$NON-NLS-1$
		}
		Map<String, Object> found = parse(browser.evaluate(PageScripts.bounds(ref, ref == null ? selector : null)));
		if (found.get("error") instanceof String error) { //$NON-NLS-1$
			return new Bounds(0, 0, 0, 0, null, 0, error);
		}
		return new Bounds(number(found.get("left")), number(found.get("top")), number(found.get("width")), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				number(found.get("height")), String.valueOf(found.get("tag")), (int) number(found.get("matches")), null); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
	}

	private static Target failed(String error) {
		return new Target(0, 0, 0, 0, 0, 0, null, 0, false, false, null, error);
	}

	static double number(Object value) {
		return value instanceof Number number ? number.doubleValue() : 0;
	}

	/** The seconds {@code timeoutSeconds} asks for, or {@code defaultSeconds}. */
	private static int requestedSeconds(ToolArguments args, int defaultSeconds) {
		return args.getInt("timeoutSeconds", defaultSeconds, 0, 120); //$NON-NLS-1$
	}

	/**
	 * {@code requested} seconds capped by what is left of the call, less a couple of seconds for reading the page
	 * afterwards, or the answer is what times out.
	 */
	private static int boundedSeconds(int requested) {
		return Math.max(0, Math.min(requested, (int) (CallBudget.leftMillis() / 1000) - ANSWER_SECONDS));
	}

	/** The wait {@code timeoutSeconds} asks for, capped like the settle wait by what is left of the call. */
	static long waitMillis(ToolArguments args, int defaultSeconds) {
		return TimeUnit.SECONDS.toMillis(boundedSeconds(requestedSeconds(args, defaultSeconds)));
	}

	/**
	 * Waits for the page to settle, for {@code timeoutSeconds} or {@code defaultSeconds} capped by what is left of the
	 * call, and answers the page's address and title, whether it settled and the dialogs it raised, which every acting
	 * tool reports; with {@code urlBefore}, also whether the address changed.
	 */
	static JsonObject settleAndDescribe(WebBrowser browser, ToolArguments args, int defaultSeconds, String urlBefore)
			throws IOException {
		int requested = requestedSeconds(args, defaultSeconds);
		int bounded = boundedSeconds(requested);
		JsonObject answer = new JsonObject();
		long budget = TimeUnit.SECONDS.toMillis(bounded);
		long started = System.nanoTime();
		boolean settled = browser.settle(budget, QUIET_MILLIS);
		long left = budget - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
		boolean animating = false;
		if (settled && left > 0) {
			try {
				// a panel that fades in after a click is captured half transparent otherwise
				animating = Boolean.FALSE
						.equals(browser.evaluate(PageScripts.FINISH_ANIMATIONS.formatted(Long.valueOf(Math.min(left, ANIMATION_MILLIS)))));
			} catch (IOException e) {
				// a page that navigated away meanwhile has no animations of its own left to wait for
			}
			if (animating) {
				settled = false;
				answer.put("animating", Boolean.TRUE); //$NON-NLS-1$
			}
		}
		String url;
		try {
			url = browser.location(answer);
		} catch (IOException e) {
			// the action happened; a page that went away with it only costs the answer its url and title
			url = null;
			answer.put("pageGone", e.getMessage()); //$NON-NLS-1$
		}
		if (urlBefore != null && url != null) {
			answer.put("navigated", Boolean.valueOf(!urlBefore.equals(url))); //$NON-NLS-1$
		}
		answer.put("settled", Boolean.valueOf(settled)); //$NON-NLS-1$
		if (!settled) {
			// one note, the one that says why this wait ended unsettled
			String note;
			if (requested == 0) {
				note = "No wait was asked for, so whether the action started a load is not known yet; take a snapshot to see where the page is."; //$NON-NLS-1$
			} else if (bounded == 0) {
				note = "No time was left to wait for the page to settle, so whether the action started a load is not known yet; take a snapshot to see where the page is."; //$NON-NLS-1$
			} else if (animating) {
				note = "The page loaded, but an animation or transition was still running when the wait ended, so a screenshot may catch it halfway."; //$NON-NLS-1$
			} else if (!browser.isAlive()) {
				note = "The browser connection closed while waiting, so the page is gone; open a page again."; //$NON-NLS-1$
			} else {
				answer.put("pendingRequests", Integer.valueOf(browser.pendingRequests())); //$NON-NLS-1$
				note = "The page was still loading or had requests in flight when the wait ended. A page that polls never settles; take a snapshot to see where it is."; //$NON-NLS-1$
			}
			answer.put("settleNote", note); //$NON-NLS-1$
			// a wait cut short by the call timeout, unless it never started, which the note already says
			if (bounded > 0 && bounded < requested) {
				answer.put("waitNote", "Waited %d of the %d seconds asked for, because the server aborts any call that outlasts its %d second tool call timeout, set in Preferences > General > MCP Server." //$NON-NLS-1$ //$NON-NLS-2$
						.formatted(Integer.valueOf(bounded), Integer.valueOf(requested),
								Integer.valueOf(CallBudget.callTimeoutSeconds())));
			}
		}
		addDialogs(browser, answer);
		return answer;
	}

	static void addDialogs(WebBrowser browser, JsonObject answer) {
		List<JsonObject> dialogs = browser.takeDialogs();
		if (!dialogs.isEmpty()) {
			JsonArray list = new JsonArray();
			dialogs.forEach(list::add);
			answer.put("dialogs", list); //$NON-NLS-1$
		}
		List<JsonObject> downloads = browser.takeDownloads();
		int unlisted = browser.takeUnlistedDownloads();
		if (!downloads.isEmpty()) {
			JsonArray list = new JsonArray();
			downloads.forEach(list::add);
			answer.put("downloads", list); //$NON-NLS-1$
			if (unlisted > 0) {
				answer.put("downloadsTotal", Integer.valueOf(downloads.size() + unlisted)).put("downloadsTruncated", Boolean.TRUE); //$NON-NLS-1$ //$NON-NLS-2$
			}
		}
	}

	/**
	 * Runs one web tool call while no other one runs, because a call locates its element and acts on it in separate
	 * steps and the page, its refs and its dialog policy are shared by every client.
	 */
	static McpToolResult exclusive(Callable<McpToolResult> call) {
		try {
			if (!CALLS.tryLock(Math.max(1, CallBudget.leftMillis()), TimeUnit.MILLISECONDS)) {
				return McpToolResult.error(
						"Another web tool call is still running on the page; call again once it answered."); //$NON-NLS-1$
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return McpToolResult.error("Interrupted while waiting for another web tool call."); //$NON-NLS-1$
		}
		try {
			return call.call();
		} catch (IOException e) {
			return failure(e);
		} catch (Exception e) {
			return refused(e.getClass().getSimpleName() + ": " + e.getMessage()); //$NON-NLS-1$
		} finally {
			CALLS.unlock();
		}
	}

	static McpToolResult failure(IOException e) {
		return refused(e.getMessage());
	}

	/** An error answer that also reports the dialogs and downloads the page raised meanwhile, so none is left for a later call. */
	static McpToolResult refused(String message) {
		WebBrowser browser = WebBrowser.current();
		JsonObject events = new JsonObject();
		if (browser != null) {
			addDialogs(browser, events);
		}
		return McpToolResult.error(events.isEmpty() ? message : message + " " + events); //$NON-NLS-1$
	}
}
