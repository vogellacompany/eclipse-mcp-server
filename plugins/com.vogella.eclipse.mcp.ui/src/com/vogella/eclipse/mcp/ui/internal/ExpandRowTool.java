package com.vogella.eclipse.mcp.ui.internal;

import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Widget;

import com.vogella.eclipse.mcp.core.Deadline;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/** Opens or closes a tree row, so what is under it becomes addressable. */
public final class ExpandRowTool implements IMcpTool {

	/** Every opened row computes its children on the UI thread, which a deep tree of jars would hold for minutes. */
	private static final int MAX_OPENED = 500;

	private static final long MAX_MILLIS = 5_000;

	@Override
	public String getName() {
		return "eclipse_expand_row";
	}

	@Override
	public String getDescription() {
		return "Expands or collapses a Tree row, firing the Expand event so child rows are created. CHANGES WHAT IS ON SCREEN. Name the row by path or find label path. Reread the widget tree for the new row paths.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "part":{"type":"string","description":"Part id the path is rooted in; id@editor input path or title if ambiguous."},
				    "shellTitle":{"type":"string","description":"Shell title substring; omit part and shell for the active shell."},
				    "shell":{"type":"string","description":"'popup', index from eclipse_list_ui_targets, or bounds. Wins over shellTitle."},
				    "path":{"type":"string","description":"Row path from eclipse_get_widget_tree with includeRows, e.g. 0/1/r1/r2; with find, the widget to search below."},
				    "find":{"type":"string","description":"Row label path A/B/C instead of path; exact matches first."},
				    "expand":{"type":"boolean","default":true,"description":"False collapses."},
				    "depth":{"type":"integer","default":1,"minimum":1,"maximum":10,"description":"Levels to open."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String partId = args.getString("part");
		String shellTitle = Shells.spec(args);
		String path = args.getString("path");
		String find = args.getString("find");
		if (find == null && (path == null || path.isBlank())) {
			return McpToolResult.error(
					"The argument 'path' or 'find' is required; eclipse_get_widget_tree with includeRows reports the row paths.");
		}
		boolean expand = args.getBoolean("expand", true);
		int depth = args.getInt("depth", 1, 1, 10);
		return UiThread.call(15, () -> apply(partId, shellTitle, path, find, expand, depth));
	}

	private static JsonObject apply(String partId, String shellTitle, String path, String find, boolean expand,
			int depth) {
		Control root = WidgetTools.rootOf(partId, shellTitle, false);
		if (root == null) {
			return new JsonObject().put("expanded", Boolean.FALSE)
					.put("reason", "No such part or shell, or the part is not open. Use eclipse_list_ui_targets.");
		}
		if (find == null) {
			return apply(WidgetTools.resolve(root, path), path, expand, depth);
		}
		WidgetLocator.Located found = WidgetLocator.locate(root, path, find, WidgetLocator.Target.TREE_ROW);
		if (found.widget() == null) {
			return found.describe(new JsonObject().put("expanded", Boolean.FALSE));
		}
		return found.describe(apply(found.widget(), found.path(), expand, depth));
	}

	private static JsonObject apply(Widget target, String path, boolean expand, int depth) {
		if (target == null) {
			return new JsonObject().put("expanded", Boolean.FALSE)
					.put("reason",
							"The path '%s' does not resolve under this part. Only rows a tree has created have a path, so a row under a collapsed node cannot be named until its parent is opened."
									.formatted(path));
		}
		if (!(target instanceof org.eclipse.swt.widgets.TreeItem row)) {
			return new JsonObject().put("expanded", Boolean.FALSE)
					.put("reason",
							"'%s' is a %s, not a tree row. Row paths carry an r prefix and come from eclipse_get_widget_tree with includeRows."
									.formatted(path, target.getClass().getSimpleName()));
		}
		int before = row.getItemCount();
		Deadline deadline = Deadline.inMillis(MAX_MILLIS);
		int opened = expand ? open(row, depth, 0, deadline) : 0;
		boolean truncated = opened >= MAX_OPENED || expand && depth > 1 && deadline.passed();
		if (!expand) {
			collapse(row);
		}
		return new JsonObject().put("expanded", Boolean.valueOf(row.getExpanded()))
				.put("path", path)
				.put("text", row.getText())
				.put("childCountBefore", Integer.valueOf(before))
				.put("childCount", Integer.valueOf(row.getItemCount()))
				.put("rowsOpened", Integer.valueOf(opened))
				.put("truncated", truncated ? Boolean.TRUE : null)
				.put("note", !expand ? null
						: truncated ? "Opening every level would hold up the UI for too long, so it stopped early. Open the rows that matter one by one."
								: "The child rows can be new, and so are their paths: ask eclipse_get_widget_tree with includeRows again to read them, then eclipse_set_selection to select one.");
	}

	/** Collapses a row, telling the viewer as a click on the handle does. */
	private static void collapse(org.eclipse.swt.widgets.TreeItem row) {
		org.eclipse.swt.widgets.Event event = new org.eclipse.swt.widgets.Event();
		event.item = row;
		event.widget = row.getParent();
		row.setExpanded(false);
		row.getParent().notifyListeners(org.eclipse.swt.SWT.Collapse, event);
	}

	/**
	 * Opens a row and, to {@code depth} levels, whatever it turned out to hold.
	 * <p>
	 * The Expand event is fired before the flag is set because a JFace viewer
	 * creates the child rows in its own SWT.Expand listener; setting the flag
	 * alone leaves a node that looks open with nothing under it, which is exactly
	 * the state a caller cannot tell from a genuine leaf.
	 */
	private static int open(org.eclipse.swt.widgets.TreeItem row, int depth, int alreadyOpened, Deadline deadline) {
		if (depth <= 0 || alreadyOpened >= MAX_OPENED || deadline.passed()) {
			return 0;
		}
		org.eclipse.swt.widgets.Event event = new org.eclipse.swt.widgets.Event();
		event.item = row;
		event.widget = row.getParent();
		row.getParent().notifyListeners(org.eclipse.swt.SWT.Expand, event);
		row.setExpanded(true);
		int opened = 1;
		for (org.eclipse.swt.widgets.TreeItem child : row.getItems()) {
			if (child.getItemCount() > 0) {
				opened += open(child, depth - 1, alreadyOpened + opened, deadline);
			}
		}
		return opened;
	}
}
