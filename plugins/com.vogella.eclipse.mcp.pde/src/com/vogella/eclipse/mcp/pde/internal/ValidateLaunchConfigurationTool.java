package com.vogella.eclipse.mcp.pde.internal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.OperationCanceledException;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunchConfiguration;
import org.eclipse.debug.core.ILaunchManager;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.WorkspaceSync;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Resolves the bundles of PDE launch configurations without launching them.
 */
public final class ValidateLaunchConfigurationTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_validate_launch_configuration"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Validates the bundle resolution of Eclipse Application and OSGi Framework launch configurations WITHOUT launching them and without any dialog, using PDE's own launch validation. Per configuration: resolves, the unresolved bundles with their missing constraints as PDE's Validation dialog lists them, rootCauses (the constraints nothing in the launch satisfies, with the bundles of the workspace or target that could), missingBundles (configured but in neither the target nor the workspace), leftOutBundles (configured and present, but not taken into the launch), missingRequirements of the application or product, and addedByAutomaticAdd. resolves is what the launch dialog's Validate button would say; for an OSGi Framework configuration without org.eclipse.osgi, which PDE adds only when it launches, atLaunch reports the resolution with it. Read-only. Without name it validates every such configuration; those the call timeout leaves no room for are listed in notValidated."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "name":       {"type":"string","description":"Name of one launch configuration. Without it, all Eclipse Application and OSGi Framework configurations are validated."},
				    "maxResults": {"type":"integer","default":50,"minimum":1,"maximum":2000,"description":"Cap on the configurations and on every list within one; each list reports its total and whether it was truncated."},
				    "refresh":    {"type":"boolean","default":true,"description":"Refresh the workspace first, so manifests edited outside the IDE are seen."}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String name = args.getString("name"); //$NON-NLS-1$
		int maxResults = args.getInt("maxResults", 50, 1, 2000); //$NON-NLS-1$
		boolean refresh = args.getBoolean("refresh", true); //$NON-NLS-1$

		List<ILaunchConfiguration> matching = new ArrayList<>();
		try {
			ILaunchManager manager = DebugPlugin.getDefault().getLaunchManager();
			for (ILaunchConfiguration configuration : manager.getLaunchConfigurations()) {
				if (name != null && !name.equals(configuration.getName())) {
					continue;
				}
				String type = configuration.getType().getIdentifier();
				if (LaunchBundles.ECLIPSE_APPLICATION.equals(type) || LaunchBundles.OSGI_FRAMEWORK.equals(type)) {
					matching.add(configuration);
				} else if (name != null) {
					return McpToolResult.error(
							"'%s' is a %s configuration; only Eclipse Application and OSGi Framework configurations have a bundle resolution to validate." //$NON-NLS-1$
									.formatted(name, configuration.getType().getName()));
				}
			}
		} catch (CoreException e) {
			throw new McpToolException("Could not read the launch configurations: " + e.getMessage(), e); //$NON-NLS-1$
		}
		if (name != null && matching.isEmpty()) {
			return McpToolResult.error(
					"There is no launch configuration named '%s'; eclipse_list_launch_configurations lists them." //$NON-NLS-1$
							.formatted(name));
		}
		matching.sort(Comparator.comparing(ILaunchConfiguration::getName));
		List<ILaunchConfiguration> selected = matching.subList(0, Math.min(maxResults, matching.size()));

		List<JsonObject> done = new CopyOnWriteArrayList<>();
		Job job = Job.create("Validate launch configurations", progress -> { //$NON-NLS-1$
			if (refresh) {
				try {
					WorkspaceSync.refresh(ResourcesPlugin.getWorkspace().getRoot(), progress);
				} catch (CoreException e) {
					return Status.error("Could not refresh the workspace", e); //$NON-NLS-1$
				}
			}
			for (ILaunchConfiguration configuration : selected) {
				if (progress.isCanceled()) {
					return Status.CANCEL_STATUS;
				}
				done.add(validate(configuration, maxResults, progress));
			}
			return Status.OK_STATUS;
		});
		job.setSystem(true);
		job.schedule();
		boolean finished;
		try {
			finished = job.join(Math.max(1, CallBudget.leftMillis()), monitor);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			job.cancel();
			return McpToolResult.error("The validation was interrupted."); //$NON-NLS-1$
		} catch (OperationCanceledException e) {
			job.cancel();
			return McpToolResult.error("The request was cancelled."); //$NON-NLS-1$
		}
		if (!finished) {
			job.cancel();
		}
		IStatus status = job.getResult();
		if (finished && status != null && status.getSeverity() == IStatus.ERROR) {
			throw new McpToolException(status.getMessage(), status.getException());
		}

		List<JsonObject> answered = List.copyOf(done);
		JsonArray configurations = new JsonArray();
		answered.forEach(configurations::add);
		JsonObject result = new JsonObject().put("configurations", configurations) //$NON-NLS-1$
				.put("total", matching.size()) //$NON-NLS-1$
				.put("truncated", matching.size() > answered.size()); //$NON-NLS-1$
		if (!finished) {
			JsonArray rest = new JsonArray();
			selected.subList(answered.size(), selected.size()).forEach(c -> rest.add(c.getName()));
			result.put("notValidated", rest) //$NON-NLS-1$
					.put("waitNote", //$NON-NLS-1$
							"The call timeout left no room for all of them. Validate the ones in notValidated one at a time with name."); //$NON-NLS-1$
		}
		TargetLoad load = TargetLoad.current();
		if (load != null && load.isRunning()) {
			result.put("targetNote", //$NON-NLS-1$
					"A target platform is still loading, so this may describe the previous one; wait with eclipse_get_target_platform."); //$NON-NLS-1$
		}
		return McpToolResult.of(result.toString());
	}

	/** One configuration that cannot be validated is reported in place of failing the others. */
	private static JsonObject validate(ILaunchConfiguration configuration, int maxResults, IProgressMonitor monitor) {
		try {
			return LaunchBundles.validate(configuration, maxResults, monitor);
		} catch (CoreException | RuntimeException | LinkageError e) {
			return new JsonObject().put("name", configuration.getName()).put("resolves", null) //$NON-NLS-1$ //$NON-NLS-2$
					.put("error", String.valueOf(e.getMessage())); //$NON-NLS-1$
		}
	}
}
