package com.vogella.eclipse.mcp.basic.internal;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.Map;

import org.eclipse.core.filebuffers.ITextFileBuffer;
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
 * Reads a workspace file, through the workspace rather than off the disk.
 */
public final class ReadFileTool implements IMcpTool {

	private static final int DEFAULT_MAX_BYTES = 1_000_000;

	@Override
	public String getName() {
		return "eclipse_read_file";
	}

	@Override
	public String getDescription() {
		return "Reads a saved workspace file in its Eclipse encoding. Read-only. unsavedInEditor means an editor holds different, unsaved text.";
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
		String refreshNote = null;
		if (file != null && args.getBoolean("refresh", true)) {
			try {
				refreshNote = FileSupport.refresh(file, monitor);
			} catch (CoreException e) {
				// still readable, and stale content beats no content
			}
		}
		if (file == null || !file.exists()) {
			return ToolErrors.noFile(path);
		}
		int maxBytes = args.getInt("maxBytes", DEFAULT_MAX_BYTES, 1, 10_000_000);
		int offset = args.getInt("offset", 1, 1, Integer.MAX_VALUE);
		int limit = args.getInt("limit", -1, -1, 100_000);

		byte[] bytes;
		try (InputStream in = file.getContents(true)) {
			bytes = in.readNBytes(maxBytes + 1);
		} catch (CoreException | IOException e) {
			return McpToolResult.error("Could not read '%s': %s".formatted(path, e.getMessage()));
		}
		JsonObject result = new JsonObject().put("path", file.getFullPath().toString())
				.put("bytes", Integer.valueOf(Math.min(bytes.length, maxBytes)));
		if (refreshNote != null) {
			result.put("refreshNote", refreshNote);
		}
		if (bytes.length > maxBytes) {
			return McpToolResult.of(result.put("read", Boolean.FALSE)
					.put("reason", "The file is larger than maxBytes (%d). Raise it, and use offset and limit to get only a part back."
							.formatted(Integer.valueOf(maxBytes)))
					.toString());
		}
		if (FileSupport.isBinary(bytes)) {
			return McpToolResult.of(result.put("read", Boolean.FALSE)
					.put("binary", Boolean.TRUE)
					.put("reason", "The file contains NUL bytes, so it is binary and is not returned as text. For a PNG, JPEG, GIF or WebP use eclipse_read_image.")
					.toString());
		}

		String charset = FileSupport.charset(file);
		String content = new String(bytes, Charset.forName(charset));
		result.put("charset", charset);
		ITextFileBuffer workingCopy = WorkingCopies.find(file);
		if (workingCopy != null && workingCopy.isDirty()) {
			result.put("unsavedInEditor", Boolean.TRUE)
					.put("note", "A working copy of this file has unsaved changes, so this is not the text the user sees. eclipse_read_working_copy returns it.");
		}
		return McpToolResult.of(putLines(result, content, offset, limit).toString());
	}

	/** Puts the requested line range of the content into the result, with its position in the whole. */
	static JsonObject putLines(JsonObject result, String content, int offset, int limit) {
		String[] lines = content.split("\n", -1);
		int total = lines.length;
		int from = Math.min(offset - 1, total);
		int to = limit < 0 ? total : Math.min(from + limit, total);
		StringBuilder text = new StringBuilder();
		for (int i = from; i < to; i++) {
			text.append(lines[i]);
			if (i < to - 1) {
				text.append('\n');
			}
		}
		return result.put("read", Boolean.TRUE)
				.put("totalLines", Integer.valueOf(total))
				.put("firstLine", Integer.valueOf(from + 1))
				.put("lastLine", Integer.valueOf(to))
				.put("truncated", Boolean.valueOf(to < total || from > 0))
				.put("content", text.toString());
	}
}
