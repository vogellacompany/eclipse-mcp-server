package com.vogella.eclipse.mcp.ui.internal;

import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchPart;
import org.eclipse.ui.IWorkbenchPartReference;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PlatformUI;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Changes the size of what is on screen, so that the states only a size change
 * produces can be reached.
 */
public final class LayoutTools {

	private LayoutTools() {
	}

	/** Moves and resizes a shell, or maximizes it. */
	public static final class SetShellBounds implements IMcpTool {

		@Override
		public String getName() {
			return "eclipse_set_shell_bounds";
		}

		@Override
		public String getDescription() {
			return "Moves, resizes, maximizes, minimizes or restores a window. CHANGES WHAT THE USER SEES. Reports previousBounds, previousMaximized and previousMinimized to restore it. Units are points. minimizeIgnored means the window system refused; with monitor on Wayland check onRequestedMonitor.";
		}

		@Override
		public String getInputSchema() {
			return """
					{
					  "type": "object",
					  "properties": {
					    "shellTitle": {"type":"string","description":"Shell title or substring; default the active shell."},
					    "monitor":    {"type":"integer","minimum":0,"description":"Monitor index from eclipse_get_display_info; x and y are relative to it, centred if omitted."},
					    "x":          {"type":"integer"},
					    "y":          {"type":"integer"},
					    "width":      {"type":"integer","minimum":100,"description":"In points."},
					    "height":     {"type":"integer","minimum":100,"description":"In points."},
					    "maximized":  {"type":"boolean","description":"Applied after any bounds."},
					    "minimized":  {"type":"boolean","description":"Cannot be combined with monitor."}
					  },
					  "additionalProperties": false
					}""";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			String shellTitle = args.getString("shellTitle");
			Integer x = optional(arguments, "x");
			Integer y = optional(arguments, "y");
			Integer width = optional(arguments, "width");
			Integer height = optional(arguments, "height");
			Integer monitorIndex = optional(arguments, "monitor");
			Boolean maximized = flag(arguments, "maximized");
			Boolean minimized = flag(arguments, "minimized");
			if (x == null && y == null && width == null && height == null && maximized == null
					&& minimized == null && monitorIndex == null) {
				return McpToolResult.error("Give at least one of monitor, x, y, width, height, maximized or minimized.");
			}
			if (monitorIndex != null) {
				if (minimized != null) {
					return McpToolResult.error("minimized cannot be combined with monitor.");
				}
				return moveToMonitor(shellTitle, monitorIndex.intValue(), x, y, width, height, maximized, monitor);
			}
			if (minimized == null || UiThread.onUiThread()) {
				return UiThread.call(15, () -> apply(shellTitle, x, y, width, height, maximized, minimized));
			}
			Shell[] target = new Shell[1];
			UiThread.Outcome applied = UiThread.run(15, () -> {
				target[0] = ScreenshotTools.Capture.findShell(Workbenches.display(), shellTitle);
				return apply(shellTitle, x, y, width, height, maximized, minimized);
			});
			if (applied.error() != null) {
				return applied.errorResult();
			}
			if (target[0] == null) {
				return McpToolResult.of(applied.value().toString());
			}
			try {
				// the window manager answers an iconify asynchronously
				Thread.sleep(MINIMIZE_SETTLE_MILLIS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			return UiThread.call(15, () -> readBack(applied.value(), target[0], minimized.booleanValue()));
		}

		private static final long MINIMIZE_SETTLE_MILLIS = 500;

		private static McpToolResult moveToMonitor(String shellTitle, int index, Integer x, Integer y,
				Integer width, Integer height, Boolean maximized, IProgressMonitor monitor) {
			MonitorPlacement.Ui ui = step -> {
				UiThread.Outcome outcome = UiThread.run(5, () -> {
					step.run();
					return new JsonObject();
				});
				if (outcome.error() != null) {
					throw new IllegalStateException(outcome.error());
				}
			};
			try {
				Shell[] shell = new Shell[1];
				ui.run(() -> shell[0] = ScreenshotTools.Capture.findShell(Workbenches.display(), shellTitle));
				JsonObject result = shell[0] == null ? noShell(shellTitle)
						: MonitorPlacement.move(ui, shell[0], index, x, y, width, height, maximized, monitor);
				return McpToolResult.of(result.toString());
			} catch (IllegalStateException e) {
				return McpToolResult.error(e.getMessage());
			}
		}

		private static JsonObject noShell(String shellTitle) {
			return new JsonObject().put("changed", Boolean.FALSE)
					.put("reason", shellTitle == null
							? "This IDE has no window to resize."
							: "No shell matching '%s'.".formatted(shellTitle));
		}

		private static JsonObject apply(String shellTitle, Integer x, Integer y, Integer width, Integer height,
				Boolean maximized, Boolean minimized) {
			Display display = Workbenches.display();
			Shell shell = ScreenshotTools.Capture.findShell(display, shellTitle);
			if (shell == null) {
				return noShell(shellTitle);
			}
			Rectangle before = shell.getBounds();
			boolean wasMaximized = shell.getMaximized();
			boolean wasMinimized = minimizedState(shell);
			// bounds first, then the maximized flag, so that passing both means "restore
			// to this size" rather than the two fighting
			if (x != null || y != null || width != null || height != null) {
				if (wasMaximized) {
					shell.setMaximized(false);
				}
				shell.setBounds(x == null ? before.x : x.intValue(), y == null ? before.y : y.intValue(),
						width == null ? before.width : width.intValue(),
						height == null ? before.height : height.intValue());
			}
			if (maximized != null) {
				shell.setMaximized(maximized.booleanValue());
			}
			if (minimized != null) {
				shell.setMinimized(minimized.booleanValue());
			}
			shell.layout(true, true);
			Rectangle after = shell.getBounds();
			JsonObject result = new JsonObject().put("changed", Boolean.TRUE)
					.put("title", shell.getText())
					.put("previousBounds", Bounds.describe(before))
					.put("previousMaximized", Boolean.valueOf(wasMaximized))
					.put("previousMinimized", Boolean.valueOf(wasMinimized))
					.put("bounds", Bounds.describe(after))
					.put("maximized", Boolean.valueOf(shell.getMaximized()))
					.put("note",
							"Pass previousBounds, previousMaximized and previousMinimized back to put the window as it was.");
			return minimized == null ? result : withMinimized(result, shell, minimized.booleanValue());
		}

		private static JsonObject readBack(JsonObject applied, Shell shell, boolean requested) {
			if (shell.isDisposed()) {
				return applied.put("shellClosed", Boolean.TRUE);
			}
			return withMinimized(applied.put("bounds", Bounds.describe(shell.getBounds()))
					.put("maximized", Boolean.valueOf(shell.getMaximized())), shell, requested);
		}

		private static JsonObject withMinimized(JsonObject result, Shell shell, boolean requested) {
			Boolean actual = NativeWindowState.minimized(shell);
			result.put("minimized", Boolean.valueOf(actual != null ? actual.booleanValue() : shell.getMinimized()))
					.put("minimizedSource", actual != null ? "windowSystem" : "swt");
			if (actual != null && actual.booleanValue() != requested) {
				result.put("changed", Boolean.FALSE)
						.put(requested ? "minimizeIgnored" : "restoreIgnored", Boolean.TRUE)
						.put("reason", requested
								? "The window system did not iconify the window; without a window manager, as under a bare Xvfb, an iconify request is ignored."
								: "The window system still reports the window iconified.");
			}
			return result;
		}

		private static boolean minimizedState(Shell shell) {
			Boolean actual = NativeWindowState.minimized(shell);
			return actual != null ? actual.booleanValue() : shell.getMinimized();
		}

		private static Boolean flag(Map<String, Object> arguments, String name) {
			return arguments != null && arguments.get(name) instanceof Boolean value ? value : null;
		}

		private static Integer optional(Map<String, Object> arguments, String name) {
			if (arguments == null || !(arguments.get(name) instanceof Number number)) {
				return null;
			}
			return Integer.valueOf(number.intValue());
		}
	}

	/** Maximizes, minimizes, restores or activates a part. */
	public static final class SetPartState implements IMcpTool {

		@Override
		public String getName() {
			return "eclipse_set_part_state";
		}

		@Override
		public String getDescription() {
			return "Maximizes, minimizes, restores or activates a view or editor part. CHANGES WHAT THE USER SEES. Reports the previous state.";
		}

		@Override
		public String getInputSchema() {
			return """
					{
					  "type": "object",
					  "properties": {
					    "part":  {"type":"string","description":"Part id from eclipse_list_ui_targets; id@editor input path or title if several."},
					    "state": {"type":"string","enum":["maximized","minimized","restored","activated"],"description":"Omit to only activate. activated reports focusGiven and keeps the window state."}
					  },
					  "required": ["part"],
					  "additionalProperties": false
					}""";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			String partId = args.getString("part");
			if (partId == null || partId.isBlank()) {
				return McpToolResult.error("Give the 'part' id. Use eclipse_list_ui_targets.");
			}
			String state = args.getString("state", "activated");
			return UiThread.call(15, () -> apply(partId, state));
		}

		private static JsonObject apply(String partId, String state) {
			IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
			IWorkbenchPage page = window == null ? null : window.getActivePage();
			if (page == null) {
				return new JsonObject().put("changed", Boolean.FALSE).put("reason", "There is no active page.");
			}
			IWorkbenchPartReference reference;
			try {
				reference = PartAddress.find(page, partId);
			} catch (IllegalStateException e) {
				return new JsonObject().put("changed", Boolean.FALSE).put("reason", e.getMessage());
			}
			if (reference == null) {
				return new JsonObject().put("changed", Boolean.FALSE)
						.put("reason", "No open part '%s'. Use eclipse_list_ui_targets.".formatted(partId));
			}
			String previous = nameOf(page.getPartState(reference));
			JsonObject result = new JsonObject().put("changed", Boolean.TRUE)
					.put("part", partId)
					.put("requested", state)
					.put("previousState", previous);
			if ("activated".equals(state)) {
				// activating is not one of the three window states, so reporting only
				// 'state' back reads as if the request had been ignored
				IWorkbenchPart part = reference.getPart(true);
				if (part != null) {
					page.activate(part);
				}
				result.put("changed", Boolean.valueOf(part != null))
						.put("focusGiven", Boolean.valueOf(part != null))
						.put("state", nameOf(page.getPartState(reference)))
						.put("note", part == null
								? "The part could not be created, so nothing was focused. Its window state is unchanged."
								: "activated is not a window state: the part was brought to the front and given focus, and 'state' is the window state it kept. Only maximized, minimized and restored are window states.");
				return result;
			}
			page.setPartState(reference, stateOf(state));
			return result.put("state", nameOf(page.getPartState(reference)))
					.put("note", "Pass previousState back to put it as it was.");
		}

		private static int stateOf(String state) {
			return switch (state) {
			case "maximized" -> IWorkbenchPage.STATE_MAXIMIZED;
			case "minimized" -> IWorkbenchPage.STATE_MINIMIZED;
			default -> IWorkbenchPage.STATE_RESTORED;
			};
		}

		private static String nameOf(int state) {
			return switch (state) {
			case IWorkbenchPage.STATE_MAXIMIZED -> "maximized";
			case IWorkbenchPage.STATE_MINIMIZED -> "minimized";
			default -> "restored";
			};
		}
	}
}
