package com.vogella.eclipse.mcp.server;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.eclipse.core.runtime.ILog;
import org.eclipse.jetty.ee11.servlet.FilterHolder;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.osgi.framework.Bundle;
import org.osgi.framework.FrameworkUtil;

import com.vogella.eclipse.mcp.core.ClientSessions;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpLog;
import com.vogella.eclipse.mcp.core.McpServerDescription;
import com.vogella.eclipse.mcp.core.McpSkill;
import com.vogella.eclipse.mcp.core.McpToolRegistry;
import com.vogella.eclipse.mcp.core.TracePages;
import com.vogella.eclipse.mcp.server.internal.ActiveSessions;
import com.vogella.eclipse.mcp.server.internal.BearerTokenFilter;
import com.vogella.eclipse.mcp.server.internal.BindAddress;
import com.vogella.eclipse.mcp.server.internal.BoundedCallExecutor;
import com.vogella.eclipse.mcp.server.internal.JsonRpcErrorFilter;
import com.vogella.eclipse.mcp.server.internal.BundleJsonSchemaValidator;
import com.vogella.eclipse.mcp.server.internal.EndpointFile;
import com.vogella.eclipse.mcp.server.internal.LastPortFile;
import com.vogella.eclipse.mcp.server.internal.McpToolAdapter;
import com.vogella.eclipse.mcp.server.internal.PendingRequestManager;
import com.vogella.eclipse.mcp.server.internal.CompactTools;
import com.vogella.eclipse.mcp.server.internal.ProtocolRouter;
import com.vogella.eclipse.mcp.server.internal.ReadyGate;
import com.vogella.eclipse.mcp.server.internal.SessionSkillResources;
import com.vogella.eclipse.mcp.server.internal.SkillCatalog;
import com.vogella.eclipse.mcp.server.internal.SkillsFeature;
import com.vogella.eclipse.mcp.server.internal.StatelessTools;
import com.vogella.eclipse.mcp.server.internal.TasksFeature;
import com.vogella.eclipse.mcp.server.internal.ToolReferences;
import com.vogella.eclipse.mcp.server.internal.ToolSelection;
import com.vogella.eclipse.mcp.server.internal.TracePageStore;
import com.vogella.eclipse.mcp.server.internal.TraceServlet;
import com.vogella.eclipse.mcp.server.internal.TokenStore;
import com.vogella.eclipse.mcp.server.internal.ViewRouter;
import com.vogella.eclipse.mcp.server.internal.ViewSelection;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.server.feature.ResourcesFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;

import jakarta.servlet.DispatcherType;

/**
 * The embedded MCP server: an HTTP endpoint, on the loopback interface unless configured otherwise, that exposes every
 * tool of the {@link McpToolRegistry} over Streamable HTTP, to stateless clients of protocol
 * revision 2026-07-28 and to session-based clients of the earlier revisions alike.
 */
public final class McpServerService {

	/** What the server tells a client about the IDE, unless a product replaces it. */
	private static final String DEFAULT_INSTRUCTIONS = "A running Eclipse IDE: Java model, problems, builds, tests, debugger, Error Log, preferences, files and the live SWT workbench. " //$NON-NLS-1$
			+ "A tool that changes something says so in capitals in its description. " //$NON-NLS-1$
			+ "For UI tests, eclipse_list_ui_targets and eclipse_get_widget_tree find widgets; eclipse_press_widget, eclipse_set_widget_text, eclipse_click, eclipse_press_key and eclipse_type_text drive them; use eclipse_wait_for rather than pauses, and eclipse_screenshot to capture. " //$NON-NLS-1$
			+ "eclipse_mark_log then eclipse_get_log_entries shows what an action logged. " //$NON-NLS-1$
			+ "Builds, test runs and provisioning return a handle to poll. " //$NON-NLS-1$
			+ "With several clients connected, pass ids explicitly."; //$NON-NLS-1$

	private static final String ENDPOINT_PATH = "/mcp"; //$NON-NLS-1$

	private static final String TRACE_PATH = "/trace"; //$NON-NLS-1$

	/** The stateless protocol revisions served next to the session-based ones the SDK's legacy server negotiates. */
	private static final List<String> STATELESS_VERSIONS = List.of(io.modelcontextprotocol.modern.McpSchema.LATEST_PROTOCOL_VERSION);

