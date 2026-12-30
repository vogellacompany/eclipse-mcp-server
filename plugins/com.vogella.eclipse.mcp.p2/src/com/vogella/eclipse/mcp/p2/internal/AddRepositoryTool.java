package com.vogella.eclipse.mcp.p2.internal;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.equinox.p2.core.IProvisioningAgent;
import org.eclipse.equinox.p2.core.ProvisionException;
import org.eclipse.equinox.p2.metadata.IInstallableUnit;
import org.eclipse.equinox.p2.query.IQueryResult;
import org.eclipse.equinox.p2.query.QueryUtil;
import org.eclipse.equinox.p2.repository.IRepositoryManager;
import org.eclipse.equinox.p2.repository.artifact.IArtifactRepositoryManager;
import org.eclipse.equinox.p2.repository.metadata.IMetadataRepository;
import org.eclipse.equinox.p2.repository.metadata.IMetadataRepositoryManager;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Adds a p2 repository, within the roots the person at the IDE allowed.
 */
public final class AddRepositoryTool implements IMcpTool {

	private static final int SAMPLE = 10;

	@Override
	public String getName() {
		return "eclipse_add_repository";
	}

	@Override
	public String getDescription() {
		return "Adds a p2 repository (or refreshes a configured one) and reports its units. CHANGES IDE CONFIGURATION AND MAKES CODE FROM A NEW SOURCE INSTALLABLE; DRY RUN unless dryRun is false.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "url":     {"type":"string","description":"Repository URL, e.g. file:/path/target/repository or https."},
				    "dryRun":  {"type":"boolean","default":true},
				    "refresh": {"type":"boolean","default":true,"description":"Re-read metadata of an already configured URL, needed after a rebuild."},
				    "maxUnits":{"type":"integer","default":10,"minimum":1,"maximum":200,"description":"Unit ids listed."}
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
			return McpToolResult.error("Give the repository 'url' to add.");
		}
		boolean dryRun = args.getBoolean("dryRun", true);
		boolean refresh = args.getBoolean("refresh", true);
		int maxUnits = args.getInt("maxUnits", SAMPLE, 1, 200);
		URI uri;
		try {
			uri = new URI(url.strip());
		} catch (URISyntaxException e) {
			return McpToolResult.error("'%s' is not a valid URL: %s".formatted(url, e.getMessage()));
		}
		if (!uri.isAbsolute()) {
			return McpToolResult.error(
					"'%s' has no scheme. Give an absolute URL, such as file:/path/to/repository.".formatted(url));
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
		boolean alreadyKnown = metadata.contains(uri);
		boolean wasEnabled = alreadyKnown && metadata.isEnabled(uri);
		boolean artifactsKnown = artifacts != null && artifacts.contains(uri);
		boolean artifactsEnabled = artifactsKnown && artifacts.isEnabled(uri);
		boolean keep = false;
		try {
			// added before reading, because loading a repository is what registers and enables it with p2 anyway
			metadata.addRepository(uri);
			if (artifacts != null) {
				artifacts.addRepository(uri);
			}
			if (refresh && alreadyKnown) {
				try {
					metadata.refreshRepository(uri, monitor);
					Provisioning.refreshArtifacts(agent, uri, monitor);
				} catch (ProvisionException e) {
					// reported through the load below, which fails with the same reason
				}
			}
			IMetadataRepository repository;
			try {
				repository = metadata.loadRepository(uri, monitor);
			} catch (ProvisionException e) {
				return McpToolResult.error("Could not read a p2 repository at '%s': %s".formatted(uri, e.getMessage()));
			}
			IQueryResult<IInstallableUnit> units = repository.query(QueryUtil.createIUGroupQuery(), monitor);
			JsonArray groups = new JsonArray();
			int total = 0;
			for (IInstallableUnit unit : units) {
				total++;
				if (groups.size() < maxUnits) {
					groups.add(new JsonObject().put("id", unit.getId()).put("version", unit.getVersion().toString()));
				}
			}
			keep = !dryRun;
			return McpToolResult.of(new JsonObject().put("url", uri.toString())
					.put("name", repository.getName())
					.put("dryRun", Boolean.valueOf(dryRun))
					.put("added", Boolean.valueOf(!dryRun && !alreadyKnown))
					.put("alreadyConfigured", Boolean.valueOf(alreadyKnown))
					.put("wasDisabled", Boolean.valueOf(alreadyKnown && !wasEnabled))
					.put("refreshed", Boolean.valueOf(refresh && alreadyKnown))
					.put("groupCount", Integer.valueOf(total))
					.put("truncated", Boolean.valueOf(total > groups.size()))
					.put("groups", groups)
					.put("note", dryRun
							? "Nothing was changed. Call again with dryRun false to add it, then eclipse_install the unit you want."
							: "Installable now. The installed code is not active until the IDE restarts.")
					.toString());
		} finally {
			// a dry run, a failure and a cancelled call all leave the configured sites as they were
			if (!keep) {
				restore(metadata, uri, alreadyKnown, wasEnabled);
				if (artifacts != null) {
					restore(artifacts, uri, artifactsKnown, artifactsEnabled);
				}
			}
		}
	}

	private static void restore(IRepositoryManager<?> manager, URI uri, boolean known, boolean enabled) {
		if (known) {
			manager.setEnabled(uri, enabled);
		} else {
			manager.removeRepository(uri);
		}
	}
}
