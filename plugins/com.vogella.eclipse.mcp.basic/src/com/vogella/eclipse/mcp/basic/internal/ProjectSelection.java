package com.vogella.eclipse.mcp.basic.internal;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.resources.IProject;

import com.vogella.eclipse.mcp.core.ToolArguments;

/**
 * Helpers shared by the tools that select projects by name.
 */
final class ProjectSelection {

	private ProjectSelection() {
	}

	/** The trimmed, non-blank entries of the {@code projects} argument, in order and without duplicates. */
	static Set<String> names(Map<String, Object> arguments) {
		return new LinkedHashSet<>(ToolArguments.of(arguments).getStrings("projects"));
	}

	/** The {@code project} argument and the {@code projects}, without duplicates. */
	static List<String> named(Map<String, Object> arguments) {
		Set<String> names = new LinkedHashSet<>();
		String single = ToolArguments.of(arguments).getString("project");
		if (single != null) {
			names.add(single);
		}
		names.addAll(names(arguments));
		return List.copyOf(names);
	}

	/** Open projects that reference this one and are not in {@code leaving}. */
	static List<String> blockingDependents(IProject project, Set<String> leaving) {
		List<String> blocking = new ArrayList<>();
		for (IProject referencing : project.getReferencingProjects()) {
			if (!leaving.contains(referencing.getName())) {
				blocking.add(referencing.getName());
			}
		}
		return blocking;
	}
}
