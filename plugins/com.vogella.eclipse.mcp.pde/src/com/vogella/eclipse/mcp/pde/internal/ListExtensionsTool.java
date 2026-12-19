package com.vogella.eclipse.mcp.pde.internal;

import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.pde.core.plugin.IPluginAttribute;
import org.eclipse.pde.core.plugin.IPluginBase;
import org.eclipse.pde.core.plugin.IPluginElement;
import org.eclipse.pde.core.plugin.IPluginExtension;
import org.eclipse.pde.core.plugin.IPluginExtensionPoint;
import org.eclipse.pde.core.plugin.IPluginModelBase;
import org.eclipse.pde.core.plugin.IPluginObject;
import org.eclipse.pde.core.plugin.PluginRegistry;

import com.vogella.eclipse.mcp.core.Globs;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Lists the extension points workspace bundles declare and the extensions they
 * contribute, and flags class attributes that name no type on the bundle's
 * classpath.
 */
public final class ListExtensionsTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_list_extensions"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Lists the extension points workspace bundles declare and the extensions they contribute (plugin.xml and fragment.xml), counted per bundle and point, with the elements on request. missingClasses names class attributes whose type is not on the bundle's classpath. Read-only."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "namePattern":     {"type":"string","description":"Glob over symbolic names of the contributing bundles; default every workspace bundle."},
				    "point":           {"type":"string","description":"Glob over extension point ids, e.g. org.eclipse.ui.*."},
				    "includeElements": {"type":"boolean","default":false,"description":"List each top-level element with its attributes."},
				    "maxResults":      {"type":"integer","default":200,"minimum":1,"maximum":5000,"description":"Elements listed with includeElements."}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		Pattern bundles = Globs.compile(args.getString("namePattern")); //$NON-NLS-1$
		Pattern points = Globs.compile(args.getString("point")); //$NON-NLS-1$
		boolean includeElements = args.getBoolean("includeElements", false); //$NON-NLS-1$
		int maxResults = args.getInt("maxResults", 200, 1, 5000); //$NON-NLS-1$

		JsonArray declared = new JsonArray();
		JsonArray contributions = new JsonArray();
		JsonArray elements = new JsonArray();
		JsonArray missing = new JsonArray();
		Map<String, int[]> byPoint = new TreeMap<>();
		int elementTotal = 0;
		int bundleCount = 0;
		for (IPluginModelBase model : PluginRegistry.getWorkspaceModels()) {
			if (monitor.isCanceled()) {
				return McpToolResult.error("The request was cancelled."); //$NON-NLS-1$
			}
			IPluginBase base = model.getPluginBase();
			String bundle = base == null ? null : base.getId();
			if (bundle == null || (bundles != null && !bundles.matcher(bundle).matches())) {
				continue;
			}
			bundleCount++;
			IResource resource = model.getUnderlyingResource();
			IJavaProject javaProject = javaProject(resource == null ? null : resource.getProject());
			for (IPluginExtensionPoint point : base.getExtensionPoints()) {
				if (points == null || points.matcher(point.getFullId()).matches()) {
					declared.add(new JsonObject().put("bundle", bundle).put("id", point.getFullId()) //$NON-NLS-1$ //$NON-NLS-2$
							.put("name", point.getName()).put("schema", point.getSchema())); //$NON-NLS-1$ //$NON-NLS-2$
				}
			}
			Map<String, Map<String, Integer>> perPoint = new TreeMap<>();
			Map<String, Integer> extensionCount = new TreeMap<>();
			for (IPluginExtension extension : base.getExtensions()) {
				String point = extension.getPoint();
				if (point == null || (points != null && !points.matcher(point).matches())) {
					continue;
				}
				extensionCount.merge(point, Integer.valueOf(1), Integer::sum);
				Map<String, Integer> names = perPoint.computeIfAbsent(point, key -> new TreeMap<>());
				for (IPluginObject child : extension.getChildren()) {
					if (!(child instanceof IPluginElement element)) {
						continue;
					}
					names.merge(element.getName(), Integer.valueOf(1), Integer::sum);
					elementTotal++;
					int[] counts = byPoint.computeIfAbsent(point, key -> new int[2]);
					counts[1]++;
					if (includeElements && elements.size() < maxResults) {
						JsonObject attributes = new JsonObject();
						for (IPluginAttribute attribute : element.getAttributes()) {
							attributes.put(attribute.getName(), attribute.getValue());
						}
						elements.add(new JsonObject().put("bundle", bundle).put("point", point) //$NON-NLS-1$ //$NON-NLS-2$
								.put("element", element.getName()).put("attributes", attributes)); //$NON-NLS-1$ //$NON-NLS-2$
					}
					checkClasses(element, bundle, point, javaProject, missing);
				}
			}
			perPoint.forEach((point, names) -> {
				byPoint.computeIfAbsent(point, key -> new int[2])[0]++;
				JsonObject counts = new JsonObject();
				names.forEach(counts::put);
				contributions.add(new JsonObject().put("bundle", bundle).put("point", point) //$NON-NLS-1$ //$NON-NLS-2$
						.put("extensions", extensionCount.get(point)).put("elementNames", counts)); //$NON-NLS-1$ //$NON-NLS-2$
			});
		}
		JsonObject summary = new JsonObject();
		byPoint.forEach((point, counts) -> summary.put(point,
				new JsonObject().put("bundles", Integer.valueOf(counts[0])).put("elements", Integer.valueOf(counts[1])))); //$NON-NLS-1$ //$NON-NLS-2$
		JsonObject result = new JsonObject().put("bundles", bundleCount) //$NON-NLS-1$
				.put("extensionPoints", declared) //$NON-NLS-1$
				.put("byPoint", summary) //$NON-NLS-1$
				.put("contributions", contributions) //$NON-NLS-1$
				.put("missingClasses", missing); //$NON-NLS-1$
		if (includeElements) {
			result.put("elements", elements).put("elementTotal", elementTotal) //$NON-NLS-1$ //$NON-NLS-2$
					.put("truncated", elementTotal > elements.size()); //$NON-NLS-1$
		}
		return McpToolResult.of(result.toString());
	}

	/** Checks the element and its children, since commands and menus nest their handlers. */
	private static void checkClasses(IPluginElement element, String bundle, String point, IJavaProject project,
			JsonArray missing) {
		if (project == null) {
			return;
		}
		IPluginAttribute attribute = element.getAttribute("class"); //$NON-NLS-1$
		if (attribute != null && attribute.getValue() != null) {
			String value = attribute.getValue().trim();
			// executable extension data after ':' and bundleclass:// URIs are not plain type names
			int colon = value.indexOf(':');
			String type = colon < 0 ? value : value.substring(0, colon);
			if (!type.isEmpty() && !type.contains("/") && !exists(project, type)) { //$NON-NLS-1$
				missing.add(new JsonObject().put("bundle", bundle).put("point", point) //$NON-NLS-1$ //$NON-NLS-2$
						.put("element", element.getName()).put("class", type)); //$NON-NLS-1$ //$NON-NLS-2$
			}
		}
		for (IPluginObject child : element.getChildren()) {
			if (child instanceof IPluginElement nested) {
				checkClasses(nested, bundle, point, project, missing);
			}
		}
	}

	private static boolean exists(IJavaProject project, String type) {
		try {
			return project.findType(type.replace('$', '.')) != null || project.findType(type) != null;
		} catch (JavaModelException e) {
			// unreadable classpath: no verdict rather than a false alarm
			return true;
		}
	}

	private static IJavaProject javaProject(IProject project) {
		if (project == null || !project.isAccessible()) {
			return null;
		}
		IJavaProject javaProject = JavaCore.create(project);
		return javaProject != null && javaProject.exists() ? javaProject : null;
	}
}
