package com.vogella.eclipse.mcp.core;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IConfigurationElement;
import org.eclipse.core.runtime.IExtensionRegistry;
import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.Platform;

/**
 * The tools contributed through the {@code com.vogella.eclipse.mcp.core.tools} extension
 * point, instantiated on first access.
 */
public final class McpToolRegistry {

	public static final String EXTENSION_POINT_ID = "com.vogella.eclipse.mcp.core.tools"; //$NON-NLS-1$

	private static final String ATTRIBUTE_CLASS = "class"; //$NON-NLS-1$

	private static final String ATTRIBUTE_PRIORITY = "priority"; //$NON-NLS-1$

	private static final String ATTRIBUTE_TOOL_SET = "toolSet"; //$NON-NLS-1$

	private static final McpToolRegistry INSTANCE = new McpToolRegistry();

	private Map<String, IMcpTool> tools;

	private final Map<String, Set<String>> toolSets = new HashMap<>();

	private final Map<String, McpToolAnnotations> annotations = new HashMap<>();

	private McpToolRegistry() {
	}

	public static McpToolRegistry getInstance() {
		return INSTANCE;
	}

	/** All contributed tools, ordered by name. */
	public synchronized Collection<IMcpTool> getTools() {
		return List.copyOf(load().values());
	}

	public synchronized Optional<IMcpTool> findTool(String name) {
		return Optional.ofNullable(load().get(name));
	}

	/** The tool sets the named tool belongs to, empty for a tool that is in none. */
	public synchronized Set<String> getToolSets(String name) {
		load();
		return toolSets.getOrDefault(name, Set.of());
	}

	/** What the named tool does to its environment, as its winning contribution declares it. */
	public synchronized Optional<McpToolAnnotations> getAnnotations(String name) {
		load();
		return Optional.ofNullable(annotations.get(name));
	}

	/** Every tool set a contribution names, read without creating any tool. */
	public static SortedSet<String> declaredToolSets() {
		SortedSet<String> declared = new TreeSet<>();
		IExtensionRegistry registry = Platform.getExtensionRegistry();
		if (registry != null) {
			for (IConfigurationElement element : registry.getConfigurationElementsFor(EXTENSION_POINT_ID)) {
				declared.addAll(toolSetsOf(element));
			}
		}
		return declared;
	}

	/** Drops the cached tools so that the next access reads the extension registry again. */
	public synchronized void reset() {
		tools = null;
	}

	private Map<String, IMcpTool> load() {
		if (tools != null) {
			return tools;
		}
		Map<String, IMcpTool> discovered = new TreeMap<>();
		Map<String, Integer> priorities = new HashMap<>();
		Map<String, Integer> toolSetPriorities = new HashMap<>();
		toolSets.clear();
		annotations.clear();
		IExtensionRegistry registry = Platform.getExtensionRegistry();
		if (registry == null) {
			ILog.get().warn("No extension registry available, no MCP tools contributed"); //$NON-NLS-1$
			tools = new LinkedHashMap<>();
			return tools;
		}
		for (IConfigurationElement element : registry.getConfigurationElementsFor(EXTENSION_POINT_ID)) {
			String contributor = element.getContributor().getName();
			try {
				Object extension = element.createExecutableExtension(ATTRIBUTE_CLASS);
				if (!(extension instanceof IMcpTool tool)) {
					ILog.get().error("Tool contributed by %s does not implement IMcpTool".formatted(contributor)); //$NON-NLS-1$
					continue;
				}
				String name = tool.getName();
				if (name == null || name.isBlank()) {
					ILog.get().error("Tool contributed by %s has no name".formatted(contributor)); //$NON-NLS-1$
					continue;
				}
				int priority = priorityOf(element);
				Set<String> sets = toolSetsOf(element);
				// from the highest priority that names any, so a replacement stays where the replaced tool was
				if (!sets.isEmpty() && priority > toolSetPriorities.getOrDefault(name, Integer.MIN_VALUE)) {
					toolSets.put(name, sets);
					toolSetPriorities.put(name, Integer.valueOf(priority));
				}
				Integer previous = priorities.get(name);
				if (previous == null || priority > previous.intValue()) {
					IMcpTool replaced = discovered.put(name, tool);
					priorities.put(name, Integer.valueOf(priority));
					// never inherited: a replacement may do more than the tool it replaces
					McpToolAnnotations.of(element).ifPresentOrElse(declared -> annotations.put(name, declared),
							() -> annotations.remove(name));
					if (replaced != null) {
						McpLog.info(McpToolRegistry.class, "MCP tool '%s' of %s replaces %s, which has a lower priority".formatted(name, //$NON-NLS-1$
								tool.getClass().getName(), replaced.getClass().getName()));
					}
				} else if (priority < previous.intValue()) {
					McpLog.info(McpToolRegistry.class, "MCP tool '%s' of %s is replaced by %s, which has a higher priority".formatted(name, //$NON-NLS-1$
							tool.getClass().getName(), discovered.get(name).getClass().getName()));
				} else if (priority == previous.intValue()) {
					ILog.get().error("Duplicate MCP tool name '%s' contributed by %s, ignoring it".formatted(name, //$NON-NLS-1$
							contributor));
				}
			} catch (CoreException e) {
				ILog.get().error("Could not create MCP tool contributed by %s".formatted(contributor), e); //$NON-NLS-1$
			}
		}
		tools = discovered;
		return tools;
	}

	private static Set<String> toolSetsOf(IConfigurationElement element) {
		String value = element.getAttribute(ATTRIBUTE_TOOL_SET);
		if (value == null) {
			return Set.of();
		}
		return Set.copyOf(Arrays.stream(value.split(",")).map(set -> set.strip().toLowerCase(Locale.ROOT)).filter(set -> !set.isEmpty()).toList()); //$NON-NLS-1$
	}

	/** The priority a contribution declares, 0 when it declares none or one that is not a number. */
	private static int priorityOf(IConfigurationElement element) {
		String value = element.getAttribute(ATTRIBUTE_PRIORITY);
		if (value == null || value.isBlank()) {
			return 0;
		}
		try {
			return Integer.parseInt(value.trim());
		} catch (NumberFormatException e) {
			ILog.get().warn("Tool contributed by %s has a priority that is not a number: %s" //$NON-NLS-1$
					.formatted(element.getContributor().getName(), value));
			return 0;
		}
	}
}
