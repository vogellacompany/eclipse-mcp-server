package com.vogella.eclipse.mcp.basic.internal;

import java.io.File;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.Path;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Maps between project names, workspace paths, locations on disk and the
 * repository a file belongs to.
 */
public final class ResolvePathTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_resolve_path";
	}

	@Override
	public String getDescription() {
		return "Maps project names, workspace paths or absolute paths to project, workspace path, disk location, git repository root and path in the repository. Changes nothing.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "required": ["of"],
				  "properties": {
				    "of": {"type":"array","minItems":1,"maxItems":200,"items":{"type":"string"},"description":"Project names, workspace paths or absolute paths, mixed."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		Object raw = arguments == null ? null : arguments.get("of");
		if (!(raw instanceof List<?> requested) || requested.isEmpty()) {
			return McpToolResult.error("The argument 'of' is required and must be a non-empty array of names or paths.");
		}
		JsonArray resolved = new JsonArray();
		for (Object entry : requested) {
			if (entry != null) {
				resolved.add(resolve(String.valueOf(entry).strip()));
			}
		}
		return McpToolResult.of(new JsonObject().put("resolved", resolved)
				.put("note", "pathInRepository is relative to repositoryRoot, so 'git -C <repositoryRoot> log --follow -- <pathInRepository>' runs as given.")
				.toString());
	}

	private static JsonObject resolve(String query) {
		JsonObject json = new JsonObject().put("query", query);
		if (query.isEmpty()) {
			return json.put("resolved", Boolean.FALSE).put("reason", "Empty entry.");
		}
		IResource resource = asWorkspacePath(query);
		if (resource == null) {
			resource = asProjectName(query);
		}
		File onDisk = null;
		if (resource == null) {
			onDisk = new File(query);
			if (!onDisk.isAbsolute()) {
				return json.put("resolved", Boolean.FALSE)
						.put("reason", "No project, workspace path or absolute path named '%s'.".formatted(query))
						.put("nearby", nearbyProjects(query));
			}
			resource = forLocation(onDisk);
		}
		if (resource != null) {
			IPath location = resource.getLocation();
			IProject project = resource.getProject();
			json.put("resolved", Boolean.TRUE)
					.put("project", project == null ? null : project.getName())
					.put("workspacePath", resource.getFullPath().toString())
					.put("location", location == null ? null : location.toOSString())
					.put("exists", Boolean.valueOf(resource.exists()))
					.put("open", project == null ? null : Boolean.valueOf(project.isOpen()));
			onDisk = location == null ? onDisk : location.toFile();
		} else {
			json.put("resolved", Boolean.TRUE)
					.put("project", null)
					.put("workspacePath", null)
					.put("location", onDisk.getAbsolutePath())
					.put("exists", Boolean.valueOf(onDisk.exists()))
					.put("note", "Outside the workspace, so only the repository mapping is available.");
		}
		return withRepository(json, onDisk);
	}

	/** A path of the form /project/... when its first segment names a project. */
	private static IResource asWorkspacePath(String query) {
		if (!query.startsWith("/")) {
			return null;
		}
		IPath path = new Path(query);
		if (path.segmentCount() == 0) {
			return null;
		}
		IProject project = ResourcesPlugin.getWorkspace().getRoot().getProject(path.segment(0));
		if (!project.exists()) {
			return null;
		}
		return path.segmentCount() == 1 ? project : ResourcesPlugin.getWorkspace().getRoot().findMember(path);
	}

	private static IResource asProjectName(String query) {
		// getProject asserts rather than returning null, and an absolute path reaches
		// here as a perfectly ordinary string
		if (!ResourcesPlugin.getWorkspace().validateName(query, IResource.PROJECT).isOK()) {
			return null;
		}
		IProject project = ResourcesPlugin.getWorkspace().getRoot().getProject(query);
		return project.exists() ? project : null;
	}

	/**
	 * The workspace resource for a path on disk, taking the longest matching project
	 * location so a nested project wins over the one containing it.
	 */
	private static IResource forLocation(File file) {
		IPath path = new Path(file.getAbsolutePath());
		IResource best = null;
		int longest = -1;
		for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
			IPath location = project.getLocation();
			if (location == null || !location.isPrefixOf(path) || location.segmentCount() <= longest) {
				continue;
			}
			longest = location.segmentCount();
			IPath inside = path.removeFirstSegments(location.segmentCount());
			best = inside.isEmpty() ? project : project.findMember(inside);
			if (best == null) {
				// on disk but not in the resource tree yet: a handle, so the location stays the requested one
				best = project.getFile(inside);
			}
		}
		return best;
	}

	/** Project names containing the query, so a near miss says what was meant. */
	private static JsonArray nearbyProjects(String query) {
		JsonArray nearby = new JsonArray();
		String needle = query.toLowerCase(Locale.ROOT);
		for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
			if (nearby.size() < 10 && project.getName().toLowerCase(Locale.ROOT).contains(needle)) {
				nearby.add(project.getName());
			}
		}
		return nearby;
	}

	/**
	 * Adds the repository the location sits in, found by walking up for {@code .git}.
	 * A linked worktree has a {@code .git} file rather than a directory, which is why
	 * existence and not directoryness is the test.
	 */
	private static JsonObject withRepository(JsonObject json, File location) {
		if (location == null) {
			return json;
		}
		for (File candidate = location; candidate != null; candidate = candidate.getParentFile()) {
			if (new File(candidate, ".git").exists()) {
				IPath root = new Path(candidate.getAbsolutePath());
				IPath full = new Path(location.getAbsolutePath());
				return json.put("repositoryRoot", candidate.getAbsolutePath())
						// without the device a Windows path came back as C:Example.java
						.put("pathInRepository",
								full.removeFirstSegments(root.segmentCount()).setDevice(null).toString());
			}
		}
		return json.put("repositoryRoot", null)
				.put("pathInRepository", null);
	}
}
