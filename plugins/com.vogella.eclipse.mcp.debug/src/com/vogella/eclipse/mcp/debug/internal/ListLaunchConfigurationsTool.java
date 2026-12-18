package com.vogella.eclipse.mcp.debug.internal;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunchConfiguration;
import org.eclipse.debug.core.ILaunchConfigurationType;
import org.eclipse.debug.core.ILaunchManager;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.LaunchAttributes;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Lists the launch configurations this IDE knows, which is what makes
 * eclipse_debug_launch usable without guessing at names.
 */
public final class ListLaunchConfigurationsTool implements IMcpTool {

	/** Attributes worth showing without dumping a configuration's whole map. */
	private static final String[] INTERESTING = { "org.eclipse.jdt.launching.PROJECT_ATTR",
			"org.eclipse.jdt.launching.MAIN_TYPE",
			"org.eclipse.jdt.launching.VM_ARGUMENTS",
			"org.eclipse.jdt.launching.PROGRAM_ARGUMENTS",
			"application", "product", "useProduct", "location", "use_default" };

	@Override
	public String getName() {
		return "eclipse_list_launch_configurations";
	}

	@Override
	public String getDescription() {
		return "Lists launch configurations (name, type, modes, storage) and launch configuration types. Read-only. launchable false with missingType means the type is not installed.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "typeFilter":     {"type":"string","description":"Type id or name substring."},
				    "nameFilter":     {"type":"string","description":"Name substring."},
				    "includeTypes":   {"type":"boolean","default":true,"description":"Also list the available types."},
				    "includeAttributes":{"type":"boolean","default":false,"description":"Include project, main type, VM arguments etc."},
				    "maxResults":     {"type":"integer","default":100,"minimum":1,"maximum":1000}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String typeFilter = lower(args.getString("typeFilter"));
		String nameFilter = lower(args.getString("nameFilter"));
		boolean withAttributes = args.getBoolean("includeAttributes", false);
		int maxResults = args.getInt("maxResults", 100, 1, 1000);
		ILaunchManager manager = DebugPlugin.getDefault().getLaunchManager();

		JsonArray configurations = new JsonArray();
		int total = 0;
		try {
			for (ILaunchConfiguration configuration : manager.getLaunchConfigurations()) {
				ILaunchConfigurationType type = configuration.getType();
				if (!matches(nameFilter, configuration.getName())
						|| !(matches(typeFilter, type.getIdentifier()) || matches(typeFilter, type.getName()))) {
					continue;
				}
				total++;
				if (configurations.size() >= maxResults) {
					continue;
				}
				configurations.add(describe(configuration, type, withAttributes));
			}
			for (MissingType missing : MissingType.scan(manager)) {
				if (!matches(nameFilter, missing.name()) || !matches(typeFilter, missing.typeId())) {
					continue;
				}
				total++;
				if (configurations.size() < maxResults) {
					configurations.add(missing.json());
				}
			}
		} catch (CoreException e) {
			return McpToolResult.error("Could not read the launch configurations: " + e.getMessage());
		}

		JsonObject result = new JsonObject().put("configurations", configurations)
				.put("total", Integer.valueOf(total))
				.put("truncated", Boolean.valueOf(total > configurations.size()));
		if (args.getBoolean("includeTypes", true)) {
			result.put("types", types(manager, typeFilter));
		}
		if (total == 0) {
			result.put("note",
					"No configuration matched. A type that exists with no configuration of it means the kind of launch is possible but nobody has set one up; an Eclipse Application has no main class, so one has to exist before eclipse_debug_launch can start it.");
		}
		return McpToolResult.of(result.toString());
	}

	private static JsonObject describe(ILaunchConfiguration configuration, ILaunchConfigurationType type,
			boolean withAttributes) throws CoreException {
		JsonObject json = new JsonObject().put("name", configuration.getName())
				.put("type", type.getIdentifier())
				.put("typeName", type.getName())
				.put("launchable", Boolean.TRUE)
				.put("modes", modes(type))
				.put("storage", configuration.isLocal() ? "workspace metadata" : "project file")
				.put("file", configuration.getFile() == null ? null
						: configuration.getFile().getFullPath().toString());
		if (configuration.getAttribute(LaunchAttributes.STARTED_BY_MCP, false)) {
			json.put("startedByMcp", Boolean.TRUE).put("note",
					"Created by this server for one of its own launches, not by the person at the IDE.");
		}
		if (withAttributes) {
			JsonObject attributes = new JsonObject();
			for (String key : INTERESTING) {
				String value = attribute(configuration, key);
				if (value != null) {
					attributes.put(key, value);
				}
			}
			json.put("attributes", attributes);
		}
		return json;
	}

	/**
	 * One attribute as text, whatever it is stored as.
	 * <p>
	 * A launch attribute is typed, and asking for the wrong type throws rather than
	 * answering null: useProduct on a PDE runtime workbench is a Boolean, and
	 * reading every attribute as a String failed the whole call over it.
	 */
	private static String attribute(ILaunchConfiguration configuration, String key) {
		try {
			return configuration.getAttribute(key, (String) null);
		} catch (CoreException e) {
			// stored under another type; fall through and try the ones that occur
		}
		try {
			return String.valueOf(configuration.getAttribute(key, false));
		} catch (CoreException e) {
			// not a boolean either
		}
		try {
			return String.valueOf(configuration.getAttribute(key, 0));
		} catch (CoreException e) {
			return null;
		}
	}

	private static JsonArray modes(ILaunchConfigurationType type) {
		JsonArray modes = new JsonArray();
		for (String mode : List.of(ILaunchManager.RUN_MODE, ILaunchManager.DEBUG_MODE,
				ILaunchManager.PROFILE_MODE)) {
			if (type.supportsMode(mode)) {
				modes.add(mode);
			}
		}
		return modes;
	}

	/** What this IDE can launch at all, which a missing configuration does not answer. */
	private static JsonArray types(ILaunchManager manager, String typeFilter) {
		JsonArray types = new JsonArray();
		for (ILaunchConfigurationType type : manager.getLaunchConfigurationTypes()) {
			if (!type.isPublic() || !(matches(typeFilter, type.getIdentifier()) || matches(typeFilter, type.getName()))) {
				continue;
			}
			types.add(new JsonObject().put("id", type.getIdentifier())
					.put("name", type.getName())
					.put("modes", modes(type)));
		}
		return types;
	}

	private static boolean matches(String filter, String value) {
		return filter == null || (value != null && value.toLowerCase(Locale.ROOT).contains(filter));
	}

	private static String lower(String value) {
		return value == null ? null : value.toLowerCase(Locale.ROOT);
	}
}
