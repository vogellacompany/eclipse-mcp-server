package com.vogella.eclipse.mcp.ui.internal;

import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Widget;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/** Opens or closes a tree row, so what is under it becomes addressable. */
public final class ExpandRowTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_expand_row"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Expands or collapses a Tree row, firing the Expand event so child rows are created. CHANGES WHAT IS ON SCREEN. Name the row by path or find label path. Reread the widget tree for the new row paths."; //$NON-NLS-1$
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
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String partId = args.getString("part"); //$NON-NLS-1$
		String shellTitle = Shells.spec(args);
		String path = args.getString("path"); //$NON-NLS-1$
		String find = args.getString("find"); //$NON-NLS-1$
		if (find == null && (path == null || path.isBlank())) {
			return McpToolResult.error(
					"The argument 'path' or 'find' is required; eclipse_get_widget_tree with includeRows reports the row paths."); //$NON-NLS-1$
		}
		boolean expand = args.getBoolean("expand", true); //$NON-NLS-1$
		int depth = args.getInt("depth", 1, 1, 10); //$NON-NLS-1$
		return UiThread.call(15, () -> apply(partId, shellTitle, path, find, expand, depth));
	}

	private static JsonObject apply(String partId, String shellTitle, String path, String find, boolean expand,
			int depth) {
		Control root = WidgetTools.rootOf(partId, shellTitle, false);
		if (root == null) {
			return new JsonObject().put("expanded", Boolean.FALSE) //$NON-NLS-1$
					.put("reason", "No such part or shell, or the part is not open. Use eclipse_list_ui_targets."); //$NON-NLS-1$ //$NON-NLS-2$
		}
		if (find == null) {
			return apply(WidgetTools.resolve(root, path), path, expand, depth);
		}
		WidgetLocator.Located found = WidgetLocator.locate(root, path, find, WidgetLocator.Target.TREE_ROW);
		if (found.widget() == null) {
			return found.describe(new JsonObject().put("expanded", Boolean.FALSE)); //$NON-NLS-1$
		}
		return found.describe(apply(found.widget(), found.path(), expand, depth));
	}

	private static JsonObject apply(Widget target, String path, boolean expand, int depth) {
		if (target == null) {
			return new JsonObject().put("expanded", Boolean.FALSE) //$NON-NLS-1$
					.put("reason", //$NON-NLS-1$
							"The path '%s' does not resolve under this part. Only rows a tree has created have a path, so a row under a collapsed node cannot be named until its parent is opened." //$NON-NLS-1$
									.formatted(path));
		}
		if (!(target instanceof org.eclipse.swt.widgets.TreeItem row)) {
			return new JsonObject().put("expanded", Boolean.FALSE) //$NON-NLS-1$
					.put("reason", //$NON-NLS-1$
							"'%s' is a %s, not a tree row. Row paths carry an r prefix and come from eclipse_get_widget_tree with includeRows." //$NON-NLS-1$
									.formatted(path, target.getClass().getSimpleName()));
		}
		int before = row.getItemCount();
		int opened = expand ? open(row, depth) : 0;
		if (!expand) {
			collapse(row);
		}
		return new JsonObject().put("expanded", Boolean.valueOf(row.getExpanded())) //$NON-NLS-1$
				.put("path", path) //$NON-NLS-1$
				.put("text", row.getText()) //$NON-NLS-1$
				.put("childCountBefore", Integer.valueOf(before)) //$NON-NLS-1$
				.put("childCount", Integer.valueOf(row.getItemCount())) //$NON-NLS-1$
				.put("rowsOpened", Integer.valueOf(opened)) //$NON-NLS-1$
				.put("note", //$NON-NLS-1$
						"The child rows exist now and did not before, so their paths are new: ask eclipse_get_widget_tree with includeRows again to read them, then eclipse_set_selection to select one."); //$NON-NLS-1$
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
	private static int open(org.eclipse.swt.widgets.TreeItem row, int depth) {
		if (depth <= 0) {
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
				opened += open(child, depth - 1);
			}
		}
		return opened;
	}
}
