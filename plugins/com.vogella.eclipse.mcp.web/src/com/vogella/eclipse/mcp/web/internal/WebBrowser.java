package com.vogella.eclipse.mcp.web.internal;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.json.Json;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * The one browser page the web tools drive: a Chromium the IDE started, a tab opened in a browser that already
 * listens for DevTools connections, or a page of such a browser or Electron application, such as a VS Code window,
 * that the tools attached to as it is.
 * <p>
 * There is one page per IDE; the tools run one at a time through {@link WebPage#exclusive}, so two clients take turns
 * on it rather than acting on each other's element.
 */
final class WebBrowser {

	/** Network requests that never finish by design, so a page that holds one open can still settle. */
	private static final Set<String> STREAMING_TYPES = Set.of("WebSocket", "EventSource");

	private static final long COMMAND_MILLIS = 15_000;

	/** How long a request holds the settle wait on an attached page, since an application such as VS Code keeps some open for good. */
	private static final long ATTACHED_REQUEST_NANOS = Duration.ofSeconds(2).toNanos();

	/** The most JavaScript dialogs, and downloads, kept for one answer. */
	private static final int MAX_REPORTED = 20;

	private static WebBrowser instance;

	/** Starts Chromium without its sandbox, for containers where it cannot set one up even for a normal user. */
	static final String NO_SANDBOX_PROPERTY = "com.vogella.eclipse.mcp.web.noSandbox";

	/** Survives a navigation and a restart of the browser, because a ref a client still holds must never name another element. */
	private static long nextRef = 1;

	private final Process process;
	private final Path executable;
	private final Path profile;
	private final String endpoint;
	private final String targetId;
	private final boolean headless;
	private final CdpConnection page;
	/** Whether this is a page that was already open, which the tools neither navigate on their own nor close. */
	private boolean attached;
	/** Pixels per CSS pixel this browser was started with; 1 for a connected one, whose own setting is not known. */
	private double scale = 1;

	private final Object state = new Object();
	/** A request in flight: the frame and the loader id of the document that made it, its url and when it started. */
	private record Request(String frame, String loader, String url, long started) {
	}

	/** Requests in flight, by request id. */
	private final Map<String, Request> inflight = new LinkedHashMap<>();
	/** When the last action on the page began, guarded by {@code state}. */
	private long actionStarted = System.nanoTime();
	private final List<JsonObject> dialogs = new ArrayList<>();
	private final List<JsonObject> downloads = new ArrayList<>();
	/** Dialogs answered beyond {@link #MAX_REPORTED} since the last report, guarded by {@code state}. */
	private int droppedDialogs;
	/** Downloads started beyond {@link #MAX_REPORTED} since the last report, guarded by {@code state}. */
	private int droppedDownloads;
	private String mainFrameId;
	private boolean loading;
	private Integer documentStatus;
	private boolean acceptConfirm;

	private Thread shutdownHook;

	private WebBrowser(Process process, Path executable, Path profile, String endpoint, String targetId,
			boolean headless, CdpConnection page) {
		this.process = process;
		this.executable = executable;
		this.profile = profile;
		this.endpoint = endpoint;
		this.targetId = targetId;
		this.headless = headless;
		this.page = page;
	}

	/** The page that is open, or {@code null} when none is or its browser went away. */
	static synchronized WebBrowser current() {
		if (instance != null && !instance.isAlive()) {
			instance.dispose();
			instance = null;
		}
		return instance;
	}

	/**
	 * The open page, or a new one: in a browser this IDE starts, or, with {@code connectUrl}, in a new tab of a browser
	 * already listening there. A different request than the open page was made with closes it first.
	 */
	static synchronized WebBrowser start(String browserPath, Boolean requestedHeadless, String connect)
			throws IOException {
		return start(browserPath, requestedHeadless, connect, null);
	}

	/**
	 * As {@link #start(String, Boolean, String)}, with the device scale factor a browser this IDE starts renders at,
	 * or {@code null} for whatever the open one has. A factor above 1 makes a screencast deliver frames at that many
	 * pixels per CSS pixel, which an emulated factor does not; it cannot change in a running browser, so a different
	 * one replaces the open browser.
	 */
	static synchronized WebBrowser start(String browserPath, Boolean requestedHeadless, String connect, Double scale)
			throws IOException {
		boolean headless = requestedHeadless == null || requestedHeadless.booleanValue();
		String connectUrl = connect != null && connect.endsWith("/") ? connect.substring(0, connect.length() - 1)
				: connect;
		WebBrowser open = current();
		if (open != null) {
			boolean sameKind;
			if (open.attached) {
				// a page that was attached to, such as a VS Code window, is never navigated away by an open; the open
				// gets a page of its own and the attached one is only let go
				sameKind = false;
			} else if (connectUrl != null) {
				// localhost and 127.0.0.1 name the same browser; another spelling must not dispose the one just used
				sameKind = sameEndpoint(connectUrl, open.endpoint);
			} else if (open.process == null) {
				// a tab in the user's browser stays until a call names a browser of this IDE's own; headless does not
				// apply to the user's browser, so passing it, even as the default true, does not close their tab
				sameKind = browserPath == null;
			} else {
				sameKind = (requestedHeadless == null || open.headless == headless)
						&& (scale == null || open.scale == scale.doubleValue())
						&& (browserPath == null || BrowserLocator.locate(browserPath).equals(open.executable));
			}
			if (sameKind) {
				return open;
			}
		}
		// the new page first, so a request that fails leaves the page that worked open
		// a restart for another mode or scale keeps the executable, which may not be one that is found by itself
		String path = browserPath == null && open != null && open.process != null ? open.executable.toString()
				: browserPath;
		WebBrowser started = connectUrl == null ? launch(path, headless, scale == null ? 1 : scale.doubleValue()) : connect(connectUrl);
		if (open != null) {
			open.dispose();
		}
		instance = started;
		return instance;
	}

	/**
	 * Attaches to a page that is already open in the browser or Electron application listening at {@code endpoint},
	 * without opening a tab or loading anything: the one whose id is {@code match}, or whose title or url contains it,
	 * or the only page there is when {@code match} is {@code null}. It replaces the page the tools drove so far.
	 *
	 * @throws IOException when no page, or more than one, fits; the message lists the pages there are
	 */
	static synchronized WebBrowser attach(String endpoint, String match) throws IOException {
		List<Map<String, Object>> candidates = pageTargets(endpoint);
		List<Map<String, Object>> fitting = new ArrayList<>();
		for (Map<String, Object> target : candidates) {
			if (match == null || fits(target, match)) {
				fitting.add(target);
			}
		}
		if (match != null && fitting.size() > 1) {
			// an id or an exact title names one page even where another page's title contains it
			List<Map<String, Object>> exact = fitting.stream().filter(target -> match.equals(target.get("id"))
					|| match.equalsIgnoreCase(String.valueOf(target.get("title")))).toList();
			if (exact.size() == 1) {
				fitting = exact;
			}
		}
		if (fitting.size() != 1) {
			String listed = describeTargets(candidates).toString();
			if (candidates.isEmpty()) {
				throw new IOException("The application at " + endpoint + " has no page to attach to.");
			}
			if (fitting.isEmpty()) {
				throw new IOException("No page at " + endpoint + " has the id " + match
						+ " or a title or url that contains it. The pages there: " + listed);
			}
			throw new IOException((match == null ? "The application at " + endpoint + " has " + fitting.size() + " pages"
					: fitting.size() + " pages at " + endpoint + " fit " + match)
					+ "; pass target with the id or a part of the title of the one to attach to. The pages there: "
					+ listed);
		}
		Map<String, Object> target = fitting.get(0);
		String targetId = String.valueOf(target.get("id"));
		WebBrowser open = current();
		if (open != null && open.attached && targetId.equals(open.targetId) && sameEndpoint(endpoint, open.endpoint)) {
			return open;
		}
		CdpConnection connection = CdpConnection.open(URI.create(String.valueOf(target.get("webSocketDebuggerUrl"))),
				launchBudgetMillis(10_000));
		WebBrowser browser = new WebBrowser(null, null, null, endpoint, targetId, false, connection);
		browser.attached = true;
		try {
			browser.attach();
		} catch (IOException | RuntimeException e) {
			connection.close();
			throw e;
		}
		if (open != null) {
			open.dispose();
		}
		instance = browser;
		return browser;
	}

	/** The pages at {@code endpoint} the tools can drive, in the order the application lists them. */
	@SuppressWarnings("unchecked")
	static List<Map<String, Object>> pageTargets(String endpoint) throws IOException {
		List<Map<String, Object>> pages = new ArrayList<>();
		if (Json.parse(http(endpoint + "/json/list", "GET")) instanceof List<?> targets) {
			for (Object target : targets) {
				// workers have no page, and a DevTools window is the debugger rather than the application
				if (target instanceof Map<?, ?> map && ("page".equals(map.get("type")) || "webview".equals(map.get("type")))
						&& map.get("webSocketDebuggerUrl") != null
						&& !String.valueOf(map.get("url")).startsWith("devtools://")) {
					pages.add((Map<String, Object>) map);
				}
			}
		}
		return pages;
	}

	private static boolean fits(Map<String, Object> target, String match) {
		String wanted = match.toLowerCase(Locale.ROOT);
		return match.equals(target.get("id"))
				|| String.valueOf(target.get("title")).toLowerCase(Locale.ROOT).contains(wanted)
				|| String.valueOf(target.get("url")).toLowerCase(Locale.ROOT).contains(wanted);
	}

	/** The id, type, title and url of each page, for an answer that lists them. */
	static JsonArray describeTargets(List<Map<String, Object>> targets) {
		JsonArray described = new JsonArray();
		for (Map<String, Object> target : targets) {
			described.add(new JsonObject().put("id", target.get("id")).put("type", target.get("type"))
					.put("title", target.get("title")).put("url", target.get("url")));
		}
		return described;
	}

	/** Closes the page and, when this IDE started it, the browser. Answers whether anything was open. */
	static synchronized boolean shutdown() {
		// through current(), which disposes a browser that already died, so that one does not count as closed here
		WebBrowser open = current();
		instance = null;
		if (open == null) {
			return false;
		}
		open.dispose();
		return true;
	}

	private static boolean sameEndpoint(String one, String other) {
		return other != null && canonical(one).equals(canonical(other));
	}

	private static String canonical(String endpoint) {
		return endpoint.toLowerCase(Locale.ROOT).replace("://localhost:", "://127.0.0.1:").replace("://[::1]:", "://127.0.0.1:");
	}

	private static WebBrowser launch(String browserPath, boolean headless, double scale) throws IOException {
		Path executable = BrowserLocator.locate(browserPath);
		Path profile = Files.createTempDirectory("mcp-web-");
		try {
			return launch(executable, profile, headless, scale);
		} catch (IOException | RuntimeException e) {
			// also when the process could not even be started
			deleteQuietly(profile);
			throw e;
		}
	}

	private static WebBrowser launch(Path executable, Path profile, boolean headless, double scale)
			throws IOException {
		List<String> command = new ArrayList<>(List.of(executable.toString(), "--remote-debugging-port=0",
				"--user-data-dir=" + profile, "--no-first-run", "--no-default-browser-check",
				"--disable-background-networking", "--disable-sync", "--disable-features=Translate",
				"--window-size=1280,800"));
		if (scale > 1) {
			command.add("--force-device-scale-factor=" + scale);
		}
		if (headless) {
			command.add("--headless=new");
			command.add("--hide-scrollbars");
		}
		if (isLinux()) {
			command.add("--disable-dev-shm-usage");
			if ("root".equals(System.getProperty("user.name")) || Boolean.getBoolean(NO_SANDBOX_PROPERTY)) {
				// Chromium refuses to start its sandbox as root, which is how containers and CI agents often run
				command.add("--no-sandbox");
			}
		}
		command.add("about:blank");
		Path log = profile.resolve("browser.log");
		Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
		CdpConnection connection = null;
		try {
			String endpoint = "http://127.0.0.1:" + awaitPort(process, profile, log);
			Map<String, Object> target = pageTarget(endpoint, false);
			connection = CdpConnection.open(URI.create(String.valueOf(target.get("webSocketDebuggerUrl"))),
					launchBudgetMillis(10_000));
			WebBrowser browser = new WebBrowser(process, executable, profile, endpoint,
					String.valueOf(target.get("id")), headless, connection);
			browser.scale = scale;
			browser.attach();
			// a fixed wait: at JVM exit the preferences the call budget reads may already be gone
			browser.shutdownHook = new Thread(() -> browser.killProcess(3_000), "mcp-web-browser-shutdown");
			Runtime.getRuntime().addShutdownHook(browser.shutdownHook);
			return browser;
		} catch (IOException | RuntimeException e) {
			if (connection != null) {
				connection.close();
			}
			process.destroyForcibly();
			throw e;
		}
	}

	private static WebBrowser connect(String endpoint) throws IOException {
		Map<String, Object> target = pageTarget(endpoint, true);
		CdpConnection connection = null;
		try {
			connection = CdpConnection.open(URI.create(String.valueOf(target.get("webSocketDebuggerUrl"))),
					launchBudgetMillis(10_000));
			WebBrowser browser = new WebBrowser(null, null, null, endpoint, String.valueOf(target.get("id")), false,
					connection);
			browser.attach();
			return browser;
		} catch (IOException | RuntimeException e) {
			if (connection != null) {
				connection.close();
			}
			try {
				http(endpoint + "/json/close/" + target.get("id"), "GET");
			} catch (IOException closing) {
				e.addSuppressed(closing);
			}
			throw e;
		}
	}

	/** Chromium writes the port it picked into the profile, which is the only race-free way to learn it. */
	private static int awaitPort(Process process, Path profile, Path log) throws IOException {
		Path portFile = profile.resolve("DevToolsActivePort");
		long budget = launchBudgetMillis(20_000);
		boolean limitedByCall = budget < 20_000;
		long deadline = System.nanoTime() + Duration.ofMillis(budget).toNanos();
		while (System.nanoTime() < deadline) {
			if (!process.isAlive()) {
				String output = tail(log);
				// in a container that runs as an ordinary user the sandbox is often what fails
				String hint = isLinux() && !Boolean.getBoolean(NO_SANDBOX_PROPERTY) && output.toLowerCase(Locale.ROOT).contains("sandbox")
						? " The sandbox could not start; in a container, start the IDE with -D" + NO_SANDBOX_PROPERTY + "=true."
						: "";
				throw new IOException("The browser exited with code " + process.exitValue() + " before it was ready." + hint
						+ " Output: " + output);
			}
			if (Files.isRegularFile(portFile)) {
				List<String> lines = Files.readAllLines(portFile, StandardCharsets.UTF_8);
				// the browser writes the port and then its own path; with the path there, the port is complete
				if (lines.size() >= 2 && !lines.get(0).isBlank() && !lines.get(1).isBlank()) {
					try {
						return Integer.parseInt(lines.get(0).trim());
					} catch (NumberFormatException e) {
						// not a port yet; read again
					}
				}
			}
			sleep(50);
		}
		throw new IOException("The browser did not open its DevTools port within " + budget / 1000
				+ (limitedByCall
						? " seconds, which is what was left of this call. A first start on a busy machine can take that long; raise the tool call timeout in Preferences > General > MCP Server if it keeps happening. Output: "
						: " seconds, the limit for starting a browser. Output: ")
				+ tail(log));
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> pageTarget(String endpoint, boolean newTab) throws IOException {
		if (newTab) {
			Object created = Json.parse(http(endpoint + "/json/new?about:blank", "PUT"));
			if (created instanceof Map<?, ?> map && map.get("webSocketDebuggerUrl") != null) {
				return (Map<String, Object>) map;
			}
			throw new IOException("The browser at " + endpoint + " did not open a new tab.");
		}
		long deadline = System.nanoTime() + Duration.ofMillis(launchBudgetMillis(10_000)).toNanos();
		while (true) {
			IOException refused = null;
			try {
				if (Json.parse(http(endpoint + "/json/list", "GET")) instanceof List<?> targets) {
					for (Object target : targets) {
						if (target instanceof Map<?, ?> map && "page".equals(map.get("type"))
								&& map.get("webSocketDebuggerUrl") != null) {
							return (Map<String, Object>) map;
						}
					}
				}
			} catch (IOException e) {
				// a browser that just wrote its port can still refuse the first request
				refused = e;
			}
			if (System.nanoTime() > deadline) {
				if (refused != null) {
					throw refused;
				}
				throw new IOException("The browser at " + endpoint + " has no page to drive.");
			}
			sleep(100);
		}
	}

	/** At most {@code millis}, and never longer than what is left of the tool call, so a slow start answers in time. */
	private static long launchBudgetMillis(long millis) {
		// no floor: once the call has nothing left, a launch step fails at once and the start is undone
		return Math.max(1, Math.min(millis, CallBudget.leftMillis()));
	}

	private static String http(String url, String method) throws IOException {
		HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMillis(launchBudgetMillis(5_000)))
				.method(method, HttpRequest.BodyPublishers.noBody()).build();
		try {
			HttpResponse<String> response = CdpConnection.HTTP.send(request, HttpResponse.BodyHandlers.ofString());
			if (response.statusCode() != 200) {
				throw new IOException(method + " " + url + " answered " + response.statusCode() + ": " + response.body());
			}
			return response.body();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted while asking " + url, e);
		} catch (IOException e) {
			throw new IOException("Cannot reach the browser's DevTools endpoint " + url + ": " + e.getMessage(), e);
		}
	}

	@SuppressWarnings("unchecked")
	private void attach() throws IOException {
		page.addListener(this::onEvent);
		send("Page.enable", null);
		send("Network.enable", null);
		send("Runtime.enable", null);
		if (process != null) {
			try {
				// a download in this IDE's own browser would land in the user's Downloads folder unasked
				send("Page.setDownloadBehavior", new JsonObject().put("behavior", "deny"));
			} catch (IOException e) {
				// a browser without the command keeps its default
			}
		}
		Map<String, Object> tree = send("Page.getFrameTree", null);
		if (tree.get("frameTree") instanceof Map<?, ?> frameTree && frameTree.get("frame") instanceof Map<?, ?> frame) {
			synchronized (state) {
				mainFrameId = String.valueOf(((Map<String, Object>) frame).get("id"));
			}
		}
	}

	private void onEvent(String method, Map<String, Object> params) {
		synchronized (state) {
			try {
				onEventLocked(method, params);
			} finally {
				// also after an odd event that broke the handler, so a settle wait never sleeps through a change
				state.notifyAll();
			}
		}
	}

	private void onEventLocked(String method, Map<String, Object> params) {
		switch (method) {
		case "Page.frameStartedLoading" -> {
			if (isMainFrame(params.get("frameId"))) {
				loading = true;
			}
		}
		case "Page.frameStoppedLoading" -> {
			if (isMainFrame(params.get("frameId"))) {
				loading = false;
			}
		}
		case "Network.requestWillBeSent" -> {
			if (!STREAMING_TYPES.contains(params.get("type"))) {
				String url = params.get("request") instanceof Map<?, ?> request ? String.valueOf(request.get("url")) : "";
				inflight.put(String.valueOf(params.get("requestId")),
						new Request(String.valueOf(params.get("frameId")), String.valueOf(params.get("loaderId")), url,
								System.nanoTime()));
			}
		}
		case "Network.responseReceived" -> {
			if ("Document".equals(params.get("type")) && isMainFrame(params.get("frameId"))
					&& params.get("response") instanceof Map<?, ?> response
					&& response.get("status") instanceof Number status) {
				documentStatus = Integer.valueOf(status.intValue());
			}
		}
		case "Page.frameNavigated" -> {
			// a navigation another one overtook gets neither loadingFinished nor loadingFailed, so a new document
			// drops what the documents before it left in flight
			if (params.get("frame") instanceof Map<?, ?> frame && frame.get("parentId") == null
					&& isMainFrame(frame.get("id")) && frame.get("loaderId") instanceof String loader) {
				inflight.values().removeIf(other -> !other.loader().equals(loader));
			}
		}
		// a frame of another site moves to a process of its own, and this connection never hears of its requests again
		case "Page.frameDetached" -> inflight.values()
				.removeIf(request -> request.frame().equals(String.valueOf(params.get("frameId"))));
		case "Network.loadingFinished", "Network.loadingFailed" ->
			inflight.remove(String.valueOf(params.get("requestId")));
		case "Page.javascriptDialogOpening" -> answerDialog(params);
		case "Page.downloadWillBegin" -> {
			if (downloads.size() >= MAX_REPORTED) {
				droppedDownloads++;
			} else {
				downloads.add(new JsonObject().put("url", params.get("url"))
						.put("file", params.get("suggestedFilename"))
						.put("saved", process != null ? "no, downloads are denied in this IDE's own browser"
								: "by the user's browser, where it saves downloads"));
			}
		}
		default -> {
			// not needed to decide whether the page settled
		}
		}
	}

	private boolean isMainFrame(Object frameId) {
		return mainFrameId == null || mainFrameId.equals(frameId);
	}

	/**
	 * A JavaScript dialog blocks the page until it is answered, so every one is answered at once: alerts and leave-page
	 * prompts are accepted, a confirm or prompt is dismissed unless the call asked to accept it.
	 */
	private void answerDialog(Map<String, Object> params) {
		String type = String.valueOf(params.get("type"));
		boolean accept = !"confirm".equals(type) && !"prompt".equals(type) || acceptConfirm;
		if (dialogs.size() >= MAX_REPORTED) {
			droppedDialogs++;
		} else {
			// a page in a dialog loop is still answered every time, but only the first ones are kept for the report
			dialogs.add(new JsonObject().put("type", type).put("message", params.get("message"))
					.put("answered", accept ? "accepted" : "dismissed"));
		}
		JsonObject answer = new JsonObject().put("accept", Boolean.valueOf(accept));
		if (accept && params.get("defaultPrompt") instanceof String prompt) {
			answer.put("promptText", prompt);
		}
		// answered from another thread, because this one delivers the events the answer waits for
		Thread.ofVirtual().start(() -> {
			try {
				send("Page.handleJavaScriptDialog", answer);
			} catch (IOException e) {
				// the page went away with its dialog
			}
		});
	}

	/** Whether a confirm or prompt raised by the following calls is accepted rather than dismissed. */
	void acceptConfirmations(boolean accept) {
		synchronized (state) {
			acceptConfirm = accept;
		}
	}

	/** The downloads the page started since the last call, which a click answers with. */
	List<JsonObject> takeDownloads() {
		synchronized (state) {
			List<JsonObject> taken = List.copyOf(downloads);
			downloads.clear();
			return taken;
		}
	}

	/** How many downloads beyond {@link #MAX_REPORTED} were started since the last call and not listed. */
	int takeUnlistedDownloads() {
		synchronized (state) {
			int dropped = droppedDownloads;
			droppedDownloads = 0;
			return dropped;
		}
	}

	/** The dialogs answered since the last call, for the answer of the tool that raised them. */
	List<JsonObject> takeDialogs() {
		synchronized (state) {
			List<JsonObject> taken = new ArrayList<>(dialogs);
			if (droppedDialogs > 0) {
				taken.add(new JsonObject().put("more", Integer.valueOf(droppedDialogs)).put("note",
						"The page raised this many more dialogs, all answered the same way; it is probably raising them in a loop."));
			}
			dialogs.clear();
			droppedDialogs = 0;
			return taken;
		}
	}

	/** Sends a command, waiting at most what is left of the tool call, so a wedged page still gets an answer in time. */
	Map<String, Object> send(String method, JsonObject params) throws IOException {
		long timeout = Math.max(1, Math.min(COMMAND_MILLIS, CallBudget.leftMillis()));
		// an application can close its window and keep the connection open, and would then never answer
		ScheduledFuture<?> check = CLOSED_PAGES.scheduleWithFixedDelay(this::endIfClosed, 1, 1, TimeUnit.SECONDS);
		try {
			return page.send(method, params, timeout);
		} finally {
			check.cancel(false);
		}
	}

	private static final ScheduledExecutorService CLOSED_PAGES = Executors.newSingleThreadScheduledExecutor(task -> {
		Thread thread = new Thread(task, "mcp-web-closed-pages");
		thread.setDaemon(true);
		return thread;
	});

	private void endIfClosed() {
		try {
			if (page.isOpen() && Json.parse(http(endpoint + "/json/list", "GET")) instanceof List<?> targets && targets
					.stream().noneMatch(target -> target instanceof Map<?, ?> map && targetId.equals(map.get("id")))) {
				page.failPending("The page was closed.");
			}
		} catch (IOException | IllegalArgumentException e) {
			// a browser too busy to list its pages may still answer the command
		}
	}

	/** What {@link #navigate} answers while the server has not yet sent the response the navigation waits for. */
	static final String NOT_ANSWERED = "not answered";

	/**
	 * Starts loading {@code url} in the page, waiting at most {@code timeoutMillis} for the browser to commit it.
	 *
	 * @return the navigation error Chromium reported, such as {@code net::ERR_NAME_NOT_RESOLVED},
	 *         {@link #NOT_ANSWERED} when the load is still waiting for the server, or {@code null}
	 */
	String navigate(String url, long timeoutMillis) throws IOException {
		synchronized (state) {
			documentStatus = null;
			loading = true;
		}
		Map<String, Object> result;
		try {
			result = page.send("Page.navigate", new JsonObject().put("url", url),
					Math.max(1, Math.min(Math.max(1_000, timeoutMillis), Math.min(COMMAND_MILLIS, CallBudget.leftMillis()))));
		} catch (IOException e) {
			if (e.getCause() instanceof java.util.concurrent.TimeoutException && page.isOpen()) {
				// the load goes on in the browser, so the page stays loading and a later settle or snapshot sees it
				return NOT_ANSWERED;
			}
			synchronized (state) {
				loading = false;
			}
			throw e;
		}
		Object error = result.get("errorText");
		if (error instanceof String text && !text.isBlank()) {
			synchronized (state) {
				loading = false;
			}
			return text;
		}
		if (!(result.get("loaderId") instanceof String)) {
			// a same-document navigation, such as a change of the fragment, starts no load
			synchronized (state) {
				loading = false;
			}
		}
		return null;
	}

	/**
	 * Waits until the main frame finished loading and no request was in flight for {@code quietMillis}, or the time
	 * ran out.
	 *
	 * @return whether the page settled
	 */
	boolean settle(long timeoutMillis, long quietMillis) {
		long deadline = System.nanoTime() + Duration.ofMillis(timeoutMillis).toNanos();
		long quietSince = 0;
		synchronized (state) {
			while (true) {
				if (!isAlive()) {
					// a browser or connection that is gone never finishes loading; the next step reports the page as gone
					return false;
				}
				long now = System.nanoTime();
				if (!loading && inflight.values().stream().noneMatch(request -> holds(request, now))) {
					if (quietSince == 0) {
						quietSince = now;
					}
					if (now - quietSince >= Duration.ofMillis(quietMillis).toNanos()) {
						return true;
					}
				} else {
					quietSince = 0;
				}
				if (now >= deadline) {
					return false;
				}
				try {
					state.wait(25);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return false;
				}
			}
		}
	}

	/** Notes that an action on the page begins, so an attached page does not wait for the requests made before it. */
	void beginAction() {
		synchronized (state) {
			actionStarted = System.nanoTime();
		}
	}

	private boolean holds(Request request, long now) {
		return !attached
				|| request.started() - actionStarted >= 0 && now - request.started() < ATTACHED_REQUEST_NANOS;
	}

	/** Records that the page handed out refs below {@code next}, in case it went past its reserved block. */
	static synchronized void refsUsedBelow(long next) {
		nextRef = Math.max(nextRef, next);
	}

	/**
	 * Sets aside {@code count} ref numbers and answers the first, before a snapshot that may hand out that many runs, so
	 * the numbers stay taken even when the snapshot never answers.
	 */
	static synchronized long reserveRefs(long count) {
		long first = nextRef;
		nextRef += Math.max(0, count) + 1;
		return first;
	}

	int pendingRequests() {
		synchronized (state) {
			return inflight.size();
		}
	}

	/** The addresses of up to {@code max} requests in flight, oldest first, without their query. */
	List<String> pendingUrls(int max) {
		synchronized (state) {
			return inflight.values().stream().limit(max).map(request -> {
				String url = request.url().replaceFirst("[?#].*", "");
				return url.length() > 120 ? url.substring(0, 117) + "..." : url;
			}).toList();
		}
	}

	Integer documentStatus() {
		synchronized (state) {
			return documentStatus;
		}
	}

	/**
	 * Evaluates a JavaScript expression in the page and answers its value, awaiting a promise.
	 * <p>
	 * Not marked as a user gesture: the tools act through real input events, and a page must not gain gesture-gated
	 * powers, such as opening a popup, from a snapshot or a locate.
	 *
	 * @throws IOException when the script threw, with the page's message
	 */
	Object evaluate(String expression) throws IOException {
		Map<String, Object> result = send("Runtime.evaluate", new JsonObject().put("expression", expression)
				.put("returnByValue", Boolean.TRUE).put("awaitPromise", Boolean.TRUE));
		if (result.get("exceptionDetails") instanceof Map<?, ?> details) {
			Object message = details.get("exception") instanceof Map<?, ?> exception ? exception.get("description")
					: details.get("text");
			throw new IOException("The page script failed: " + message);
		}
		return result.get("result") instanceof Map<?, ?> value ? value.get("value") : null;
	}

	/** The page's address and title, which every answer starts with. */
	JsonObject describe() throws IOException {
		JsonObject answer = new JsonObject();
		location(answer);
		return answer;
	}

	/** Puts the page's url and title into {@code answer} and answers the url. */
	String location(JsonObject answer) throws IOException {
		Object location = evaluate("JSON.stringify({url: location.href, title: document.title})");
		if (location instanceof String text && Json.parse(text) instanceof Map<?, ?> map) {
			answer.put("url", map.get("url")).put("title", map.get("title"));
			return String.valueOf(map.get("url"));
		}
		return null;
	}

	double deviceScaleFactor() {
		return scale;
	}

	/** Hands the page's DevTools events, such as screencast frames, to a tool that records them. */
	void addListener(java.util.function.BiConsumer<String, Map<String, Object>> listener) {
		page.addListener(listener);
	}

	void removeListener(java.util.function.BiConsumer<String, Map<String, Object>> listener) {
		page.removeListener(listener);
	}

	boolean launchedHere() {
		return process != null;
	}

	/** Whether the tools attached to a page that was already open, which they leave open when they let it go. */
	boolean isAttached() {
		return attached;
	}

	String targetId() {
		return targetId;
	}

	boolean isHeadless() {
		return headless;
	}

	String endpoint() {
		return endpoint;
	}

	boolean isAlive() {
		return page.isOpen() && (process == null || process.isAlive());
	}

	private void dispose() {
		page.close();
		if (attached) {
			// not this IDE's page: letting go of it closes only the connection
			return;
		}
		if (process == null) {
			try {
				http(endpoint + "/json/close/" + targetId, "GET");
			} catch (IOException e) {
				// the tab or the browser is already gone
			}
			return;
		}
		// each wait within what is left of the call, so closing a hung browser never costs the call its answer
		killProcess(Math.max(100, Math.min(3_000, CallBudget.leftMillis() / 2)));
		if (shutdownHook != null) {
			try {
				Runtime.getRuntime().removeShutdownHook(shutdownHook);
			} catch (IllegalStateException e) {
				// the JVM is already shutting down and runs the hook itself
			}
		}
	}

	private void killProcess(long wait) {
		if (process == null) {
			return;
		}
		process.destroy();
		try {
			if (!process.waitFor(wait, java.util.concurrent.TimeUnit.MILLISECONDS)) {
				process.destroyForcibly();
				process.waitFor(wait, java.util.concurrent.TimeUnit.MILLISECONDS);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		deleteQuietly(profile);
	}

	private static void deleteQuietly(Path directory) {
		if (directory == null || !Files.exists(directory)) {
			return;
		}
		try (Stream<Path> files = Files.walk(directory)) {
			files.sorted(Comparator.reverseOrder()).forEach(path -> {
				try {
					Files.deleteIfExists(path);
				} catch (IOException e) {
					// a file the browser still holds; the temporary directory is cleaned up by the OS
				}
			});
		} catch (IOException | UncheckedIOException e) {
			// as above; a directory the browser removes while this walks it is reported as unchecked
		}
	}

	private static String tail(Path log) {
		try {
			String text = Files.readString(log, StandardCharsets.UTF_8).strip();
			return text.isEmpty() ? "(no output)" : text.substring(Math.max(0, text.length() - 1500));
		} catch (IOException e) {
			return "(no output)";
		}
	}

	private static boolean isLinux() {
		return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
	}

	private static void sleep(long millis) throws IOException {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted while waiting for the browser", e);
		}
	}
}
