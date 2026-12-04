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
import com.vogella.eclipse.mcp.core.json.JsonObject;

/** Deletes a saved launch configuration through the launch manager. */
public final class DeleteLaunchConfigurationTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_delete_launch_configuration"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "DELETES A SAVED LAUNCH CONFIGURATION, which also disappears from the Run and Debug dialogs. DRY RUN BY DEFAULT: with dryRun true (the default) nothing is deleted. It goes through the launch manager, which keeps its own copy, so a configuration whose .launch file was already removed from disk goes too. Several configurations of the same name are refused until 'storage' or 'project' picks one. A workspace configuration cannot be recovered afterwards."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "name":    {"type":"string","description":"Exact name of the configuration."},
				    "storage": {"type":"string","enum":["workspace","project"],"description":"Only a configuration kept in the workspace metadata, or in a project."},
				    "project": {"type":"string","description":"Only the configuration whose .launch file is in this project."},
				    "dryRun":  {"type":"boolean","default":true,"description":"Report what would be deleted without deleting it."}
				  },
				  "required": ["name"],
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String name = args.getString("name"); //$NON-NLS-1$
		if (name == null) {
			throw new McpToolException("'name' is required."); //$NON-NLS-1$
		}
		String storage = args.getString("storage"); //$NON-NLS-1$
		String project = args.getString("project"); //$NON-NLS-1$
		ILaunchManager manager = DebugPlugin.getDefault().getLaunchManager();
		try {
			List<ILaunchConfiguration> matches = new ArrayList<>();
			for (ILaunchConfiguration candidate : manager.getLaunchConfigurations()) {
				if (candidate.getName().equals(name)
						&& (storage == null || candidate.isLocal() == "workspace".equals(storage)) //$NON-NLS-1$
						&& (project == null || candidate.getFile() != null
								&& candidate.getFile().getProject().getName().equals(project))) {
					matches.add(candidate);
				}
			}
			if (matches.isEmpty()) {
				throw new McpToolException("No launch configuration named '%s' matches.".formatted(name)); //$NON-NLS-1$
			}
			if (matches.size() > 1) {
				throw new McpToolException("%d configurations are named '%s' (%s). Pass 'storage' or 'project'.".formatted( //$NON-NLS-1$
						Integer.valueOf(matches.size()), name,
						String.join(", ", matches.stream().map(DeleteLaunchConfigurationTool::location).toList()))); //$NON-NLS-1$
			}
			ILaunchConfiguration configuration = matches.get(0);
			boolean fileMissing = !configuration.exists();
			boolean dryRun = args.getBoolean("dryRun", true); //$NON-NLS-1$
			JsonObject json = new JsonObject().put("name", name) //$NON-NLS-1$
					.put("type", typeId(configuration)) //$NON-NLS-1$
					.put("storage", configuration.isLocal() ? "workspace" : "project") //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
					.put("file", configuration.getFile() == null ? null : location(configuration)) //$NON-NLS-1$
					.put("fileMissing", Boolean.valueOf(fileMissing)) //$NON-NLS-1$
					.put("dryRun", Boolean.valueOf(dryRun)); //$NON-NLS-1$
			if (dryRun) {
				return McpToolResult.of(json.put("note", "Nothing was deleted. Pass dryRun false to delete.").toString()); //$NON-NLS-1$ //$NON-NLS-2$
			}
			delete(manager, configuration);
			return McpToolResult.of(json.put("deleted", Boolean.TRUE).toString()); //$NON-NLS-1$
		} catch (CoreException e) {
			throw new McpToolException("Could not delete the launch configuration: %s".formatted(e.getMessage()), e); //$NON-NLS-1$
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
		return configuration.getFile() == null ? "workspace metadata" //$NON-NLS-1$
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
