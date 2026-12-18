package com.vogella.eclipse.mcp.ui.internal;

import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.swt.dnd.Clipboard;
import org.eclipse.swt.dnd.TextTransfer;
import org.eclipse.swt.widgets.Display;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/** Reads the text on the system clipboard. */
public final class ClipboardTool implements IMcpTool {

	private static final int DEFAULT_MAX_CHARS = 100_000;

	@Override
	public String getName() {
		return "eclipse_read_clipboard";
	}

	@Override
	public String getDescription() {
		return "Reads the system clipboard text, which may contain anything the user copied, passwords included. availableTypes lists other formats. On Linux, if the owning application does not answer within about 5 s, SWT CLEARS THE CLIPBOARD.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "maxChars": {"type":"integer","default":100000,"minimum":1,"maximum":10000000,"description":"Maximum characters returned; length reports the full size."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		if (!Workbenches.running()) {
			return McpToolResult.error("There is no running workbench.");
		}
		int maxChars = ToolArguments.of(arguments).getInt("maxChars", DEFAULT_MAX_CHARS, 1, 10_000_000);
		return UiThread.call(10, () -> read(Workbenches.display(), maxChars));
	}

	/** The clipboard's text, cut at {@code maxChars}, on the UI thread. */
	public static JsonObject read(Display display, int maxChars) {
		Clipboard clipboard = new Clipboard(display);
		try {
			JsonArray types = new JsonArray();
			for (String type : clipboard.getAvailableTypeNames()) {
				types.add(type);
			}
			String text = (String) clipboard.getContents(TextTransfer.getInstance());
			if (text == null) {
				return new JsonObject().put("hasText", Boolean.FALSE).put("availableTypes", types);
			}
			return new JsonObject().put("hasText", Boolean.TRUE)
					.put("text", text.length() > maxChars ? text.substring(0, maxChars) : text)
					.put("length", Integer.valueOf(text.length()))
					.put("truncated", Boolean.valueOf(text.length() > maxChars))
					.put("availableTypes", types);
		} finally {
			clipboard.dispose();
		}
	}
}
