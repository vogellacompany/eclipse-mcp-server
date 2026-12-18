package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.IPerspectiveDescriptor;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.WorkbenchException;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Opens and closes workbench windows.
 */
public final class WindowTools implements IMcpTool {

	private static final long WINDOW_TIMEOUT_SECONDS = 15;

	@Override
	public String getName() {
		return "eclipse_manage_window";
	}

	@Override
	public String getDescription() {
		return "Opens or closes a workbench window. CHANGES WHAT THE USER SEES. Closing the last window is refused. A save prompt on close can make it answer timedOut.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "action":{"type":"string","enum":["open","close"]},
				    "perspective":{"type":"string","description":"For open: perspective id or label."},
				    "window":{"type":"string","description":"For close: title substring, default the active window."}
				  },
				  "required": ["action"],
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String action = args.getString("action");
		if (action == null) {
			return McpToolResult.error("The argument 'action' is required, one of open or close.");
		}
		if (!"open".equals(action) && !"close".equals(action)) {
			return McpToolResult.error("Unknown action '%s', expected open or close.".formatted(action));
		}
		UiThread.TimedOutcome outcome = UiThread.timed(WINDOW_TIMEOUT_SECONDS,
				() -> "open".equals(action) ? open(args.getString("perspective")) : close(args.getString("window")));
		if (outcome.error() != null) {
			return McpToolResult.error(outcome.error());
		}
		if (outcome.timedOut()) {
			return McpToolResult.of(timedOut(action).toString());
		}
		return McpToolResult.of(outcome.value().toString());
	}

	private static JsonObject open(String perspectiveWanted) {
		String perspectiveId = null;
		if (perspectiveWanted != null) {
			List<IPerspectiveDescriptor> matches = PerspectiveTools.match(perspectiveWanted);
			if (matches.isEmpty()) {
				return refused("opened",
						"No registered perspective matches '%s'. Use eclipse_list_perspectives."
								.formatted(perspectiveWanted));
			}
			if (matches.size() > 1) {
				JsonArray candidates = new JsonArray();
				for (IPerspectiveDescriptor descriptor : matches) {
					candidates.add(PerspectiveTools.describe(descriptor));
				}
				return new JsonObject().put("opened", Boolean.FALSE)
						.put("reason", "'%s' matches %d perspectives; name one of them exactly."
								.formatted(perspectiveWanted, Integer.valueOf(matches.size())))
						.put("candidates", candidates).put("windows", windows());
			}
			perspectiveId = matches.get(0).getId();
		} else {
			perspectiveId = PlatformUI.getWorkbench().getPerspectiveRegistry().getDefaultPerspective();
		}
		try {
			IWorkbenchWindow created = PlatformUI.getWorkbench().openWorkbenchWindow(perspectiveId,
					ResourcesPlugin.getWorkspace().getRoot());
			return new JsonObject().put("opened", Boolean.TRUE)
					.put("perspective", perspectiveId)
					.put("newWindowTitle", created == null || created.getShell() == null ? null
							: created.getShell().getText())
					.put("windows", windows());
		} catch (WorkbenchException e) {
			return new JsonObject().put("opened", Boolean.FALSE)
					.put("perspective", perspectiveId)
					.put("reason", String.valueOf(e.getMessage())).put("windows", windows());
		}
	}

	private static JsonObject close(String wantedTitle) {
		IWorkbenchWindow[] all = PlatformUI.getWorkbench().getWorkbenchWindows();
		if (all.length <= 1) {
			// unconditional: closing the last window shuts the IDE down and ends the
			// server, and no flag can make that recoverable from the client side
			return new JsonObject().put("closed", Boolean.FALSE)
					.put("reason", "Refused: this is the last workbench window, and closing it would shut the IDE down and end this server with it.")
					.put("windows", windows());
		}
		IWorkbenchWindow target;
		if (wantedTitle == null) {
			target = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
			if (target == null) {
				return new JsonObject().put("closed", Boolean.FALSE)
						.put("reason", "There is no active window; pass 'window' with a title or a substring of one.")
						.put("windows", windows());
			}
		} else {
			List<IWorkbenchWindow> matching = new ArrayList<>();
			for (IWorkbenchWindow window : all) {
				Shell shell = window.getShell();
				if (shell != null && wantedTitle.equals(shell.getText())) {
					matching.add(window);
				}
			}
			if (matching.isEmpty()) {
				String needle = wantedTitle.toLowerCase(Locale.ROOT);
				for (IWorkbenchWindow window : all) {
					Shell shell = window.getShell();
					if (shell != null && shell.getText().toLowerCase(Locale.ROOT).contains(needle)) {
						matching.add(window);
					}
				}
			}
			if (matching.isEmpty()) {
				JsonArray candidates = new JsonArray();
				for (IWorkbenchWindow window : all) {
					candidates.add(titles(window));
				}
				return new JsonObject().put("closed", Boolean.FALSE)
						.put("reason", "No window matching '%s'.".formatted(wantedTitle))
						.put("candidates", candidates).put("windows", windows());
			}
			if (matching.size() > 1) {
				JsonArray candidates = new JsonArray();
				for (IWorkbenchWindow window : matching) {
					candidates.add(titles(window));
				}
				return new JsonObject().put("closed", Boolean.FALSE)
						.put("reason", "'%s' matches %d windows; name one of them exactly."
								.formatted(wantedTitle, Integer.valueOf(matching.size())))
						.put("candidates", candidates).put("windows", windows());
			}
			target = matching.get(0);
		}
		// captured before the close, because the shell is disposed by it
		String title = target.getShell() == null ? null : target.getShell().getText();
		boolean wasActive = target.equals(PlatformUI.getWorkbench().getActiveWorkbenchWindow());
		boolean closed = target.close();
		JsonObject result = new JsonObject().put("closed", Boolean.valueOf(closed)).put("title", title)
				.put("wasActive", Boolean.valueOf(wasActive)).put("windows", windows());
		return closed ? result : result.put("reason", "The window refused to close, for example because a save prompt was cancelled.");
	}

	private static JsonObject titles(IWorkbenchWindow window) {
		Shell shell = window.getShell();
		return new JsonObject().put("title", shell == null ? null : shell.getText());
	}

	private static JsonObject refused(String flag, String reason) {
		return new JsonObject().put(flag, Boolean.FALSE).put("reason", reason).put("windows", windows());
	}

	private static JsonObject timedOut(String action) {
		String note = "close".equals(action)
				? "Closing had not finished within %d seconds, most likely because a save prompt for editors with unsaved changes in that window is holding the UI thread. Use eclipse_list_ui_targets to see it and eclipse_dismiss_dialog to answer it; the window may close once it is answered."
				: "Opening had not finished within %d seconds, so nothing was reported.";
		return new JsonObject().put("timedOut", Boolean.TRUE).put("windows", new JsonArray())
				.put("note", note.formatted(Long.valueOf(WINDOW_TIMEOUT_SECONDS)));
	}

	private static JsonArray windows() {
		JsonArray array = new JsonArray();
		IWorkbenchWindow active = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
		for (IWorkbenchWindow window : PlatformUI.getWorkbench().getWorkbenchWindows()) {
			Shell shell = window.getShell();
			array.add(new JsonObject().put("title", shell == null ? null : shell.getText())
					.put("active", Boolean.valueOf(window.equals(active)))
					.put("bounds", shell == null ? null : Bounds.describe(shell.getBounds())));
		}
		return array;
	}
}