	/** The system property that enables best-effort reuse of an OS-assigned port. */
	public static final String EPHEMERAL_PORT_PROPERTY = "com.vogella.eclipse.mcp.server.ephemeralPort"; //$NON-NLS-1$

	/**
	 * The system property that sets after how many milliseconds a tool call from a client that
	 * declares the Tasks extension is answered with a task instead of its result.
	 */
	public static final String TASK_AFTER_PROPERTY = "com.vogella.eclipse.mcp.server.taskAfterMillis"; //$NON-NLS-1$

	private static final long DEFAULT_TASK_AFTER_MILLIS = 5_000;

	/** How long a request waits for the tools to load, kept below the 30 seconds Claude Code gives a connection. */
	private static final long READY_WAIT_MILLIS = 25_000;

	private static final int PORT_SEARCH_RANGE = 20;

	/**
	 * How long a start waits for its port to come free. A runtime IDE launched right after
	 * another one was killed can find the old process still closing its socket.
	 */
	private static final long PORT_WAIT_MILLIS = 10_000;

	private static final McpServerService INSTANCE = new McpServerService();

	private Server jetty;

	private McpJsonMapper jsonMapper;

	private View defaultView;

	private int toolCount;

	/** The views built so far, the default one first; guarded by itself. */
	private final Map<ViewSelection, View> views = new ConcurrentHashMap<>();

	private ViewSelection defaultSelection = new ViewSelection(0, Set.of(), Set.of());

	private ReadyGate readyGate;

	private BoundedCallExecutor toolExecutor;

	private McpEndpoint endpoint;

	private int runningPort = -1;

	private boolean portEphemeral;

	private BindAddress bindAddress = new BindAddress(McpPreferences.DEFAULT_BIND_ADDRESS);

	private Set<String> toolSets = Set.of();

	private Set<String> excludedTools = Set.of();

	private String lastError;
	private boolean lastErrorIsPort;

	private McpServerService() {
	}

	public static McpServerService getInstance() {
		return INSTANCE;
	}

	public synchronized boolean isRunning() {
		return jetty != null && jetty.isRunning();
	}

	/** The port the server is listening on, or {@code -1} while it is stopped. */
	public synchronized int getPort() {
		return runningPort;
	}

	/** The address the server listens on, or was last asked to. */
	public synchronized String getBindAddress() {
		return bindAddress.address();
	}

	/** Whether this IDE was started to take its port from the operating system, so the preference is not used. */
	public static boolean isEphemeralPortRequested() {
		return Boolean.getBoolean(EPHEMERAL_PORT_PROPERTY);
	}

	/** Whether the running server took a port from the operating system instead of the preference. */
	public synchronized boolean isPortEphemeral() {
		return portEphemeral;
	}

	/** How many tool calls the running server runs at once, or 0 when it is stopped. */
	public synchronized int getMaxConcurrentCalls() {
		return toolExecutor == null ? 0 : toolExecutor.limit();
	}

	/** The registered tools the enabled tool sets publish. */
	private static List<IMcpTool> publishedTools(Set<String> enabled, Set<String> excluded) {
		McpToolRegistry registry = McpToolRegistry.getInstance();
		if (!enabled.isEmpty()) {
			var unknown = new TreeSet<>(enabled);
			unknown.removeAll(McpToolRegistry.declaredToolSets());
			unknown.remove(McpPreferences.CORE_TOOL_SET);
			if (!unknown.isEmpty()) {
				ILog.get().warn("Unknown MCP tool set(s) %s, the installed ones are %s".formatted(unknown, //$NON-NLS-1$
						McpToolRegistry.declaredToolSets()));
			}
		}
		var unknownExclusions = new TreeSet<>(excluded);
		registry.getTools().forEach(tool -> unknownExclusions.remove(McpPreferences.normalize(tool.getName())));
		if (!unknownExclusions.isEmpty()) {
			ILog.get().warn("Unknown MCP tool(s) to exclude: %s".formatted(unknownExclusions)); //$NON-NLS-1$
		}
		// sorted, so that both generations list the tools in the same, stable order
		return registry.getTools().stream().filter(tool -> !excluded.contains(McpPreferences.normalize(tool.getName())))
				.filter(tool -> ToolSelection.publishes(enabled, registry.getToolSets(tool.getName())))
				.sorted(Comparator.comparing(IMcpTool::getName)).toList();
	}

