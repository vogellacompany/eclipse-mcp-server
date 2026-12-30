package com.vogella.eclipse.mcp.jdt.internal;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IMarker;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IImportContainer;
import org.eclipse.jdt.core.IImportDeclaration;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IJavaModelMarker;
import org.eclipse.jdt.core.ISourceRange;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.compiler.IProblem;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.WorkspaceSync;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Removes exactly the imports the compiler reports as unused.
 */
public final class RemoveUnusedImportsTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_remove_unused_imports";
	}

	@Override
	public String getDescription() {
		return "Removes only the imports the compiler reports as unused, without reordering. MODIFIES SOURCE FILES; a dry run unless dryRun is false.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "path":    {"type":"string","description":"Workspace path of one Java file."},
				    "project": {"type":"string","description":"All files of this project, instead of 'path'."},
				    "dryRun":  {"type":"boolean","default":true},
				    "build":   {"type":"boolean","default":true,"description":"Build first so markers are current."},
				    "maxResults": {"type":"integer","default":500,"minimum":1,"maximum":5000}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String path = args.getString("path");
		String projectName = args.getString("project");
		if (path == null && projectName == null) {
			return McpToolResult.error("Give 'path' for one file or 'project' for all of them.");
		}
		boolean dryRun = args.getBoolean("dryRun", true);
		boolean build = args.getBoolean("build", true);
		int maxResults = args.getInt("maxResults", 500, 1, 5000);

		IResource scope;
		IProject project;
		if (path != null) {
			IFile file = ResourcesPlugin.getWorkspace().getRoot().getFile(IPath.fromPortableString(path));
			try {
				WorkspaceSync.refresh(file, monitor);
			} catch (CoreException e) {
				throw new McpToolException("Could not refresh " + path, e);
			}
			if (!file.exists()) {
				return ToolErrors.noFile(path);
			}
			scope = file;
			project = file.getProject();
		} else {
			project = ResourcesPlugin.getWorkspace().getRoot().getProject(projectName);
			if (!project.isAccessible()) {
				return ToolErrors.noOpenProject(projectName);
			}
			scope = project;
		}

		try {
			WorkspaceSync.refresh(scope, monitor);
			if (build) {
				// stale markers would remove an import a new reference now needs
				WorkspaceSync.build(project, monitor);
			}
		} catch (CoreException e) {
			throw new McpToolException("Could not refresh and build before reading the markers", e);
		}

		Map<ICompilationUnit, Set<String>> unused = new LinkedHashMap<>();
		try {
			for (IMarker marker : scope.findMarkers(IJavaModelMarker.JAVA_MODEL_PROBLEM_MARKER, true,
					IResource.DEPTH_INFINITE)) {
				if (marker.getAttribute(IJavaModelMarker.ID, 0) != IProblem.UnusedImport) {
					continue;
				}
				if (!(marker.getResource() instanceof IFile file)
						|| !(JavaCore.create(file) instanceof ICompilationUnit unit)) {
					continue;
				}
				String name = importAt(unit, marker.getAttribute(IMarker.CHAR_START, -1));
				if (name != null) {
					unused.computeIfAbsent(unit, key -> new LinkedHashSet<>()).add(name);
				}
			}
		} catch (CoreException e) {
			throw new McpToolException("Could not read the problem markers", e);
		}

		JsonArray files = new JsonArray();
		int total = 0;
		int removed = 0;
		for (Map.Entry<ICompilationUnit, Set<String>> entry : unused.entrySet()) {
			total += entry.getValue().size();
			JsonArray imports = JsonArray.of(entry.getValue());
			JsonObject file = new JsonObject()
					.put("file", entry.getKey().getResource() == null ? entry.getKey().getElementName()
							: entry.getKey().getResource().getFullPath().toString())
					.put("unusedImports", imports);
			if (!dryRun) {
				try {
					boolean unsaved = JavaModelSupport.hasUnsavedEdits(entry.getKey());
					for (String name : entry.getValue()) {
						IImportDeclaration declaration = entry.getKey().getImport(name);
						if (declaration.exists()) {
							// one at a time keeps the rest of the block in order, unlike organize_imports
							declaration.delete(false, monitor);
							removed++;
						}
					}
					JavaModelSupport.reportSaved(file, JavaModelSupport.save(entry.getKey(), unsaved, monitor));
				} catch (JavaModelException e) {
					file.put("error", String.valueOf(e.getMessage()));
				}
			}
			if (files.size() < maxResults) {
				files.add(file);
			}
		}

		JsonObject result = new JsonObject().put("dryRun", Boolean.valueOf(dryRun))
				.put("built", Boolean.valueOf(build))
				.put("files", Integer.valueOf(unused.size()))
				.put("unusedImports", Integer.valueOf(total))
				.put("removed", Integer.valueOf(removed))
				.put("truncated", Boolean.valueOf(unused.size() > files.size()))
				.put("details", files);
		if (dryRun) {
			result.put("note", "Nothing was changed. Pass dryRun false to remove them.");
		}
		return McpToolResult.of(result.toString());
	}

	/** The import declaration covering an offset, by its source range. */
	private static String importAt(ICompilationUnit unit, int offset) throws CoreException {
		if (offset < 0) {
			return null;
		}
		for (IJavaElement element : unit.getChildren()) {
			if (!(element instanceof IImportContainer container)) {
				continue;
			}
			for (IJavaElement child : container.getChildren()) {
				if (child instanceof IImportDeclaration declaration) {
					ISourceRange range = declaration.getSourceRange();
					if (range != null && offset >= range.getOffset()
							&& offset < range.getOffset() + range.getLength()) {
						return declaration.getElementName();
					}
				}
			}
		}
		return null;
	}
}
