package com.vogella.eclipse.mcp.basic.internal;

import java.io.ByteArrayInputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.UnsupportedCharsetException;
import java.util.List;
import java.util.Map;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Writes a workspace file, through the workspace rather than onto the disk.
 */
public final class WriteFileTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_write_file";
	}

	@Override
	public String getDescription() {
		return "Writes or appends a text file at a workspace path. MODIFIES THE WORKSPACE (previous content goes to local history). Refuses an existing file without overwrite.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "required": ["path", "content"],
				  "properties": {
				    "path":          {"type":"string","description":"Workspace path; the project must exist."},
				    "content":       {"type":"string","description":"Complete text, or the text to append."},
				    "overwrite":     {"type":"boolean","default":false,"description":"Replace an existing file."},
				    "append":        {"type":"boolean","default":false,"description":"Append, creating the file if missing."},
				    "createParents": {"type":"boolean","default":true},
				    "charset":       {"type":"string","description":"Defaults to the file's Eclipse charset."},
				    "dryRun":        {"type":"boolean","default":false,"description":"Report only, write nothing."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String path = args.getString("path");
		if (path == null) {
			return ToolErrors.missingArgument("path");
		}
		Object content = arguments == null ? null : arguments.get("content");
		if (content == null) {
			return McpToolResult.error("The argument 'content' is required. Pass an empty string for an empty file.");
		}
		String text = String.valueOf(content);
		IPath workspacePath = IPath.fromPortableString(path);
		if (workspacePath.segmentCount() < 2) {
			return McpToolResult.error(
					"'%s' names no file. A workspace path is /project/folder/file, and the project has to exist."
							.formatted(path));
		}
		IFile file = ResourcesPlugin.getWorkspace().getRoot().getFile(workspacePath);
		IProject project = file.getProject();
		if (!project.isAccessible()) {
			return ToolErrors.noOpenProject(project.getName());
		}
		boolean overwrite = args.getBoolean("overwrite", false);
		boolean append = args.getBoolean("append", false);
		boolean createParents = args.getBoolean("createParents", true);
		boolean dryRun = args.getBoolean("dryRun", false);

		try {
			// the state on disk decides between create and overwrite, so read it first
			FileSupport.refresh(file, monitor);
		} catch (CoreException e) {
			// a folder that cannot be refreshed is still writable
		}
		boolean exists = file.exists();
		if (exists && !overwrite && !append) {
			return McpToolResult.error(
					"'%s' already exists. Pass overwrite true to replace it, or append true to add to it."
							.formatted(file.getFullPath()));
		}
		if (exists && file.isReadOnly()) {
			return McpToolResult.error("'%s' is read only.".formatted(file.getFullPath()));
		}

		String requested = args.getString("charset");
		Charset charset;
		try {
			charset = requested != null ? Charset.forName(requested) : Charset.forName(charset(file, exists));
		} catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
			return McpToolResult.error("Unknown charset '%s'.".formatted(requested));
		}
		if (exists && append && requested != null && !charset.equals(Charset.forName(charset(file, true)))) {
			return McpToolResult.error("'%s' is %s, so appending to it in %s would mix two encodings. Leave out charset."
					.formatted(file.getFullPath(), charset(file, true), charset.name()));
		}
		byte[] bytes;
		try {
			bytes = FileSupport.encode(text, charset);
		} catch (CharacterCodingException e) {
			return McpToolResult.error(FileSupport.notEncodable(path, charset));
		}

		List<IFolder> missing = FileSupport.missingParents(file);
		if (!missing.isEmpty() && !createParents) {
			return McpToolResult.error("The folder '%s' does not exist. Pass createParents true to create it."
					.formatted(missing.get(missing.size() - 1).getFullPath()));
		}

		JsonObject result = new JsonObject().put("path", file.getFullPath().toString())
				.put("created", !exists)
				.put("appended", append && exists)
				.put("charset", charset.name())
				.put("bytes", bytes.length);
		if (dryRun) {
			putCreatedFolders(result, missing);
			return McpToolResult.of(result.put("dryRun", true).put("written", false).toString());
		}
		try {
			for (IFolder folder : missing) {
				createFolder(folder, monitor);
			}
			if (!exists && !created(file, bytes, monitor)) {
				// someone else, such as a wizard finishing, created it since the check
				if (!overwrite && !append) {
					return McpToolResult.error(
							"'%s' already exists. Pass overwrite true to replace it, or append true to add to it."
									.formatted(file.getFullPath()));
				}
				if (file.isReadOnly()) {
					return McpToolResult.error("'%s' is read only.".formatted(file.getFullPath()));
				}
				Charset own = requested != null ? charset : Charset.forName(charset(file, true));
				byte[] encoded = FileSupport.encode(text, own);
				result.put("created", false).put("appended", append).put("appearedMeanwhile", true)
						.put("charset", own.name()).put("bytes", encoded.length);
				if (append) {
					file.appendContents(new ByteArrayInputStream(encoded), IResource.KEEP_HISTORY, monitor);
				} else {
					file.setContents(encoded, IResource.KEEP_HISTORY, monitor);
				}
				if (requested != null && !append) {
					file.setCharset(own.name(), monitor);
				}
			} else if (!exists) {
				if (requested != null) {
					// otherwise a file written as anything but the container's default
					// decodes wrongly the next time anything reads it
					file.setCharset(charset.name(), monitor);
				}
			} else if (append) {
				file.appendContents(new ByteArrayInputStream(bytes), IResource.KEEP_HISTORY, monitor);
			} else {
				file.setContents(bytes, IResource.KEEP_HISTORY, monitor);
				if (requested != null && !charset.name().equals(file.getCharset())) {
					file.setCharset(charset.name(), monitor);
				}
			}
		} catch (CharacterCodingException e) {
			return McpToolResult.error("'%s' appeared meanwhile with an encoding that cannot hold the text, so nothing was written."
					.formatted(file.getFullPath()));
		} catch (CoreException e) {
			return McpToolResult.error("Could not write '%s': %s".formatted(file.getFullPath(), e.getMessage()));
		}
		putCreatedFolders(result, missing);
		return McpToolResult.of(result.put("written", true).toString());
	}

	/** Creates the file and answers true, or false when another writer created it since the check. */
	private static boolean created(IFile file, byte[] bytes, IProgressMonitor monitor) throws CoreException {
		try {
			file.create(bytes, IResource.NONE, monitor);
			return true;
		} catch (CoreException e) {
			FileSupport.refresh(file, monitor);
			if (!file.exists()) {
				throw e;
			}
			return false;
		}
	}

	/** Creates the folder unless another writer created it since the check. */
	private static void createFolder(IFolder folder, IProgressMonitor monitor) throws CoreException {
		try {
			folder.create(false, true, monitor);
		} catch (CoreException e) {
			folder.refreshLocal(IResource.DEPTH_ZERO, monitor);
			if (!folder.exists()) {
				throw e;
			}
		}
	}

	private static void putCreatedFolders(JsonObject result, List<IFolder> folders) {
		JsonArray created = new JsonArray();
		for (IFolder folder : folders) {
			created.add(folder.getFullPath().toString());
		}
		result.put("createdFolders", created);
	}

	/** The charset Eclipse has for the file, or the one its container gives new files. */
	private static String charset(IFile file, boolean exists) {
		try {
			String name = exists ? file.getCharset() : file.getParent().getDefaultCharset();
			return Charset.isSupported(name) ? name : "UTF-8";
		} catch (CoreException | IllegalArgumentException e) {
			return "UTF-8";
		}
	}
}