	/**
	 * The instructions without what names a tool the selection hides, plus the tools they or the
	 * published descriptions name that this installation does not have.
	 */
	private static String adjust(String instructions, List<IMcpTool> published, Set<String> enabled,
			Set<String> excluded) {
		List<String> installed = McpToolRegistry.getInstance().getTools().stream().map(IMcpTool::getName).toList();
		var hidden = new HashSet<>(installed);
		published.forEach(tool -> hidden.remove(tool.getName()));
		String text = ToolSelection.withoutSentencesNaming(instructions, hidden);
		var left = installed.stream().filter(name -> excluded.contains(McpPreferences.normalize(name))).sorted().toList();
		if (!left.isEmpty()) {
			text += " The tools %s are excluded in this server's settings, so tools/list is what exists.".formatted(String.join(", ", left)); //$NON-NLS-1$
		}
		McpToolRegistry registry = McpToolRegistry.getInstance();
		boolean setsHideTools = !enabled.isEmpty() && registry.getTools().stream()
				.anyMatch(tool -> !ToolSelection.publishes(enabled, registry.getToolSets(tool.getName())));
		if (setsHideTools) {
			String sets = enabled.stream().filter(set -> !McpPreferences.CORE_TOOL_SET.equals(set))
					.collect(Collectors.joining(", ")); //$NON-NLS-1$
			text += sets.isEmpty() ? " This server publishes only the tools in no tool set, so tools/list is what exists." //$NON-NLS-1$
					: " This server is restricted to the tool sets %s, so tools/list is what exists.".formatted(sets); //$NON-NLS-1$
		}
		List<String> texts = new ArrayList<>(List.of(text));
		published.forEach(tool -> {
			texts.add(tool.getDescription());
			texts.add(tool.getInputSchema());
		});
		var missing = ToolReferences.missing(installed, texts);
		return missing.isEmpty() ? text
				: text + " This installation has only some of the bundles, so tools/list is what exists, and these tools named in the text are not installed: " //$NON-NLS-1$
						+ String.join(", ", missing) + "."; //$NON-NLS-1$ //$NON-NLS-2$
	}

	/** The tool list a URL without a query gets. */
	public synchronized ViewSelection getDefaultSelection() {
		return defaultSelection;
	}

	/** The endpoint clients have to talk to, or {@code null} while the server is stopped. */
	public synchronized McpEndpoint getEndpoint() {
		return endpoint;
	}

	/** The discovery file holding the URL and the token, whether or not the server is running. */
	public static Path getEndpointFile() {
		return EndpointFile.location();
	}

	/** The persisted bearer token, available whether or not the server is running. */
	public static String getToken() {
		return TokenStore.get();
	}

	/**
	 * The message of the last failed {@link #start()}, or {@code null} when the server
	 * started or was never asked to. Typically a port that is already in use.
	 */
	public synchronized String getLastError() {
		return lastError;
	}

	/** Whether {@link #getLastError()} is a failure to bind the port, as opposed to a later startup failure. */
	public synchronized boolean isLastErrorPortFailure() {
		return lastError != null && lastErrorIsPort;
	}

	/**
	 * The first port after {@code taken} that can be bound on the configured address, or
	 * {@code -1} when none of the next {@value #PORT_SEARCH_RANGE} is free. Only a
	 * suggestion for the user; the server never moves to it on its own.
	 */
	public static int findFreePort(int taken) {
		String address = McpPreferences.getBindAddress();
		for (int port = taken + 1; port <= Math.min(taken + PORT_SEARCH_RANGE, 65535); port++) {
			try (ServerSocket probe = new ServerSocket()) {
				probe.setReuseAddress(false);
				probe.bind(new InetSocketAddress(address, port));
				return port;
			} catch (IOException e) {
				// taken as well, try the next one
			}
		}
		return -1;
	}

	/** Waits until the port can be bound, and answers whether it could within {@value #PORT_WAIT_MILLIS} ms. */
	private static boolean awaitPort(String address, int port) {
		long deadline = System.nanoTime() + PORT_WAIT_MILLIS * 1_000_000;
		while (true) {
			// the same reuse setting as the connector, so a socket in TIME_WAIT does not count as taken
			try (ServerSocket probe = new ServerSocket()) {
				probe.setReuseAddress(true);
				probe.bind(new InetSocketAddress(address, port));
				return true;
			} catch (IOException e) {
				if (System.nanoTime() > deadline) {
					return false;
				}
			}
			try {
				Thread.sleep(500);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			}
		}
	}

