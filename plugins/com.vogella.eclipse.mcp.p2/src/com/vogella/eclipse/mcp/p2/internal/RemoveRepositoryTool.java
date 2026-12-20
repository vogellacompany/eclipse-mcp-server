package com.vogella.eclipse.mcp.p2.internal;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.equinox.p2.core.IProvisioningAgent;
import org.eclipse.equinox.p2.repository.artifact.IArtifactRepositoryManager;
import org.eclipse.equinox.p2.repository.metadata.IMetadataRepositoryManager;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Removes a configured p2 repository.
 */
public final class RemoveRepositoryTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_remove_repository";
	}

	@Override
	public String getDescription() {
		return "Removes a p2 repository from the IDE, including ones the user configured; nothing is uninstalled. CHANGES IDE CONFIGURATION; DRY RUN unless dryRun is false.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "url":    {"type":"string","description":"Repository URL exactly as configured."},
				    "dryRun": {"type":"boolean","default":true}
				  },
				  "required": ["url"],
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String url = args.getString("url");
		if (url == null || url.isBlank()) {
			return McpToolResult.error("Give the repository 'url' to remove.");
		}
		boolean dryRun = args.getBoolean("dryRun", true);
		URI uri;
		try {
			uri = new URI(url.strip());
		} catch (URISyntaxException e) {
			return McpToolResult.error("'%s' is not a valid URL: %s".formatted(url, e.getMessage()));
		}
		IProvisioningAgent agent = Provisioning.agent();
		if (agent == null) {
			return McpToolResult.error("This IDE has no provisioning agent, so it cannot manage repositories.");
		}
		IMetadataRepositoryManager metadata = agent.getService(IMetadataRepositoryManager.class);
		IArtifactRepositoryManager artifacts = agent.getService(IArtifactRepositoryManager.class);
		if (metadata == null) {
			return McpToolResult.error("This IDE has no metadata repository manager.");
		}
		boolean known = metadata.contains(uri);
		if (known && !dryRun) {
			metadata.removeRepository(uri);
			if (artifacts != null) {
				artifacts.removeRepository(uri);
			}
		}
		return McpToolResult.of(new JsonObject().put("url", uri.toString())
				.put("dryRun", Boolean.valueOf(dryRun))
				.put("wasConfigured", Boolean.valueOf(known))
				.put("removed", Boolean.valueOf(known && !dryRun))
				.put("note", known ? null
						: "This URL was not configured, so there was nothing to remove.")
				.toString());
	}
}
