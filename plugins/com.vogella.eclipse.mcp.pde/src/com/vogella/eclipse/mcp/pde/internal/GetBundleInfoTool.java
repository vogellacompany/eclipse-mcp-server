package com.vogella.eclipse.mcp.pde.internal;

import java.util.Map;
import java.util.regex.Pattern;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.pde.core.plugin.IPluginModelBase;
import org.eclipse.pde.core.plugin.PluginRegistry;
import org.eclipse.osgi.service.resolver.BundleDescription;
import org.eclipse.osgi.service.resolver.BundleSpecification;
import org.eclipse.osgi.service.resolver.ExportPackageDescription;
import org.eclipse.osgi.service.resolver.HostSpecification;
import org.eclipse.osgi.service.resolver.ImportPackageSpecification;

import com.vogella.eclipse.mcp.core.Globs;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reports bundles as PDE resolved them against the active target platform.
 */
public final class GetBundleInfoTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_get_bundle_info";
	}

	@Override
	public String getDescription() {
		return "Reports bundles as PDE resolved them against the target platform, including whether each requirement and import was satisfied and by what. Use it to diagnose unresolved plug-ins. Read-only.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "symbolicName":   {"type":"string","description":"Exact symbolic name."},
				    "project":        {"type":"string","description":"Workspace project name."},
				    "namePattern":    {"type":"string","description":"Glob over symbolic names."},
				    "workspaceOnly":  {"type":"boolean","default":true,"description":"false includes target platform bundles."},
				    "unresolvedOnly": {"type":"boolean","default":false},
				    "includeConstraints": {"type":"boolean","default":true,"description":"List requirements and imports with resolution status."},
				    "maxResults":     {"type":"integer","default":100,"minimum":1,"maximum":2000}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String symbolicName = args.getString("symbolicName");
		Pattern namePattern = Globs.compile(args.getString("namePattern"));
		String projectName = args.getString("project");
		boolean workspaceOnly = args.getBoolean("workspaceOnly", true);
		boolean unresolvedOnly = args.getBoolean("unresolvedOnly", false);
		boolean includeConstraints = args.getBoolean("includeConstraints", true);
		int maxResults = args.getInt("maxResults", 100, 1, 2000);

		IPluginModelBase[] models = workspaceOnly ? PluginRegistry.getWorkspaceModels()
				: PluginRegistry.getActiveModels(true);
		JsonArray reported = new JsonArray();
		int matched = 0;
		for (IPluginModelBase model : models) {
			if (monitor.isCanceled()) {
				return McpToolResult.error("The request was cancelled.");
			}
			BundleDescription description = model.getBundleDescription();
			if (description == null) {
				continue;
			}
			String name = description.getSymbolicName();
			if (name == null) {
				continue;
			}
			if (symbolicName != null && !symbolicName.equals(name)) {
				continue;
			}
			if (projectName != null) {
				var resource = model.getUnderlyingResource();
				if (resource == null || !projectName.equals(resource.getProject().getName())) {
					continue;
				}
			}
			if (namePattern != null && !namePattern.matcher(name).matches()) {
				continue;
			}
			if (unresolvedOnly && description.isResolved()) {
				continue;
			}
			matched++;
			if (reported.size() < maxResults) {
				reported.add(describe(model, description, includeConstraints));
			}
		}
		JsonObject result = new JsonObject().put("workspaceOnly", workspaceOnly)
				.put("total", matched)
				.put("truncated", matched > reported.size())
				.put("bundles", reported);
		return McpToolResult.of(result.toString());
	}

	private static JsonObject describe(IPluginModelBase model, BundleDescription description,
			boolean includeConstraints) {
		JsonObject json = new JsonObject().put("symbolicName", description.getSymbolicName())
				.put("version", description.getVersion() == null ? null : description.getVersion().toString())
				.put("resolved", description.isResolved())
				.put("location", model.getInstallLocation())
				.put("workspace", model.getUnderlyingResource() != null)
				.put("platformFilter", description.getPlatformFilter());

		HostSpecification host = description.getHost();
		if (host != null) {
			json.put("fragmentHost", new JsonObject().put("name", host.getName())
					.put("versionRange", host.getVersionRange() == null ? null : host.getVersionRange().toString())
					.put("resolved", host.isResolved()));
		}
		// before the constraint guard on purpose: exports are not constraints, and
		// they are what apiTier and every "can this have consumers" question rest on,
		// so a compact overview that drops them drops the useful half
		JsonArray exports = new JsonArray();
		for (ExportPackageDescription export : description.getExportPackages()) {
			// the directives, not just the name: x-internal and x-friends decide whether
			// a package can have consumers outside this workspace at all, which is what
			// makes a "no references" result mean something or nothing
			Object internal = export.getDirective("x-internal");
			Object friendly = export.getDirective("x-friends");
			JsonObject entry = new JsonObject().put("package", export.getName());
			if (friendly != null) {
				JsonArray friends = new JsonArray();
				for (Object friend : friendly instanceof Object[] many ? many : new Object[] { friendly }) {
					friends.add(String.valueOf(friend));
				}
				entry.put("visibility", "x-friends").put("friends", friends);
			} else if (internal != null && Boolean.parseBoolean(String.valueOf(internal))) {
				entry.put("visibility", "x-internal");
			} else {
				entry.put("visibility", "public");
			}
			exports.add(entry);
		}
		json.put("exportPackage", exports);
		if (!includeConstraints) {
			return json;
		}

		JsonArray required = new JsonArray();
		for (BundleSpecification specification : description.getRequiredBundles()) {
			required.add(new JsonObject().put("name", specification.getName())
					.put("versionRange",
							specification.getVersionRange() == null ? null : specification.getVersionRange().toString())
					.put("optional", specification.isOptional())
					// visibility:=reexport, the other half of the directives this header
					// carries. Without it a reexport cleanup has to parse manifests as
					// text, and reexport is the whole subject of that question
					.put("reexported", Boolean.valueOf(specification.isExported()))
					.put("resolved", specification.isResolved())
					.put("boundTo", specification.getSupplier() == null ? null
							: specification.getSupplier().toString()));
		}
		json.put("requireBundle", required);

		JsonArray imports = new JsonArray();
		for (ImportPackageSpecification specification : description.getImportPackages()) {
			imports.add(new JsonObject().put("package", specification.getName())
					.put("versionRange",
							specification.getVersionRange() == null ? null : specification.getVersionRange().toString())
					.put("optional",
							ImportPackageSpecification.RESOLUTION_OPTIONAL.equals(
									specification.getDirective(org.osgi.framework.Constants.RESOLUTION_DIRECTIVE)))
					.put("resolved", specification.isResolved())
					.put("boundTo", specification.getSupplier() == null ? null
							: specification.getSupplier().toString()));
		}
		json.put("importPackage", imports);

		return json;
	}
}
