package com.vogella.eclipse.mcp.basic.internal;

import java.util.Map;
import java.util.concurrent.TimeoutException;

import org.eclipse.core.resources.IWorkspace;
import org.eclipse.core.resources.IWorkspaceDescription;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.preferences.IEclipsePreferences;
import org.eclipse.core.runtime.preferences.IScopeContext;
import org.osgi.service.prefs.BackingStoreException;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.UiDispatch;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Writes a single preference and reports what was there before.
 * <p>
 * There is no qualifier allowlist, since other tools of this server write any qualifier anyway.
 */
public final class SetPreferenceTool implements IMcpTool {

	private static final String AUTOBUILD_QUALIFIER = "org.eclipse.core.resources";

	private static final String AUTOBUILD_KEY = "description.autobuilding";

	private static final String THEME_QUALIFIER = "org.eclipse.e4.ui.css.swt.theme";

	private static final String THEMEID_KEY = "themeid";

	@Override
	public String getName() {
		return "eclipse_set_preference";
	}

	@Override
	public String getDescription() {
		return "Writes or removes one preference and returns the previous value; keep it to undo. MODIFIES THE IDE CONFIGURATION. Auto-build is org.eclipse.core.resources, key description.autobuilding. Switching the theme through themeid is refused. Use eclipse_set_theme for that.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "qualifier": {"type":"string","description":"Such as org.eclipse.jdt.core."},
				    "key":       {"type":"string"},
				    "value":     {"type":"string","description":"Omit to remove the key."},
				    "scope":     {"type":"string","enum":["instance","project"],"default":"instance"},
				    "project":   {"type":"string","description":"Required for project scope."}
				  },
				  "required": ["qualifier","key"],
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String qualifier = args.getString("qualifier");
		String key = args.getString("key");
		if (qualifier == null || key == null) {
			return McpToolResult.error("The arguments 'qualifier' and 'key' are both required.");
		}
		if (THEME_QUALIFIER.equals(qualifier) && THEMEID_KEY.equals(key)) {
			return McpToolResult.error(
					"Writing %s/%s is refused: the write reaches disk, but at the next startup the theme engine resolves the persisted id against the registered themes, and an id that does not resolve is replaced by a fallback that is persisted over it. Writing it is not a way to switch themes; use eclipse_set_theme instead."
							.formatted(THEME_QUALIFIER, THEMEID_KEY));
		}
		String scope = args.getString("scope", "instance");
		String projectName = args.getString("project");
		IScopeContext context = PreferenceScopes.writableContext(scope, projectName);
		if (context == null) {
			return McpToolResult.error("project".equals(scope) && projectName == null
					? "The scope 'project' needs a 'project' argument."
					: "Cannot write the scope '%s' for project '%s'.".formatted(scope, projectName));
		}
		String value = args.getString("value");

		IEclipsePreferences node = context.getNode(qualifier);
		String previous = node.get(key, null);

		if (AUTOBUILD_QUALIFIER.equals(qualifier) && AUTOBUILD_KEY.equals(key)) {
			return setAutoBuilding(value, previous);
		}
		// the write fires its listeners synchronously, and editors answer a change
		// by touching widgets, so it has to happen on the UI thread when there is one
		try {
			UiDispatch.call(() -> {
				if (value == null) {
					node.remove(key);
				} else {
					node.put(key, value);
				}
				node.flush();
				return null;
			}, CallBudget.maxWaitSeconds());
		} catch (TimeoutException e) {
			return McpToolResult.error("The Eclipse UI did not process the write of %s/%s in time. %s".formatted(qualifier, key,
					e instanceof UiDispatch.StillRunning
							? "It had started and may still land; read it back with eclipse_get_preferences."
							: "It was withdrawn and nothing was written."));
		} catch (BackingStoreException e) {
			throw new McpToolException("Could not save the preference %s/%s".formatted(qualifier, key), e);
		} catch (Exception e) {
			throw new McpToolException("Could not write the preference %s/%s".formatted(qualifier, key), e);
		}
		Map<String, IEclipsePreferences> nodes = PreferenceScopes.nodes(qualifier, projectName);
		String effective = null;
		String effectiveScope = null;
		for (String candidate : PreferenceScopes.LOOKUP_ORDER) {
			IEclipsePreferences lookup = nodes.get(candidate);
			String found = lookup == null ? null : lookup.get(key, null);
			if (found != null) {
				effective = found;
				effectiveScope = candidate;
				break;
			}
		}
		return McpToolResult.of(new JsonObject().put("qualifier", qualifier)
				.put("key", key)
				.put("scope", scope)
				.put("project", projectName)
				.put("previousValue", previous)
				.put("effective", effective)
				.put("effectiveScope", effectiveScope)
				.toString());
	}

	/**
	 * Auto-build lives in the workspace description. Writing the raw preference key
	 * is the common way to get this subtly wrong, so it is special cased.
	 */
	private static McpToolResult setAutoBuilding(String value, String previous) throws McpToolException {
		if (value == null) {
			return McpToolResult.error("Auto-build cannot be removed, only set to true or false.");
		}
		if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
			return McpToolResult.error("Auto-build takes 'true' or 'false', not '%s'.".formatted(value));
		}
		IWorkspace workspace = ResourcesPlugin.getWorkspace();
		boolean was = workspace.isAutoBuilding();
		IWorkspaceDescription description = workspace.getDescription();
		description.setAutoBuilding(Boolean.parseBoolean(value));
		try {
			workspace.setDescription(description);
		} catch (CoreException e) {
			throw new McpToolException("Could not change auto-build", e);
		}
		return McpToolResult.of(new JsonObject().put("qualifier", AUTOBUILD_QUALIFIER)
				.put("key", AUTOBUILD_KEY)
				.put("scope", "instance")
				.put("appliedThrough", "IWorkspaceDescription.setAutoBuilding")
				.put("previousValue", previous == null ? String.valueOf(was) : previous)
				.put("effective", String.valueOf(workspace.isAutoBuilding()))
				.put("effectiveScope", "instance")
				.toString());
	}
}
