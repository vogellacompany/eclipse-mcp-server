package com.vogella.eclipse.mcp.debug.internal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.resources.IContainer;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunchConfiguration;
import org.eclipse.debug.core.ILaunchConfigurationType;
import org.eclipse.debug.core.ILaunchConfigurationWorkingCopy;
import org.eclipse.debug.core.ILaunchManager;
import org.eclipse.jdt.launching.IJavaLaunchConfigurationConstants;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.LaunchOptions;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Creates or updates a saved launch configuration, so eclipse_debug_launch can start it by name.
 */
public final class SaveLaunchConfigurationTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_save_launch_configuration"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "CREATES OR UPDATES A SAVED LAUNCH CONFIGURATION; DRY RUN unless dryRun is false. Only passed attributes change; environment is merged. A new one defaults to Java Application. Without storage, the one configuration of this name is updated wherever it is stored."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "name":              {"type":"string"},
				    "type":              {"type":"string","description":"Launch configuration type id; defaults to the existing one, else Java Application."},
				    "project":           {"type":"string","description":"Project the program runs in; with storage 'project' also the one holding the .launch file."},
				    "mainType":          {"type":"string","description":"Fully qualified main class."},
				    "vmArguments":       {"type":"string"},
				    "programArguments":  {"type":"string"},
				    "environment":       {"type":"object","additionalProperties":{"type":"string"},"description":"Environment variables, merged."},
				    "classpathProvider": {"type":"string","description":"Classpath provider id."},
				    "attributes":        {"type":"object","description":"Other attributes by key: string, boolean, int, string array (list or set) or string map."},
				    "stringSets":        {"type":"object","additionalProperties":{"type":"array","items":{"type":"string"}},"description":"Attributes stored as string sets."},
				    "removeAttributes":  {"type":"array","items":{"type":"string"},"description":"Attribute keys to remove."},
				    "storage":           {"type":"string","enum":["workspace","project"],"description":"'project' writes a .launch file into project. Without it the one configuration of this name is updated wherever it is stored, and a new one goes to the workspace."},
				    "dryRun":            {"type":"boolean","default":true},
				    "allowTypeChange":   {"type":"boolean","default":false,"description":"Replace a same-named configuration of another type."},
				    "allowAdvancedOptions":{"type":"boolean","default":false,"description":"Permit agents, argument files and code-loading environment variables; only when the user asked for them."}
				  },
				  "required": ["name"],
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String name = args.getString("name"); //$NON-NLS-1$
		if (name == null || name.isBlank()) {
			throw new McpToolException(ToolErrors.missingArgumentMessage("name")); //$NON-NLS-1$
		}
		boolean dryRun = args.getBoolean("dryRun", true); //$NON-NLS-1$
		String storage = args.getString("storage"); //$NON-NLS-1$
		if (storage != null && !"workspace".equals(storage) && !"project".equals(storage)) { //$NON-NLS-1$ //$NON-NLS-2$
			throw new McpToolException("storage must be 'workspace' or 'project'."); //$NON-NLS-1$
		}
		boolean inProject = "project".equals(storage); //$NON-NLS-1$
		String projectName = args.getString("project"); //$NON-NLS-1$
		ILaunchManager manager = DebugPlugin.getDefault().getLaunchManager();
		IProject project = null;
		if (projectName != null) {
			project = ResourcesPlugin.getWorkspace().getRoot().getProject(projectName);
			if (!project.isAccessible()) {
				throw new McpToolException(ToolErrors.noOpenProjectMessage(projectName));
			}
		}
		if (inProject && project == null) {
			throw new McpToolException("storage 'project' needs 'project'."); //$NON-NLS-1$
		}
		try {
			ILaunchConfiguration existing = storage != null ? find(manager, name, project, inProject)
					: onlyOneNamed(manager, name);
			IContainer container = inProject ? project : null;
			if (storage == null && existing != null && existing.getFile() != null) {
				inProject = true;
				container = existing.getFile().getParent();
			}
			String typeId = args.getString("type", existing != null ? existing.getType().getIdentifier() //$NON-NLS-1$
					: IJavaLaunchConfigurationConstants.ID_JAVA_APPLICATION);
			ILaunchConfigurationType type = manager.getLaunchConfigurationType(typeId);
			if (type == null) {
				throw new McpToolException("No launch configuration type '%s' is installed.".formatted(typeId)); //$NON-NLS-1$
			}
			if (existing != null && !args.getBoolean("allowTypeChange", false) //$NON-NLS-1$
					&& !existing.getType().getIdentifier().equals(typeId)) {
				throw new McpToolException(("A configuration named '%s' exists with type %s. Pass allowTypeChange true to replace it.") //$NON-NLS-1$
						.formatted(name, existing.getType().getIdentifier()));
			}
			boolean update = existing != null && existing.getType().getIdentifier().equals(typeId);
			ILaunchConfigurationWorkingCopy copy;
			if (update) {
				copy = existing.getWorkingCopy();
			} else {
				copy = type.newInstance(container, name);
			}
			Map<String, Object> before = new LinkedHashMap<>(copy.getAttributes());
			Map<String, Object> set = new LinkedHashMap<>();
			put(copy, set, IJavaLaunchConfigurationConstants.ATTR_PROJECT_NAME, projectName);
			put(copy, set, IJavaLaunchConfigurationConstants.ATTR_MAIN_TYPE_NAME, args.getString("mainType")); //$NON-NLS-1$
			put(copy, set, IJavaLaunchConfigurationConstants.ATTR_VM_ARGUMENTS, args.getString("vmArguments")); //$NON-NLS-1$
			put(copy, set, IJavaLaunchConfigurationConstants.ATTR_PROGRAM_ARGUMENTS, args.getString("programArguments")); //$NON-NLS-1$
			put(copy, set, IJavaLaunchConfigurationConstants.ATTR_CLASSPATH_PROVIDER, args.getString("classpathProvider")); //$NON-NLS-1$
			if (arguments.get("environment") instanceof Map<?, ?> extra && !extra.isEmpty()) { //$NON-NLS-1$
				Map<String, String> merged = new LinkedHashMap<>(
						copy.getAttribute(ILaunchManager.ATTR_ENVIRONMENT_VARIABLES, Map.<String, String>of()));
				extra.forEach((key, value) -> merged.put(String.valueOf(key), String.valueOf(value)));
				copy.setAttribute(ILaunchManager.ATTR_ENVIRONMENT_VARIABLES, merged);
				copy.setAttribute(ILaunchManager.ATTR_APPEND_ENVIRONMENT_VARIABLES, true);
				set.put(ILaunchManager.ATTR_ENVIRONMENT_VARIABLES, merged);
			}
			AttributeChanges changes = AttributeChanges.of(arguments, before);
			Set<String> clash = new LinkedHashSet<>(set.keySet());
			clash.retainAll(changes.keys());
			if (!clash.isEmpty()) {
				throw new McpToolException("Given both as a named argument and as an attribute: %s".formatted(clash)); //$NON-NLS-1$
			}
			changes.values().forEach((key, value) -> {
				setAny(copy, key, value);
				set.put(key, value);
			});
			JsonArray removed = new JsonArray();
			for (String key : changes.removals()) {
				if (before.containsKey(key)) {
					copy.removeAttribute(key);
					removed.add(key);
				}
			}
			String vmArguments = copy.getAttribute(IJavaLaunchConfigurationConstants.ATTR_VM_ARGUMENTS, (String) null);
			Map<String, String> environment = copy.getAttribute(ILaunchManager.ATTR_ENVIRONMENT_VARIABLES,
					Map.<String, String>of());
			// what the configuration already holds is the user's; only what this call changes is checked
			LaunchOptions.check(
					java.util.Objects.equals(vmArguments, before.get(IJavaLaunchConfigurationConstants.ATTR_VM_ARGUMENTS))
							? null : vmArguments,
					environment.equals(before.get(ILaunchManager.ATTR_ENVIRONMENT_VARIABLES)) ? null : environment,
					args.getBoolean(LaunchOptions.ALLOW, false));
			JsonObject attributes = new JsonObject();
			set.forEach((key, value) -> attributes.put(key, AttributeChanges.json(value)));
			JsonObject previous = new JsonObject();
			before.forEach((key, value) -> {
				if (changes.keys().contains(key) || (set.containsKey(key) && !value.equals(set.get(key)))) {
					previous.put(key, AttributeChanges.json(value));
				}
			});
			JsonObject json = new JsonObject().put("name", name).put("type", typeId) //$NON-NLS-1$ //$NON-NLS-2$
					.put("storage", inProject ? "project" : "workspace") //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
					.put("action", update ? "update" : existing != null ? "replace" : "create") //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$
					.put("attributes", attributes) //$NON-NLS-1$
					.put("removed", removed) //$NON-NLS-1$
					.put("previous", previous) //$NON-NLS-1$
					.put("dryRun", Boolean.valueOf(dryRun)); //$NON-NLS-1$
			String elsewhere = elsewhere(manager, name, existing);
			if (elsewhere != null) {
				json.put("warning", elsewhere); //$NON-NLS-1$
			}
			if (dryRun) {
				return McpToolResult.of(json.put("note", "Nothing was written. Pass dryRun false to save.").toString()); //$NON-NLS-1$ //$NON-NLS-2$
			}
			if (existing != null && !update) {
				existing.delete();
			}
			ILaunchConfiguration saved = copy.doSave();
			json.put("saved", Boolean.TRUE).put("file", //$NON-NLS-1$ //$NON-NLS-2$
					saved.getFile() == null ? null : saved.getFile().getFullPath().toString());
			return McpToolResult.of(json.toString());
		} catch (CoreException e) {
			throw new McpToolException("Could not save the launch configuration: %s".formatted(e.getMessage()), e); //$NON-NLS-1$
		}
	}

	private static void put(ILaunchConfigurationWorkingCopy copy, Map<String, Object> set, String key, String value) {
		if (value != null) {
			copy.setAttribute(key, value);
			set.put(key, value);
		}
	}

	/** Stores a value {@link AttributeChanges} has already checked. */
	@SuppressWarnings("unchecked")
	private static void setAny(ILaunchConfigurationWorkingCopy copy, String key, Object value) {
		switch (value) {
		case String string -> copy.setAttribute(key, string);
		case Boolean bool -> copy.setAttribute(key, bool.booleanValue());
		case Integer number -> copy.setAttribute(key, number.intValue());
		case List<?> list -> copy.setAttribute(key, (List<String>) list);
		case Set<?> items -> copy.setAttribute(key, (Set<String>) items);
		default -> copy.setAttribute(key, (Map<String, String>) value);
		}
	}

	private static String elsewhere(ILaunchManager manager, String name, ILaunchConfiguration target)
			throws CoreException {
		for (ILaunchConfiguration candidate : manager.getLaunchConfigurations()) {
			if (candidate.getName().equals(name) && !candidate.equals(target)) {
				return "Another launch configuration named '%s' is stored elsewhere, so launching by name needs 'project' to tell them apart." //$NON-NLS-1$
						.formatted(name);
			}
		}
		return null;
	}

	/** The configuration of this name in any storage, refusing when several share it. */
	private static ILaunchConfiguration onlyOneNamed(ILaunchManager manager, String name)
			throws CoreException, McpToolException {
		List<ILaunchConfiguration> matches = new ArrayList<>();
		for (ILaunchConfiguration candidate : manager.getLaunchConfigurations()) {
			if (candidate.getName().equals(name)) {
				matches.add(candidate);
			}
		}
		if (matches.size() > 1) {
			List<String> places = new ArrayList<>();
			for (ILaunchConfiguration match : matches) {
				places.add(match.getFile() == null ? "workspace" : match.getFile().getFullPath().toString()); //$NON-NLS-1$
			}
			throw new McpToolException("%d launch configurations are named '%s' (%s). Pass storage, and project for one stored in a project." //$NON-NLS-1$
					.formatted(Integer.valueOf(matches.size()), name, String.join(", ", places))); //$NON-NLS-1$
		}
		return matches.isEmpty() ? null : matches.get(0);
	}

	/** The configuration of this name in the target storage, so a same-named one elsewhere is left alone. */
	private static ILaunchConfiguration find(ILaunchManager manager, String name, IProject project, boolean inProject)
			throws CoreException {
		List<ILaunchConfiguration> matches = new ArrayList<>();
		for (ILaunchConfiguration candidate : manager.getLaunchConfigurations()) {
			if (!candidate.getName().equals(name)) {
				continue;
			}
			boolean same = inProject ? candidate.getFile() != null && candidate.getFile().getProject().equals(project)
					: candidate.isLocal();
			if (same) {
				matches.add(candidate);
			}
		}
		return matches.isEmpty() ? null : matches.get(0);
	}
}
