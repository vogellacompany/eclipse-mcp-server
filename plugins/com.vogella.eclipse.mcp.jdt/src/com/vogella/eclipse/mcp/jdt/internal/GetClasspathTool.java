package com.vogella.eclipse.mcp.jdt.internal;

import java.util.Map;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.IAccessRule;
import org.eclipse.jdt.core.IClasspathAttribute;
import org.eclipse.jdt.core.IClasspathContainer;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.launching.IVMInstall;
import org.eclipse.jdt.launching.JavaRuntime;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.JreUsability;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reports the build path of a project as JDT resolved it, containers expanded.
 */
public final class GetClasspathTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_get_classpath";
	}

	@Override
	public String getDescription() {
		return "Reports a Java project's resolved build path: jars, bound JRE, source and output folders, access rules.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "required": ["project"],
				  "properties": {
				    "project":    {"type":"string"},
				    "resolved":   {"type":"boolean","default":true,"description":"False reports only the raw .classpath entries."},
				    "maxResults": {"type":"integer","default":500,"minimum":1,"maximum":5000}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String projectName = args.getString("project");
		if (projectName == null) {
			return ToolErrors.missingArgument("project");
		}
		IProject project = ResourcesPlugin.getWorkspace().getRoot().getProject(projectName);
		if (!project.isAccessible()) {
			return ToolErrors.noOpenProject(projectName);
		}
		IJavaProject javaProject = JavaCore.create(project);
		if (javaProject == null || !javaProject.exists()) {
			return McpToolResult.error("'%s' is not a Java project.".formatted(projectName));
		}
		boolean resolved = args.getBoolean("resolved", true);
		int maxResults = args.getInt("maxResults", 500, 1, 5000);

		try {
			JsonObject result = new JsonObject().put("project", projectName)
					.put("resolved", resolved)
					.put("outputLocation", javaProject.getOutputLocation().toString());

			IClasspathEntry[] rawEntries = javaProject.getRawClasspath();
			JsonArray raw = new JsonArray();
			for (IClasspathEntry entry : rawEntries) {
				if (raw.size() >= maxResults) {
					break;
				}
				raw.add(describeRaw(javaProject, entry));
			}
			result.put("rawTotal", rawEntries.length)
					.put("rawTruncated", rawEntries.length > raw.size())
					.put("rawEntries", raw);

			if (resolved) {
				IClasspathEntry[] entries = javaProject.getResolvedClasspath(true);
				JsonArray reported = new JsonArray();
				for (IClasspathEntry entry : entries) {
					if (reported.size() >= maxResults) {
						break;
					}
					reported.add(describeResolved(entry));
				}
				result.put("total", entries.length)
						.put("truncated", entries.length > reported.size())
						.put("resolvedEntries", reported);
			}
			return McpToolResult.of(result.toString());
		} catch (CoreException e) {
			throw new McpToolException("Could not read the build path of " + projectName, e);
		}
	}

	private static JsonObject describeRaw(IJavaProject javaProject, IClasspathEntry entry) {
		JsonObject json = new JsonObject().put("kind", kindOf(entry))
				.put("path", entry.getPath().toString())
				.put("exported", entry.isExported());
		if (entry.getEntryKind() == IClasspathEntry.CPE_CONTAINER) {
			addContainer(javaProject, entry, json);
		}
		if (entry.getEntryKind() == IClasspathEntry.CPE_SOURCE && entry.getOutputLocation() != null) {
			json.put("outputLocation", entry.getOutputLocation().toString());
		}
		addRules(entry, json);
		return json;
	}

	/**
	 * A container path names an intent, not a location; the description and the bound JRE decide how the
	 * project compiles and are not in {@code .classpath}.
	 */
	private static void addContainer(IJavaProject javaProject, IClasspathEntry entry, JsonObject json) {
		try {
			IClasspathContainer container = JavaCore.getClasspathContainer(entry.getPath(), javaProject);
			json.put("containerDescription", container == null ? null : container.getDescription());
			json.put("containerEntries", container == null ? null
					: Integer.valueOf(container.getClasspathEntries().length));
		} catch (CoreException e) {
			json.put("containerDescription", "unresolved: " + e.getMessage());
		}
		if (!JavaRuntime.JRE_CONTAINER.equals(entry.getPath().segment(0))) {
			return;
		}
		try {
			IVMInstall vm = JavaRuntime.getVMInstall(javaProject);
			if (vm != null) {
				JsonObject bound = new JsonObject().put("name", vm.getName())
						.put("location", vm.getInstallLocation() == null ? null
								: vm.getInstallLocation().getAbsolutePath())
						.put("type", vm.getVMInstallType() == null ? null : vm.getVMInstallType().getName());
				// no execution environment segment means the shared workspace default VM
				if (entry.getPath().segmentCount() == 1) {
					bound.put("fromWorkspaceDefault", Boolean.TRUE);
				}
				String unusable = JreUsability.reason(vm.getInstallLocation());
				if (unusable != null) {
					bound.put("usable", Boolean.FALSE).put("warning", unusable);
				}
				json.put("boundJre", bound);
			}
		} catch (CoreException e) {
			json.put("boundJre", null);
		}
	}

	private static JsonObject describeResolved(IClasspathEntry entry) {
		JsonObject json = new JsonObject().put("kind", kindOf(entry))
				.put("path", entry.getPath().toString())
				.put("exported", entry.isExported());
		IPath source = entry.getSourceAttachmentPath();
		json.put("sourceAttachment", source == null ? null : source.toString());
		IClasspathAttribute[] attributes = entry.getExtraAttributes();
		if (attributes.length > 0) {
			JsonObject extra = new JsonObject();
			for (IClasspathAttribute attribute : attributes) {
				extra.put(attribute.getName(), attribute.getValue());
			}
			json.put("attributes", extra);
		}
		addRules(entry, json);
		return json;
	}

	private static void addRules(IClasspathEntry entry, JsonObject json) {
		IAccessRule[] rules = entry.getAccessRules();
		if (rules.length == 0) {
			return;
		}
		JsonArray array = new JsonArray();
		for (IAccessRule rule : rules) {
			array.add(new JsonObject().put("pattern", rule.getPattern().toString())
					.put("kind", ruleKind(rule.getKind())));
		}
		json.put("accessRules", array);
	}

	private static String ruleKind(int kind) {
		return switch (kind) {
		case IAccessRule.K_ACCESSIBLE -> "accessible";
		case IAccessRule.K_DISCOURAGED -> "discouraged";
		case IAccessRule.K_NON_ACCESSIBLE -> "forbidden";
		default -> String.valueOf(kind);
		};
	}

	private static String kindOf(IClasspathEntry entry) {
		return switch (entry.getEntryKind()) {
		case IClasspathEntry.CPE_SOURCE -> "source";
		case IClasspathEntry.CPE_LIBRARY -> "library";
		case IClasspathEntry.CPE_PROJECT -> "project";
		case IClasspathEntry.CPE_CONTAINER -> "container";
		case IClasspathEntry.CPE_VARIABLE -> "variable";
		default -> String.valueOf(entry.getEntryKind());
		};
	}
}
