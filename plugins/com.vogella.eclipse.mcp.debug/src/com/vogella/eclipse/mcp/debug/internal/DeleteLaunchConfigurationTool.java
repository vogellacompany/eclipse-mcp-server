package com.vogella.eclipse.mcp.debug.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunchConfiguration;
import org.eclipse.debug.core.ILaunchConfigurationType;
import org.eclipse.debug.core.ILaunchManager;
import org.eclipse.jdt.launching.IJavaLaunchConfigurationConstants;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/** Deletes a saved launch configuration through the launch manager. */
public final class DeleteLaunchConfigurationTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_delete_launch_configuration";
	}

	@Override
	public String getDescription() {
		return "DELETES A SAVED LAUNCH CONFIGURATION; DRY RUN unless dryRun is false. A workspace configuration cannot be recovered.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "name":    {"type":"string","description":"Exact name."},
				    "storage": {"type":"string","enum":["workspace","project"],"description":"Disambiguates same-named configurations."},
				    "project": {"type":"string","description":"Project holding the .launch file."},
				    "dryRun":  {"type":"boolean","default":true}
				  },
				  "required": ["name"],
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String name = args.getString("name");
		if (name == null) {
			throw new McpToolException(ToolErrors.missingArgumentMessage("name"));
		}
		String storage = args.getString("storage");
		String project = args.getString("project");
		ILaunchManager manager = DebugPlugin.getDefault().getLaunchManager();
		try {
			List<ILaunchConfiguration> matches = new ArrayList<>();
			for (ILaunchConfiguration candidate : manager.getLaunchConfigurations()) {
				if (candidate.getName().equals(name)
						&& (storage == null || candidate.isLocal() == "workspace".equals(storage))
						&& (project == null || candidate.getFile() != null
								&& candidate.getFile().getProject().getName().equals(project))) {
					matches.add(candidate);
				}
			}
			if (matches.isEmpty()) {
				throw new McpToolException("No launch configuration named '%s' matches.".formatted(name));
			}
			if (matches.size() > 1) {
				throw new McpToolException("%d configurations are named '%s' (%s). Pass 'storage' or 'project'.".formatted(
						Integer.valueOf(matches.size()), name,
						String.join(", ", matches.stream().map(DeleteLaunchConfigurationTool::location).toList())));
			}
			ILaunchConfiguration configuration = matches.get(0);
			boolean fileMissing = !configuration.exists();
			boolean dryRun = args.getBoolean("dryRun", true);
			JsonObject json = new JsonObject().put("name", name)
					.put("type", typeId(configuration))
					.put("storage", configuration.isLocal() ? "workspace" : "project")
					.put("file", configuration.getFile() == null ? null : location(configuration))
					.put("fileMissing", Boolean.valueOf(fileMissing))
					.put("dryRun", Boolean.valueOf(dryRun));
			if (dryRun) {
				return McpToolResult.of(json.put("note", "Nothing was deleted. Pass dryRun false to delete.").toString());
			}
			delete(manager, configuration);
			return McpToolResult.of(json.put("deleted", Boolean.TRUE).toString());
		} catch (CoreException e) {
			throw new McpToolException("Could not delete the launch configuration: %s".formatted(e.getMessage()), e);
		}
	}

	private static void delete(ILaunchManager manager, ILaunchConfiguration configuration) throws CoreException {
		if (configuration.isLocal() && !configuration.exists()) {
			// delete() ignores a configuration without a file and leaves it cached, so write one first
			manager.getLaunchConfigurationType(IJavaLaunchConfigurationConstants.ID_JAVA_APPLICATION)
					.newInstance(null, configuration.getName()).doSave();
		}
		configuration.delete();
	}

	private static String location(ILaunchConfiguration configuration) {
		return configuration.getFile() == null ? "workspace metadata"
				: configuration.getFile().getFullPath().toString();
	}

	private static String typeId(ILaunchConfiguration configuration) {
		try {
			ILaunchConfigurationType type = configuration.getType();
			return type.getIdentifier();
		} catch (CoreException e) {
			return null;
		}
	}
}
