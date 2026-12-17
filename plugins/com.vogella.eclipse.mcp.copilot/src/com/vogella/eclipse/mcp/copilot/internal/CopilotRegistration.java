package com.vogella.eclipse.mcp.copilot.internal;

import java.util.List;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.runtime.ILog;

import com.microsoft.copilot.eclipse.ui.extensions.IMcpRegistrationProvider;
import com.vogella.eclipse.mcp.core.json.Json;
import com.vogella.eclipse.mcp.core.json.JsonObject;
import com.vogella.eclipse.mcp.server.McpEndpoint;
import com.vogella.eclipse.mcp.server.McpPreferences;
import com.vogella.eclipse.mcp.server.McpServerService;

/**
 * Registers this IDE's MCP server with GitHub Copilot for Eclipse, which asks the user once to approve it.
 */
public class CopilotRegistration implements IMcpRegistrationProvider {

	static final String SERVER_NAME = "eclipse"; //$NON-NLS-1$

	/** Keeps Copilot below its limit of 128 tools. */
	private static final Set<String> COPILOT_TOOL_SETS = new TreeSet<>(List.of("debug", "git", "java", "workspace")); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$

	/** The server binds its port shortly after startup, which is when Copilot asks. */
	private static final long START_WAIT_MILLIS = TimeUnit.SECONDS.toMillis(20);

	private static final long POLL_MILLIS = 250;

	@Override
	public CompletableFuture<String> getMcpServerConfigurations() {
		return CompletableFuture.supplyAsync(() -> configuration(awaitEndpoint()));
	}

	private static McpEndpoint awaitEndpoint() {
		McpServerService service = McpServerService.getInstance();
		long start = System.nanoTime();
		McpEndpoint endpoint = service.getEndpoint();
		while (endpoint == null && McpPreferences.isEnabled()
				&& System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(START_WAIT_MILLIS)) {
			try {
				Thread.sleep(POLL_MILLIS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
			endpoint = service.getEndpoint();
		}
		if (endpoint == null) {
			ILog.get().info("The MCP server is not running, so it is not registered with GitHub Copilot"); //$NON-NLS-1$
		}
		return endpoint;
	}

	/** The query that narrows the server's own tool sets to Copilot's, and compacts at least as much as configured. */
	static String query(SortedSet<String> configuredSets, int configuredCompact) {
		Set<String> sets = new TreeSet<>(COPILOT_TOOL_SETS);
		if (!configuredSets.isEmpty()) {
			sets.retainAll(configuredSets);
			if (sets.isEmpty()) {
				sets = configuredSets;
			}
		}
		return "?toolsets=" + String.join(",", sets) + "&compact=" + Math.max(1, configuredCompact); //$NON-NLS-1$ //$NON-NLS-2$
	}

	/** The servers Copilot reads, none while the server is stopped. */
	static String configuration(McpEndpoint endpoint) {
		JsonObject servers = new JsonObject();
		if (endpoint != null) {
			JsonObject headers = new JsonObject().put("Authorization", "Bearer " + endpoint.token()); //$NON-NLS-1$ //$NON-NLS-2$
			servers.put(SERVER_NAME, new JsonObject().put("url", endpoint.url() + query(McpPreferences.getToolSets(), McpPreferences.getCompactLevel())) //$NON-NLS-1$
					.put("requestInit", new JsonObject().put("headers", headers))); //$NON-NLS-1$ //$NON-NLS-2$
		}
		return Json.write(new JsonObject().put("servers", servers)); //$NON-NLS-1$
	}
}
