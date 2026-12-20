package com.vogella.eclipse.mcp.pde.internal;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.eclipse.core.resources.IResource;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.osgi.service.resolver.BaseDescription;
import org.eclipse.osgi.service.resolver.BundleDescription;
import org.eclipse.osgi.service.resolver.BundleSpecification;
import org.eclipse.osgi.service.resolver.ExportPackageDescription;
import org.eclipse.osgi.service.resolver.HostSpecification;
import org.eclipse.osgi.service.resolver.ImportPackageSpecification;
import org.eclipse.pde.core.plugin.IPluginModelBase;
import org.eclipse.pde.core.plugin.PluginRegistry;
import org.osgi.framework.Constants;

import com.vogella.eclipse.mcp.core.Globs;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reports the declared dependency graph between workspace bundles: Require-Bundle,
 * Import-Package and Fragment-Host edges, layers, cycles and x-friends grants.
 */
public final class GetBundleGraphTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_get_bundle_graph"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Reports the declared dependency graph between workspace bundles from their manifests: Require-Bundle, Import-Package (by exporter) and Fragment-Host edges, layers, bundle cycles and which bundles x-friends exports admit, optionally also as a Mermaid flowchart. Read-only. For type-level use see eclipse_find_references."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "namePattern":     {"type":"string","description":"Glob over symbolic names of the bundles to include, e.g. com.acme.*; default every workspace bundle."},
				    "exclude":         {"type":"string","description":"Glob of symbolic names to drop, e.g. *.tests."},
				    "includeExternal": {"type":"boolean","default":false,"description":"Also list edges to bundles outside the selection."},
				    "maxResults":      {"type":"integer","default":500,"minimum":1,"maximum":5000,"description":"Edges listed."},
				    "mermaid":         {"type":"boolean","default":false,"description":"Also return the graph as a Mermaid flowchart in 'mermaid': the selected bundles and the hosts of their fragments, plus every edge to bundles outside the selection when includeExternal is set."}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		Pattern include = Globs.compile(args.getString("namePattern")); //$NON-NLS-1$
		Pattern exclude = Globs.compile(args.getString("exclude")); //$NON-NLS-1$
		boolean includeExternal = args.getBoolean("includeExternal", false); //$NON-NLS-1$
		int maxResults = args.getInt("maxResults", 500, 1, 5000); //$NON-NLS-1$
		boolean mermaid = args.getBoolean("mermaid", false); //$NON-NLS-1$

		Map<String, IPluginModelBase> selected = new TreeMap<>();
		for (IPluginModelBase model : PluginRegistry.getWorkspaceModels()) {
			BundleDescription description = model.getBundleDescription();
			String name = description == null ? null : description.getSymbolicName();
			if (name == null || (include != null && !include.matcher(name).matches())
					|| (exclude != null && exclude.matcher(name).matches())) {
				continue;
			}
			selected.put(name, model);
		}
		if (selected.isEmpty()) {
			return McpToolResult.error("No workspace bundle matches. eclipse_get_bundle_info with workspaceOnly lists them."); //$NON-NLS-1$
		}

		Map<String, String> exporters = new HashMap<>();
		for (IPluginModelBase model : selected.values()) {
			BundleDescription description = model.getBundleDescription();
			for (ExportPackageDescription export : description.getExportPackages()) {
				exporters.putIfAbsent(export.getName(), description.getSymbolicName());
			}
		}

		if (monitor.isCanceled()) {
			return McpToolResult.error("The request was cancelled."); //$NON-NLS-1$
		}
		List<Edge> edges = edges(selected, exporters);
		JsonArray grants = friendGrants(selected, includeExternal);
		Map<String, Integer> external = new TreeMap<>();
		Map<String, Set<String>> internal = new TreeMap<>();
		for (String name : selected.keySet()) {
			internal.put(name, new TreeSet<>());
		}
		List<Edge> listed = new ArrayList<>();
		for (Edge edge : edges) {
			boolean inside = selected.containsKey(edge.to);
			if (inside) {
				internal.get(edge.from).add(edge.to);
			} else {
				external.merge(edge.from, Integer.valueOf(1), Integer::sum);
			}
			if (inside || includeExternal) {
				listed.add(edge);
			}
		}

		List<List<String>> components = stronglyConnected(internal);
		Map<String, Integer> componentOf = new HashMap<>();
		for (int i = 0; i < components.size(); i++) {
			for (String name : components.get(i)) {
				componentOf.put(name, Integer.valueOf(i));
			}
		}
		Map<String, Integer> layers = layers(internal, components, componentOf);

		JsonArray bundles = new JsonArray();
		for (Map.Entry<String, IPluginModelBase> entry : selected.entrySet()) {
			String name = entry.getKey();
			bundles.add(describe(entry.getValue(), layers.get(name), internal.get(name),
					external.getOrDefault(name, Integer.valueOf(0))));
		}

		JsonArray cycles = new JsonArray();
		for (List<String> component : components) {
			if (component.size() > 1) {
				cycles.add(array(new TreeSet<>(component)));
			}
		}

		JsonArray edgeArray = new JsonArray();
		for (Edge edge : listed) {
			if (edgeArray.size() >= maxResults) {
				break;
			}
			edgeArray.add(edge.json());
		}

		JsonObject result = new JsonObject().put("bundleCount", selected.size()) //$NON-NLS-1$
				.put("bundles", bundles) //$NON-NLS-1$
				.put("edgeCount", listed.size()) //$NON-NLS-1$
				.put("truncated", listed.size() > edgeArray.size()) //$NON-NLS-1$
				.put("edges", edgeArray) //$NON-NLS-1$
				.put("cycles", cycles) //$NON-NLS-1$
				.put("friendGrants", grants); //$NON-NLS-1$
		if (mermaid) {
			result.put("mermaid", mermaid(selected.keySet(), edges, components, includeExternal, maxResults)); //$NON-NLS-1$
		}
		if (cycles.size() > 0) {
			result.put("note", "Bundles in a cycle share a layer; an optional edge counts as a dependency."); //$NON-NLS-1$ //$NON-NLS-2$
		}
		return McpToolResult.of(result.toString());
	}

	private static String mermaid(Set<String> selected, List<Edge> edges, List<List<String>> components,
			boolean includeExternal, int maxResults) {
		Set<String> inCycle = new TreeSet<>();
		for (List<String> component : components) {
			if (component.size() > 1) {
				inCycle.addAll(component);
			}
		}
		List<BundleGraphMermaid.Arrow> arrows = new ArrayList<>();
		boolean truncated = false;
		for (Edge edge : edges) {
			if (!includeExternal && !selected.contains(edge.to) && !"fragmentHost".equals(edge.kind)) { //$NON-NLS-1$
				continue;
			}
			if (arrows.size() >= maxResults) {
				truncated = true;
				break;
			}
			String label = "import".equals(edge.kind) ? BundleGraphMermaid.importLabel(edge.packages, edge.to) //$NON-NLS-1$
					: edge.optional ? "optional" : null; //$NON-NLS-1$
			arrows.add(new BundleGraphMermaid.Arrow(edge.from, edge.to, edge.kind, label));
		}
		return BundleGraphMermaid.render(selected, arrows, inCycle, truncated);
	}

	private static List<Edge> edges(Map<String, IPluginModelBase> selected, Map<String, String> exporters) {
		List<Edge> edges = new ArrayList<>();
		for (IPluginModelBase model : selected.values()) {
			BundleDescription description = model.getBundleDescription();
			String from = description.getSymbolicName();
			HostSpecification host = description.getHost();
			if (host != null) {
				edges.add(new Edge(from, target(host.getSupplier(), host.getName()), "fragmentHost", null, false, //$NON-NLS-1$
						false, host.isResolved()));
			}
			for (BundleSpecification spec : description.getRequiredBundles()) {
				edges.add(new Edge(from, target(spec.getSupplier(), spec.getName()), "require", null, //$NON-NLS-1$
						spec.isOptional(), spec.isExported(), spec.isResolved()));
			}
			Map<String, Edge> imports = new LinkedHashMap<>();
			for (ImportPackageSpecification spec : description.getImportPackages()) {
				String to = spec.getSupplier() instanceof ExportPackageDescription export && export.getExporter() != null
						? export.getExporter().getSymbolicName()
						: exporters.get(spec.getName());
				if (to == null || to.equals(from)) {
					continue;
				}
				boolean optional = ImportPackageSpecification.RESOLUTION_OPTIONAL
						.equals(spec.getDirective(Constants.RESOLUTION_DIRECTIVE));
				Edge edge = imports.computeIfAbsent(to,
						key -> new Edge(from, key, "import", new TreeSet<>(), true, false, true)); //$NON-NLS-1$
				edge.packages.add(spec.getName());
				edge.optional &= optional;
				edge.resolved &= spec.isResolved();
			}
			edges.addAll(imports.values());
		}
		return edges;
	}

	private static JsonArray friendGrants(Map<String, IPluginModelBase> selected, boolean includeExternal) {
		JsonArray grants = new JsonArray();
		for (IPluginModelBase model : selected.values()) {
			BundleDescription description = model.getBundleDescription();
			for (ExportPackageDescription export : description.getExportPackages()) {
				Object friendly = export.getDirective("x-friends"); //$NON-NLS-1$
				if (friendly == null) {
					continue;
				}
				for (Object friend : friendly instanceof Object[] many ? many : new Object[] { friendly }) {
					String name = String.valueOf(friend);
					if (includeExternal || selected.containsKey(name)) {
						grants.add(new JsonObject().put("exporter", description.getSymbolicName()) //$NON-NLS-1$
								.put("package", export.getName()).put("friend", name)); //$NON-NLS-1$ //$NON-NLS-2$
					}
				}
			}
		}
		return grants;
	}

	private static JsonObject describe(IPluginModelBase model, Integer layer, Set<String> dependsOn,
			Integer externalEdges) {
		BundleDescription description = model.getBundleDescription();
		IResource resource = model.getUnderlyingResource();
		int publicExports = 0;
		int internalExports = 0;
		int friendExports = 0;
		for (ExportPackageDescription export : description.getExportPackages()) {
			if (export.getDirective("x-friends") != null) { //$NON-NLS-1$
				friendExports++;
			} else if (Boolean.parseBoolean(String.valueOf(export.getDirective("x-internal")))) { //$NON-NLS-1$
				internalExports++;
			} else {
				publicExports++;
			}
		}
		JsonObject bundle = new JsonObject().put("name", description.getSymbolicName()) //$NON-NLS-1$
				.put("project", resource == null ? null : resource.getProject().getName()) //$NON-NLS-1$
				.put("resolved", description.isResolved()) //$NON-NLS-1$
				.put("layer", layer) //$NON-NLS-1$
				.put("dependsOn", array(dependsOn)) //$NON-NLS-1$
				.put("externalEdges", externalEdges) //$NON-NLS-1$
				.put("exports", new JsonObject().put("public", publicExports) //$NON-NLS-1$ //$NON-NLS-2$
						.put("xInternal", internalExports).put("xFriends", friendExports)); //$NON-NLS-1$ //$NON-NLS-2$
		if (description.getHost() != null) {
			bundle.put("fragmentOf", description.getHost().getName()); //$NON-NLS-1$
		}
		return bundle;
	}

	private static String target(BaseDescription supplier, String name) {
		if (supplier instanceof BundleDescription bundle && bundle.getSymbolicName() != null) {
			return bundle.getSymbolicName();
		}
		return name;
	}

	/** Tarjan's algorithm, iterative so a long chain of bundles cannot overflow the stack. */
	static List<List<String>> stronglyConnected(Map<String, Set<String>> graph) {
		Map<String, Integer> index = new HashMap<>();
		Map<String, Integer> low = new HashMap<>();
		Deque<String> stack = new ArrayDeque<>();
		Set<String> onStack = new java.util.HashSet<>();
		List<List<String>> components = new ArrayList<>();
		int[] counter = { 0 };
		for (String root : graph.keySet()) {
			if (index.containsKey(root)) {
				continue;
			}
			Deque<Map.Entry<String, java.util.Iterator<String>>> work = new ArrayDeque<>();
			index.put(root, Integer.valueOf(counter[0]));
			low.put(root, Integer.valueOf(counter[0]++));
			stack.push(root);
			onStack.add(root);
			work.push(Map.entry(root, graph.getOrDefault(root, Set.of()).iterator()));
			while (!work.isEmpty()) {
				Map.Entry<String, java.util.Iterator<String>> frame = work.peek();
				String node = frame.getKey();
				if (frame.getValue().hasNext()) {
					String next = frame.getValue().next();
					if (!graph.containsKey(next)) {
						continue;
					}
					if (!index.containsKey(next)) {
						index.put(next, Integer.valueOf(counter[0]));
						low.put(next, Integer.valueOf(counter[0]++));
						stack.push(next);
						onStack.add(next);
						work.push(Map.entry(next, graph.getOrDefault(next, Set.of()).iterator()));
					} else if (onStack.contains(next)) {
						low.put(node, Integer.valueOf(Math.min(low.get(node).intValue(), index.get(next).intValue())));
					}
					continue;
				}
				work.pop();
				if (!work.isEmpty()) {
					String parent = work.peek().getKey();
					low.put(parent, Integer.valueOf(Math.min(low.get(parent).intValue(), low.get(node).intValue())));
				}
				if (low.get(node).equals(index.get(node))) {
					List<String> component = new ArrayList<>();
					String member;
					do {
						member = stack.pop();
						onStack.remove(member);
						component.add(member);
					} while (!member.equals(node));
					components.add(component);
				}
			}
		}
		return components;
	}

	/**
	 * Layer 0 depends on no selected bundle; every other layer is one above the
	 * highest it depends on. Tarjan emits components dependencies first.
	 */
	private static Map<String, Integer> layers(Map<String, Set<String>> graph, List<List<String>> components,
			Map<String, Integer> componentOf) {
		int[] componentLayer = new int[components.size()];
		for (int i = 0; i < components.size(); i++) {
			int layer = 0;
			for (String member : components.get(i)) {
				for (String next : graph.getOrDefault(member, Set.of())) {
					Integer other = componentOf.get(next);
					if (other != null && other.intValue() != i) {
						layer = Math.max(layer, componentLayer[other.intValue()] + 1);
					}
				}
			}
			componentLayer[i] = layer;
		}
		Map<String, Integer> layers = new HashMap<>();
		componentOf.forEach((name, component) -> layers.put(name, Integer.valueOf(componentLayer[component.intValue()])));
		return layers;
	}

	private static JsonArray array(Iterable<String> values) {
		JsonArray array = new JsonArray();
		for (String value : values) {
			array.add(value);
		}
		return array;
	}

	private static final class Edge {
		final String from;
		final String to;
		final String kind;
		final Set<String> packages;
		boolean optional;
		final boolean reexport;
		boolean resolved;

		Edge(String from, String to, String kind, Set<String> packages, boolean optional, boolean reexport,
				boolean resolved) {
			this.from = from;
			this.to = to;
			this.kind = kind;
			this.packages = packages;
			this.optional = optional;
			this.reexport = reexport;
			this.resolved = resolved;
		}

		JsonObject json() {
			JsonObject json = new JsonObject().put("from", from).put("to", to).put("kind", kind); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			if (packages != null) {
				json.put("packages", array(packages)); //$NON-NLS-1$
			}
			if (optional) {
				json.put("optional", true); //$NON-NLS-1$
			}
			if (reexport) {
				json.put("reexport", true); //$NON-NLS-1$
			}
			if (!resolved) {
				json.put("resolved", false); //$NON-NLS-1$
			}
			return json;
		}
	}
}