	private static boolean isBindFailure(Throwable failure) {
		for (Throwable t = failure; t != null; t = t.getCause()) {
			if (t instanceof java.net.BindException) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Replaces the bearer token and restarts the server when it is running, so that the
	 * new token takes effect. Every configured client has to be updated afterwards; in
	 * ephemeral mode it may also need the endpoint URL if the port changes.
	 */
	public synchronized void regenerateToken() throws McpServerException {
		TokenStore.regenerate();
		if (isRunning()) {
			stop();
			start();
		}
	}

	/**
	 * Starts the server on the configured port, or with {@link #EPHEMERAL_PORT_PROPERTY} on its last
	 * port when available and otherwise one the system picks. Does nothing when it is already running.
	 * Never call this on the UI thread, starting Jetty takes a moment.
	 */
	public synchronized void start() throws McpServerException {
		if (isRunning()) {
			return;
		}
		quietLibraries();
		boolean ephemeralPort = isEphemeralPortRequested();
		int port = ephemeralPort ? 0 : McpPreferences.getPort();
		bindAddress = new BindAddress(McpPreferences.getBindAddress());
		String host = bindAddress.address();
		if (!bindAddress.isLocal()) {
			// a port conflict would be blamed otherwise, and the page would suggest another port
			lastErrorIsPort = false;
			lastError = "The listen address %s is not an address of this machine. Change it %s." //$NON-NLS-1$
					.formatted(host, System.getProperty(McpPreferences.BIND_ADDRESS_PROPERTY, "").isBlank() //$NON-NLS-1$
							? "on the MCP preference page" //$NON-NLS-1$
							: "in -D" + McpPreferences.BIND_ADDRESS_PROPERTY); //$NON-NLS-1$
			EndpointFile.markFailed(lastError);
			throw new McpServerException(lastError);
		}
		String token = TokenStore.get();
		McpJsonMapper jsonMapper = new JacksonMcpJsonMapperSupplier().get();
		// bounded, since a call that outlives its timeout keeps its thread; past the bound a call is refused as busy
		toolExecutor = new BoundedCallExecutor(McpPreferences.getMaxConcurrentCalls());

		this.jsonMapper = jsonMapper;
		readyGate = new ReadyGate(READY_WAIT_MILLIS);

		if (!ephemeralPort && !awaitPort(host, port)) {
			ILog.get().warn("Port %d on %s is still taken after %d seconds, trying to listen on it anyway" //$NON-NLS-1$
					.formatted(Integer.valueOf(port), host, Long.valueOf(PORT_WAIT_MILLIS / 1000)));
		}
		try {
			if (ephemeralPort) {
				int savedPort = LastPortFile.read();
				if (savedPort == McpPreferences.getPort()) {
					savedPort = -1;
				}

				if (savedPort > 0) {
					try {
						jetty = startEphemeralJetty(savedPort, token);
					} catch (Exception e) {
						if (!isBindFailure(e)) {
							throw e;
						}
						ILog.get().warn("Saved port %d is unavailable; retrying with an OS-assigned port" //$NON-NLS-1$
								.formatted(Integer.valueOf(savedPort)), e);
						try {
							jetty = startEphemeralJetty(0, token);
						} catch (Exception fallbackFailure) {
							fallbackFailure.addSuppressed(e);
							throw fallbackFailure;
						}
					}
				} else {
					jetty = startEphemeralJetty(0, token);
				}
			} else {
				jetty = createJetty(port, token);
				jetty.start();
			}
		} catch (Exception e) {
			stopQuietly();
			// no other port would help when the system picks it, so the page offers none
			lastErrorIsPort = !ephemeralPort && isBindFailure(e);
			String address = ephemeralPort ? host + " (ephemeral port)" : host + ":" + port; //$NON-NLS-1$ //$NON-NLS-2$
			lastError = "Could not listen on %s. %s".formatted(address, //$NON-NLS-1$
					e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
			EndpointFile.markFailed(lastError);
			throw new McpServerException("Could not start the MCP server on %s".formatted(address), e); //$NON-NLS-1$
		}
		int listeningPort = ephemeralPort ? ((ServerConnector) jetty.getConnectors()[0]).getLocalPort() : port;

		// loading the tools takes seconds on a fresh start, and the socket is already bound by now so
		// that a client reconnecting after a restart waits in the ready gate instead of being refused
		try {
			toolSets = Collections.unmodifiableSortedSet(McpPreferences.getToolSets());
			excludedTools = Collections.unmodifiableSortedSet(McpPreferences.getExcludedTools());
			defaultSelection = new ViewSelection(McpPreferences.getCompactLevel(), toolSets, excludedTools);
			// left over when Jetty died on its own, built on an executor that is gone
			closeViews();
			defaultView = viewFor(defaultSelection);
			toolCount = defaultView.toolCount;
			runningPort = listeningPort;
			portEphemeral = ephemeralPort;
			String urlHost = bindAddress.urlHost();
			endpoint = new McpEndpoint("http://%s:%d%s".formatted(urlHost, listeningPort, ENDPOINT_PATH), token); //$NON-NLS-1$
			ClientSessions.setProvider(ActiveSessions::count);
			TracePages.setPublisher((title, html) -> "http://%s:%d%s/%s".formatted(urlHost, Integer.valueOf(listeningPort), //$NON-NLS-1$
					TRACE_PATH, TracePageStore.add(title, html)));
			LastPortFile.write(listeningPort);
			EndpointFile.write(endpoint);
		} catch (RuntimeException | Error e) {
			stopQuietly();
			lastErrorIsPort = false;
			lastError = "Could not load the tools or publish the endpoint. %s".formatted( //$NON-NLS-1$
					e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
			EndpointFile.markFailed(lastError);
			throw new McpServerException("Could not load the MCP tools", e); //$NON-NLS-1$
		}
		lastError = null;
		if (!bindAddress.isLoopback()) {
			ILog.get().warn("The MCP server listens on %s, so every machine that reaches this address can call its tools with the bearer token" //$NON-NLS-1$
					.formatted(host));
		}
		readyGate.open();
		McpLog.info(McpServerService.class, "MCP server listening on %s with %d tool(s)%s and %d skill(s)".formatted(endpoint.url(), //$NON-NLS-1$
				Integer.valueOf(toolCount),
				toolSets.isEmpty() ? "" : " of the tool sets " + String.join(", ", toolSets), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				Integer.valueOf(defaultView.skillCount)));
	}

	/** The most distinct URLs with their own tool list one server keeps, so that a client cannot grow it without end. */
	private static final int MAX_VIEWS = 32;

	/** The router of the view that {@code selection} names, built on first use; {@code null} past {@link #MAX_VIEWS}. */
	private ProtocolRouter routerFor(ViewSelection selection) {
		View view = viewFor(selection);
		return view == null ? null : view.router;
	}

	private View viewFor(ViewSelection selection) {
		// a request for a built view must not wait while another one is built
		View built = views.get(selection);
		if (built != null) {
			return built;
		}
		synchronized (views) {
			View view = views.get(selection);
			if (view == null && jsonMapper != null && toolExecutor != null) {
				if (views.size() >= MAX_VIEWS) {
					return null;
				}
				view = buildView(selection);
				views.put(selection, view);
			}
			return view;
		}
	}

	/** One tool list, with the servers of both protocol generations that answer for it. */
	private static final class View {

		final McpSyncServer mcpServer;

		final io.modelcontextprotocol.modern.server.McpServer statelessServer;

		final TasksFeature tasks;

		final ProtocolRouter router;

		final int toolCount;

		final int skillCount;

		View(McpSyncServer mcpServer, io.modelcontextprotocol.modern.server.McpServer statelessServer,
				TasksFeature tasks, ProtocolRouter router, int toolCount, int skillCount) {
			this.mcpServer = mcpServer;
			this.statelessServer = statelessServer;
			this.tasks = tasks;
			this.router = router;
			this.toolCount = toolCount;
			this.skillCount = skillCount;
		}

		void close() {
			try {
				mcpServer.closeGracefully();
			} catch (RuntimeException e) {
				ILog.get().warn("Could not close the MCP server gracefully", e); //$NON-NLS-1$
			}
			try {
				statelessServer.closeGracefully();
				tasks.close();
			} catch (RuntimeException e) {
				ILog.get().warn("Could not close the stateless MCP server gracefully", e); //$NON-NLS-1$
			}
		}
	}

	private View buildView(ViewSelection selection) {
		DefaultServerTransportSecurityValidator hostValidator = DefaultServerTransportSecurityValidator.builder()
				.allowedHosts(bindAddress.allowedHosts()).build();
		HttpServletStreamableServerTransportProvider transport = HttpServletStreamableServerTransportProvider
				.builder().jsonMapper(jsonMapper).mcpEndpoint(ENDPOINT_PATH)
				.securityValidator(hostValidator).build();
		PendingRequestManager statelessRequests = new PendingRequestManager();
		HttpServletMcpTransport statelessTransport = HttpServletMcpTransport.builder(statelessRequests)
				.jsonMapper(jsonMapper).endpoint(ENDPOINT_PATH)
				.httpHeaderValidator(hostValidator).build();
		List<IMcpTool> tools = publishedTools(selection.toolSets(), selection.excluded());
		// the instructions and the checks of what they name use the full descriptions
		List<IMcpTool> served = selection.compact() > 0
				? tools.stream().map(tool -> CompactTools.of(tool, selection.compact())).toList() : tools;
		List<SyncToolSpecification> specifications = served.stream()
				.map(tool -> McpToolAdapter.toSpecification(tool, jsonMapper, toolExecutor)).toList();
		McpServerDescription description = McpServerDescription.read(new McpServerDescription("eclipse-mcp", //$NON-NLS-1$
				version(), DEFAULT_INSTRUCTIONS));
		SkillCatalog skillCatalog = SkillCatalog.of(McpSkill.read(), tools.stream().map(IMcpTool::getName).toList());
		// most clients ignore resources until told about them, and few speak the Skills extension
		String instructions = adjust(description.instructions(), tools, selection.toolSets(), selection.excluded())
				+ skillCatalog.instructions();
		BundleJsonSchemaValidator schemaValidator = new BundleJsonSchemaValidator();
		ServerCapabilities.Builder capabilities = ServerCapabilities.builder().tools(false);
		if (!skillCatalog.isEmpty()) {
			capabilities.resources(Boolean.FALSE, Boolean.FALSE);
		}
		McpSyncServer mcpServer = McpServer.sync(transport).serverInfo(description.name(), description.version())
				.instructions(instructions).capabilities(capabilities.build()).jsonMapper(jsonMapper)
				.jsonSchemaValidator(schemaValidator).tools(specifications)
				.resources(SessionSkillResources.of(skillCatalog)).build();
		StatelessTools statelessTools = new StatelessTools(served.stream()
				.map(tool -> McpToolAdapter.toStatelessTool(tool, jsonMapper, toolExecutor)).toList());
		TasksFeature tasks = new TasksFeature(
				ToolsFeature.ofSync(statelessTools, jsonMapper, schemaValidator, 0L, CacheScope.PRIVATE), jsonMapper,
				Duration.ofMillis(Long.getLong(TASK_AFTER_PROPERTY, DEFAULT_TASK_AFTER_MILLIS)));
		var stateless = io.modelcontextprotocol.modern.server.McpServer.builder()
				.serverInfo(new Implementation(description.name(), null, description.version(), null, null, null))
				.instructions(instructions).supportedVersions(STATELESS_VERSIONS).jsonMapper(jsonMapper)
				.feature(tasks);
		// the Skills extension is 2026-07-28 only; the session server serves the same files as plain resources
		if (!skillCatalog.isEmpty()) {
			SkillsFeature skills = new SkillsFeature(skillCatalog);
			stateless.feature(skills)
					.feature(ResourcesFeature.ofSync(skills.resources(), jsonMapper, 0L, CacheScope.PRIVATE));
		}
		var statelessServer = stateless.build();
		statelessRequests.set(statelessServer);
		return new View(mcpServer, statelessServer, tasks,
				new ProtocolRouter(transport, statelessTransport, STATELESS_VERSIONS), tools.size(),
				skillCatalog.skills().size());
	}

	/** Stops the server and removes the discovery file. Does nothing when it is not running. */
	public synchronized void stop() {
		if (jetty == null) {
			return;
		}
		stopQuietly();
		McpLog.info(McpServerService.class, "MCP server stopped"); //$NON-NLS-1$
	}

	/** Read from the bundle, so that the version a client sees cannot drift from the build. */
	private static String version() {
		Bundle bundle = FrameworkUtil.getBundle(McpServerService.class);
		if (bundle == null) {
			return "0.0.0"; //$NON-NLS-1$
		}
		return McpServerDescription.versionOf(bundle);
	}

	private void closeViews() {
		synchronized (views) {
			views.values().forEach(View::close);
			views.clear();
		}
	}

	private Server createJetty(int port, String token) {
		QueuedThreadPool threadPool = new QueuedThreadPool(16, 2);
		threadPool.setName("mcp-jetty"); //$NON-NLS-1$
		threadPool.setDaemon(true);
		Server server = new Server(threadPool);

		ServerConnector connector = new ServerConnector(server);
		// 127.0.0.1 unless configured, so the socket is not reachable from another machine
		connector.setHost(bindAddress.address());
		connector.setPort(port);
		// Jetty's default, stated because a restart right after a stop relies on it: the old
		// connections may still be in TIME_WAIT, which must not keep the port from binding
		connector.setReuseAddress(true);
		server.addConnector(connector);

		ServletContextHandler context = new ServletContextHandler("/"); //$NON-NLS-1$
		ServletHolder servlet = new ServletHolder(new ViewRouter(this::routerFor, () -> defaultSelection));
		servlet.setAsyncSupported(true);
		context.addServlet(servlet, ENDPOINT_PATH + "/*"); //$NON-NLS-1$
		FilterHolder filter = new FilterHolder(new BearerTokenFilter(token));
		filter.setAsyncSupported(true);
		context.addFilter(filter, ENDPOINT_PATH + "/*", EnumSet.of(DispatcherType.REQUEST)); //$NON-NLS-1$
		FilterHolder gate = new FilterHolder(readyGate);
		gate.setAsyncSupported(true);
		context.addFilter(gate, ENDPOINT_PATH + "/*", EnumSet.of(DispatcherType.REQUEST)); //$NON-NLS-1$
		FilterHolder errors = new FilterHolder(new JsonRpcErrorFilter());
		errors.setAsyncSupported(true);
		context.addFilter(errors, ENDPOINT_PATH + "/*", EnumSet.of(DispatcherType.REQUEST)); //$NON-NLS-1$
		// outside that mapping: a browser cannot send the bearer token, so the trace page
		// is guarded by 128 random bits in its URL instead
		context.addServlet(new ServletHolder(new TraceServlet()), TRACE_PATH + "/*"); //$NON-NLS-1$
		server.setHandler(context);
		return server;
	}

	/**
	 * With {@link McpLog#QUIET}, raises the slf4j-simple level of Jetty, the MCP SDK, reactor and networknt to warn for
	 * the whole JVM, unless the application set one; it has to happen before their first logger is created.
	 */
	private static void quietLibraries() {
		if (McpLog.quiet()) {
			for (String name : List.of("org.eclipse.jetty", "io.modelcontextprotocol", "reactor", "com.networknt")) { //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$
				String key = "org.slf4j.simpleLogger.log." + name; //$NON-NLS-1$
				if (System.getProperty(key) == null) {
					System.setProperty(key, "warn"); //$NON-NLS-1$
				}
			}
		}
	}

	private Server startEphemeralJetty(int port, String token) throws Exception {
		Server candidate = createJetty(port, token);
		try {
			candidate.start();
		} catch (Exception failure) {
			try {
				candidate.stop();
			} catch (Exception stopFailure) {
				failure.addSuppressed(stopFailure);
				ILog.get().warn("Could not stop a failed Jetty startup attempt", stopFailure); //$NON-NLS-1$
			}
			try {
				candidate.destroy();
			} catch (Exception destroyFailure) {
				failure.addSuppressed(destroyFailure);
				ILog.get().warn("Could not dispose of a failed Jetty startup attempt", destroyFailure); //$NON-NLS-1$
			}
			throw failure;
		}
		return candidate;
	}

	private void stopQuietly() {
		if (readyGate != null) {
			readyGate.close();
		}
		ClientSessions.setProvider(null);
		TracePages.setPublisher(null);
		TracePageStore.clear();
		ActiveSessions.clear();
		EndpointFile.markStopped();
		endpoint = null;
		runningPort = -1;
		portEphemeral = false;
		synchronized (views) {
			closeViews();
			// a request that arrives while stopping must not build a view on the executor shut down below
			jsonMapper = null;
		}
		defaultView = null;
		toolCount = 0;
		if (jetty != null) {
			try {
				jetty.stop();
			} catch (Exception e) {
				ILog.get().error("Could not stop the embedded Jetty server", e); //$NON-NLS-1$
			}
			jetty = null;
		}
		readyGate = null;
		if (toolExecutor != null) {
			toolExecutor.shutdownNow();
			toolExecutor = null;
		}
	}
}
