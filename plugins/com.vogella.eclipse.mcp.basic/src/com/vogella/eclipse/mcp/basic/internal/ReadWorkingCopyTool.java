package com.vogella.eclipse.mcp.basic.internal;

import java.nio.charset.Charset;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reads the working copy of a workspace file, unsaved changes included, which is the text the
 * user sees in an open editor rather than the one on disk.
 */
public final class ReadWorkingCopyTool implements IMcpTool {

	private static final int DEFAULT_MAX_BYTES = 1_000_000;

	@Override
	public String getName() {
		return "eclipse_read_working_copy";
	}

	@Override
	public String getDescription() {
		return "Reads the open editor buffer of a workspace file, UNSAVED CHANGES INCLUDED. Read-only. workingCopy false means no buffer is open; synchronized false means the disk changed under unsaved edits.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "required": ["path"],
				  "properties": {
				    "path":     {"type":"string","description":"Workspace path, e.g. /app/src/com/example/Main.java"},
				    "offset":   {"type":"integer","minimum":1,"description":"First line, 1 based."},
				    "limit":    {"type":"integer","minimum":1,"maximum":100000,"description":"Number of lines."},
				    "maxBytes": {"type":"integer","minimum":1,"maximum":10000000,"default":1000000,"description":"Larger content is refused."},
				    "refresh":  {"type":"boolean","default":true,"description":"Read outside changes first."}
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
		IPath workspacePath = IPath.fromPortableString(path);
		IFile file = workspacePath.segmentCount() < 2 ? null
				: ResourcesPlugin.getWorkspace().getRoot().getFile(workspacePath);
		if (file == null) {
			return McpToolResult.error("'%s' is not a workspace file path; it needs a project and a file.".formatted(path));
		}
		if (args.getBoolean("refresh", true)) {
			try {
				FileSupport.refresh(file, monitor);
			} catch (CoreException e) {
				// the working copy is still readable, and stale content beats no content
			}
		}
		int maxBytes = args.getInt("maxBytes", DEFAULT_MAX_BYTES, 1, 10_000_000);
		int offset = args.getInt("offset", 1, 1, Integer.MAX_VALUE);
		int limit = args.getInt("limit", -1, -1, 100_000);

		WorkingCopies.Snapshot workingCopy;
		try {
			workingCopy = WorkingCopies.read(file);
		} catch (TimeoutException e) {
			return McpToolResult.error(
					"The UI thread did not hand over the working copy of '%s' in time, probably because a modal dialog is open or the IDE is busy. eclipse_read_file still reads the saved file."
							.formatted(path));
		} catch (Exception e) {
			return McpToolResult.error("Could not read the working copy of '%s': %s".formatted(path, e));
		}
		JsonObject result = new JsonObject().put("path", file.getFullPath().toString());
		if (workingCopy == null) {
			if (!file.exists()) {
				return ToolErrors.noFile(path);
			}
			return McpToolResult.of(result.put("read", Boolean.FALSE)
					.put("workingCopy", Boolean.FALSE)
					.put("reason", "Nothing holds a working copy of this file, so the saved file is all there is. Read it with eclipse_read_file.")
					.toString());
		}
		String charset = FileSupport.charset(file);
		String content = workingCopy.text();
		int bytes = content.getBytes(Charset.forName(charset)).length;
		result.put("workingCopy", Boolean.TRUE)
				.put("dirty", Boolean.valueOf(workingCopy.dirty()))
				.put("synchronized", Boolean.valueOf(workingCopy.inSync()))
				.put("bytes", Integer.valueOf(bytes))
				.put("charset", charset);
		if (bytes > maxBytes) {
			return McpToolResult.of(result.put("read", Boolean.FALSE)
					.put("reason", "The working copy is larger than maxBytes (%d). Raise it, or read a line range."
							.formatted(Integer.valueOf(maxBytes)))
					.toString());
		}
		return McpToolResult.of(ReadFileTool.putLines(result, content, offset, limit).toString());
	}
}
