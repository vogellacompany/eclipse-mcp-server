package com.vogella.eclipse.mcp.pde.internal;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Writes a bundle graph as a Mermaid flowchart. Solid arrows are Require-Bundle,
 * dotted arrows Import-Package and thick arrows Fragment-Host; bundles in a cycle
 * are marked. Labels drop the dotted prefix that all selected bundles share.
 */
final class BundleGraphMermaid {

	/** One arrow; {@code label} may be null. */
	record Arrow(String from, String to, String kind, String label) {
	}

	private BundleGraphMermaid() {
	}

	static String render(Collection<String> selected, List<Arrow> arrows, Set<String> inCycle, boolean truncated) {
		String prefix = commonPrefix(selected);
		Map<String, String> ids = new LinkedHashMap<>();
		StringBuilder out = new StringBuilder("flowchart TB\n");
		out.append("  %% solid = Require-Bundle, dotted = Import-Package, thick = Fragment-Host\n");
		if (!prefix.isEmpty()) {
			out.append("  %% bundle names without the prefix ").append(prefix).append('\n');
		}
		if (truncated) {
			out.append("  %% truncated: raise maxResults for every edge\n");
		}
		for (String name : selected) {
			node(out, ids, name, prefix, selected);
		}
		for (Arrow arrow : arrows) {
			node(out, ids, arrow.to(), prefix, selected);
		}
		for (Arrow arrow : arrows) {
			String line = switch (arrow.kind()) {
			case "import" -> "-.->";
			case "fragmentHost" -> "==>";
			default -> "-->";
			};
			out.append("  ").append(ids.get(arrow.from())).append(' ').append(line);
			if (arrow.label() != null && !arrow.label().isEmpty()) {
				out.append("|\"").append(escape(arrow.label())).append("\"|");
			}
			out.append(' ').append(ids.get(arrow.to())).append('\n');
		}
		StringBuilder external = new StringBuilder();
		StringBuilder cycle = new StringBuilder();
		ids.forEach((name, id) -> {
			if (!selected.contains(name)) {
				external.append(external.isEmpty() ? "" : ",").append(id);
			} else if (inCycle.contains(name)) {
				cycle.append(cycle.isEmpty() ? "" : ",").append(id);
			}
		});
		if (!external.isEmpty()) {
			out.append("  classDef external fill:#fff,stroke:#999,color:#666,stroke-dasharray:3 3\n");
			out.append("  class ").append(external).append(" external\n");
		}
		if (!cycle.isEmpty()) {
			out.append("  classDef cycle fill:#fde8e8,stroke:#c62828,color:#5a0d0d\n");
			out.append("  class ").append(cycle).append(" cycle\n");
		}
		return out.toString();
	}

	/** The label of an Import-Package arrow: the package relative to its exporter, or a count. */
	static String importLabel(Collection<String> packages, String exporter) {
		if (packages == null || packages.isEmpty()) {
			return null;
		}
		if (packages.size() > 1) {
			return packages.size() + " packages";
		}
		String name = packages.iterator().next();
		return name.startsWith(exporter + '.') ? name.substring(exporter.length() + 1) : name;
	}

	private static void node(StringBuilder out, Map<String, String> ids, String name, String prefix,
			Collection<String> selected) {
		if (ids.containsKey(name)) {
			return;
		}
		String id = "b" + ids.size();
		ids.put(name, id);
		String label = selected.contains(name) && name.startsWith(prefix) ? name.substring(prefix.length()) : name;
		out.append("  ").append(id).append("[\"").append(escape(label)).append("\"]\n");
	}

	/** The longest dotted prefix, ending in a dot, that every name shares and that leaves each a name. */
	static String commonPrefix(Collection<String> names) {
		if (names.size() < 2) {
			return "";
		}
		String prefix = null;
		for (String name : names) {
			if (prefix == null) {
				int dot = name.lastIndexOf('.');
				prefix = dot < 0 ? "" : name.substring(0, dot + 1);
			}
			while (!prefix.isEmpty() && !(name.startsWith(prefix) && name.length() > prefix.length())) {
				int dot = prefix.lastIndexOf('.', prefix.length() - 2);
				prefix = dot < 0 ? "" : prefix.substring(0, dot + 1);
			}
		}
		return prefix;
	}

	private static String escape(String text) {
		return text.replace("\"", "#quot;");
	}
}
