package com.vogella.eclipse.mcp.copilot.internal;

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

	/** Keeps Copilot below its limit of 128 tools and its tool list small. */
	static final String QUERY = "?toolsets=java,workspace,git,debug&compact=1"; //$NON-NLS-1$

	/** The server binds its port shortly after startup, which is when Copilot asks. */
	private static final long START_WAIT_MILLIS = TimeUnit.SECONDS.toMillis(20);

	private static final long POLL_MILLIS = 250;

	@Override
	public CompletableFuture<String> getMcpServerConfigurations() {
		return CompletableFuture.supplyAsync(() -> configuration(awaitEndpoint()));
	}

	private static McpEndpoint awaitEndpoint() {
		McpServerService service = McpServerService.getInstance();
		long deadline = System.currentTimeMillis() + START_WAIT_MILLIS;
		McpEndpoint endpoint = service.getEndpoint();
		while (endpoint == null && McpPreferences.isEnabled() && System.currentTimeMillis() < deadline) {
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

	/** The servers Copilot reads, none while the server is stopped. */
	static String configuration(McpEndpoint endpoint) {
		JsonObject servers = new JsonObject();
		if (endpoint != null) {
			JsonObject headers = new JsonObject().put("Authorization", "Bearer " + endpoint.token()); //$NON-NLS-1$ //$NON-NLS-2$
			servers.put(SERVER_NAME, new JsonObject().put("url", endpoint.url() + QUERY) //$NON-NLS-1$
					.put("requestInit", new JsonObject().put("headers", headers))); //$NON-NLS-1$ //$NON-NLS-2$
		}
		return Json.write(new JsonObject().put("servers", servers)); //$NON-NLS-1$
	}
}
