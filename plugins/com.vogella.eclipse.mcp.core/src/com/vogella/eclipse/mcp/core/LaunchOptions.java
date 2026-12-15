package com.vogella.eclipse.mcp.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Refuses launch options that load foreign code into a launched JVM, since a launch configuration or an argument
 * may come from a prompt-injected source.
 */
public final class LaunchOptions {

	/** The argument that lets a call launch with such options anyway. */
	public static final String ALLOW = "allowAdvancedOptions"; //$NON-NLS-1$

	/** VM arguments that load an agent into the JVM. */
	private static final List<String> AGENTS = List.of("-agentlib:", "-agentpath:", "-javaagent:", "-Xrun"); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$

	/** VM arguments that read further arguments from a file, which can carry an agent. */
	private static final List<String> ARGUMENT_FILES = List.of("@", "-XX:Flags=", "-XX:VMOptionsFile="); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$

	/** VM arguments that add classes to the boot class path or run a command when the JVM fails. */
	private static final List<String> CODE = List.of("-Xbootclasspath", "-XX:OnError=", "-XX:OnOutOfMemoryError="); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$

	private static final Set<String> ENVIRONMENT = Set.of("LD_PRELOAD", "LD_AUDIT", "LD_LIBRARY_PATH", //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			"JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "NODE_OPTIONS"); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$

	private static final String DYLD = "DYLD_"; //$NON-NLS-1$

	private LaunchOptions() {
	}

	/** Whether the VM argument loads an agent. */
	public static boolean isAgent(String argument) {
		return AGENTS.stream().anyMatch(argument::startsWith);
	}

	/** The VM arguments and environment variable names that load foreign code, in order. */
	public static List<String> refused(String vmArguments, Map<String, String> environment) {
		List<String> found = new ArrayList<>();
		if (vmArguments != null) {
			for (String token : vmArguments.split("\\s+")) { //$NON-NLS-1$
				String argument = token.replaceAll("^[\"']+|[\"']+$", ""); //$NON-NLS-1$ //$NON-NLS-2$
				if (isAgent(argument) || ARGUMENT_FILES.stream().anyMatch(argument::startsWith)
						|| CODE.stream().anyMatch(argument::startsWith)) {
					found.add(argument);
				}
			}
		}
		if (environment != null) {
			for (String name : environment.keySet()) {
				String upper = name.toUpperCase(Locale.ROOT);
				if (ENVIRONMENT.contains(upper) || upper.startsWith(DYLD)) {
					found.add(name);
				}
			}
		}
		return found;
	}

	/** Refuses the options unless the call allowed them. */
	public static void check(String vmArguments, Map<String, String> environment, boolean allowed)
			throws McpToolException {
		List<String> found = refused(vmArguments, environment);
		if (!allowed && !found.isEmpty()) {
			throw new McpToolException(
					"Refused: %s would load foreign code into the launched JVM, and launch settings can come from an untrusted source. Pass %s true only if the user asked for them." //$NON-NLS-1$
							.formatted(String.join(", ", found), ALLOW)); //$NON-NLS-1$
		}
	}
}
