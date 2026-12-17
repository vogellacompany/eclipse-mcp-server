package com.vogella.eclipse.mcp.ui.internal;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Widget;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/** Lists the widgets of a part, so their paths can be read off rather than guessed. */
public final class GetWidgetTreeTool implements IMcpTool {

	/** The default depth, deep enough for a view's own widgets and not for the whole window. */
	private static final int DEFAULT_DEPTH = 6;

	@Override
	public String getName() {
		return "eclipse_get_widget_tree"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Lists the SWT widget tree of a part or shell: class, bounds, CSS id and class, and the path other UI tools take. Use boundsInShell for shell screenshots and boundsInDisplay for clicks; bounds is parent relative. Read only."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "part":{"type":"string","description":"Part id from eclipse_list_ui_targets; omit to walk a shell. id@editor input path or title if ambiguous."},
				    "shellTitle":{"type":"string","description":"Shell title substring."},
				    "shell":{"type":"string","description":"'popup', index from eclipse_list_ui_targets, or bounds. Wins over shellTitle."},
				    "path":{"type":"string","description":"Start from this widget, e.g. 0/2."},
				    "filter":{"type":"string","description":"Class name substring to report."},
				    "includeToolbar":{"type":"boolean","default":false,"description":"Start at the part stack, where view toolbars and tabs are."},
				    "includeItems":{"type":"boolean","default":false,"description":"Also Items (ToolItem, tabs, columns), paths like 2/i0."},
				    "includeRows":{"type":"boolean","default":false,"description":"Also Tree/Table rows, paths like 0/r2, with checked and grayed in a CHECK one. Children of collapsed nodes are absent until expanded."},
				    "includeMetrics":{"type":"boolean","default":false,"description":"Also computed size, border, font, trim and native handle per control."},
				    "maxDepth":{"type":"integer","default":6,"minimum":1,"maximum":30},
				    "maxResults":{"type":"integer","default":200,"minimum":1,"maximum":2000}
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
		String filter = args.getString("filter"); //$NON-NLS-1$
		int maxDepth = args.getInt("maxDepth", DEFAULT_DEPTH, 1, 30); //$NON-NLS-1$
		int maxResults = args.getInt("maxResults", 200, 1, 2000); //$NON-NLS-1$
		return UiThread.call(15, () -> collect(partId, shellTitle, path, filter, maxDepth, maxResults,
				args.getBoolean("includeToolbar", false), args.getBoolean("includeItems", false), //$NON-NLS-1$ //$NON-NLS-2$
				args.getBoolean("includeRows", false), args.getBoolean("includeMetrics", false))); //$NON-NLS-1$ //$NON-NLS-2$
	}

	private static JsonObject collect(String partId, String shellTitle, String path, String filter, int maxDepth,
			int maxResults, boolean includeToolbar, boolean includeItems, boolean includeRows, boolean includeMetrics) {
		Control root = WidgetTools.rootOf(partId, shellTitle, includeToolbar);
		if (root == null) {
			return new JsonObject().put("found", Boolean.FALSE) //$NON-NLS-1$
					.put("reason", //$NON-NLS-1$
							"No such part or shell, or the part is not open. Use eclipse_list_ui_targets.");
		}
		Widget start = WidgetTools.resolve(root, path);
		if (start == null) {
			return new JsonObject().put("found", Boolean.FALSE) //$NON-NLS-1$
					.put("reason", "The path '%s' does not resolve under this part.".formatted(path)); //$NON-NLS-1$ //$NON-NLS-2$
		}
		String needle = filter == null ? null : filter.toLowerCase(Locale.ROOT);
		JsonArray widgets = new JsonArray();
		int[] total = { 0 };
		walk(start, path == null ? "" : path.strip(), 0, maxDepth, needle, maxResults, includeItems, includeRows, //$NON-NLS-1$
				includeMetrics, widgets, total);
		return new JsonObject().put("found", Boolean.TRUE) //$NON-NLS-1$
				.put("root", start.getClass().getName()) //$NON-NLS-1$
				.put("total", Integer.valueOf(total[0])) //$NON-NLS-1$
				.put("truncated", Boolean.valueOf(total[0] > widgets.size())) //$NON-NLS-1$
				.put("widgets", widgets); //$NON-NLS-1$
	}

	private static final int MAX_TEXT = 200;

	private static void walk(Widget widget, String path, int depth, int maxDepth, String needle, int maxResults,
			boolean includeItems, boolean includeRows, boolean includeMetrics, JsonArray into, int[] total) {
		boolean wanted = needle == null
				|| widget.getClass().getSimpleName().toLowerCase(Locale.ROOT).contains(needle);
		if (wanted) {
			total[0]++;
			if (into.size() < maxResults) {
				JsonObject node = CssStyling.describe(widget).put("path", path.isEmpty() ? "/" : path) //$NON-NLS-1$ //$NON-NLS-2$
						.put("kind", WidgetTools.kindOf(widget)) //$NON-NLS-1$
						.put("class", widget.getClass().getName()) //$NON-NLS-1$
						.put("text", textOf(widget)) //$NON-NLS-1$
						.put("toolTip", toolTipOf(widget)) //$NON-NLS-1$
						.put("bounds", WidgetTools.bounds(widget)) //$NON-NLS-1$
						.put("visible", widget instanceof Control control ? Boolean.valueOf(control.isVisible()) //$NON-NLS-1$
								: null);
				if (textOf(widget) == null) {
					node.put("accessibleName", AccessibleNames.of(widget)); //$NON-NLS-1$
				}
				WidgetTools.addPlacement(node, widget);
				if (includeMetrics && widget instanceof Control control) {
					node.put("metrics", ControlMetrics.of(control)); //$NON-NLS-1$
				}
				into.add(node);
			}
		}
		if (depth >= maxDepth) {
			return;
		}
		if (includeItems) {
			Widget[] items = WidgetTools.itemsOf(widget);
			for (int i = 0; i < items.length; i++) {
				walk(items[i], path.isEmpty() ? "i" + i : path + "/i" + i, depth + 1, maxDepth, needle, //$NON-NLS-1$ //$NON-NLS-2$
						maxResults, includeItems, includeRows, includeMetrics, into, total);
			}
		}
		if (includeRows) {
			addRows(widget, path, needle, maxResults, into, total);
		}
		if (!(widget instanceof Composite composite)) {
			return;
		}
		Control[] children = composite.getChildren();
		for (int i = 0; i < children.length; i++) {
			walk(children[i], path.isEmpty() ? String.valueOf(i) : path + "/" + i, depth + 1, maxDepth, needle, //$NON-NLS-1$
					maxResults, includeItems, includeRows, includeMetrics, into, total);
		}
	}

	/**
	 * The rows of a Table or Tree, with bounds and the shell-relative bounds.
	 * <p>
	 * Descends into the children of an EXPANDED tree node, so a nested row has a
	 * path of its own. A collapsed node is reported with childCount and expanded
	 * false rather than descended into, because SWT has not created its children
	 * yet, so a caller can tell a leaf from a node it has to open first.
	 */
	private static void addRows(Widget widget, String path, String needle, int maxResults, JsonArray into,
			int[] total) {
		org.eclipse.swt.widgets.Item[] rows;
		org.eclipse.swt.widgets.Control table;
		Set<Widget> selected = new HashSet<>();
		if (widget instanceof org.eclipse.swt.widgets.Table t) {
			rows = t.getItems();
			table = t;
			selected.addAll(Arrays.asList(t.getSelection()));
		} else if (widget instanceof org.eclipse.swt.widgets.Tree t) {
			rows = t.getItems();
			table = t;
			selected.addAll(Arrays.asList(t.getSelection()));
		} else {
			return;
		}
		// a row is reported even under a class filter that a Table did not match, so
		// the caller that asked for rows gets them; the filter still gates controls
		boolean wanted = needle == null || "tableitem".contains(needle) || "treeitem".contains(needle); //$NON-NLS-1$ //$NON-NLS-2$
		if (!wanted) {
			return;
		}
		emitRows(rows, table, path, selected, maxResults, into, total);
	}

	/** One level of rows, then the children of whichever of them are open. */
	private static void emitRows(org.eclipse.swt.widgets.Item[] rows, org.eclipse.swt.widgets.Control table,
			String path, Set<Widget> selected, int maxResults, JsonArray into, int[] total) {
		Shell shell = table.getShell();
		for (int i = 0; i < rows.length; i++) {
			String rowPath = path + "/r" + i; //$NON-NLS-1$ //$NON-NLS-2$
			boolean node = rows[i] instanceof org.eclipse.swt.widgets.TreeItem;
			int children = node ? ((org.eclipse.swt.widgets.TreeItem) rows[i]).getItemCount() : 0;
			boolean expanded = node && ((org.eclipse.swt.widgets.TreeItem) rows[i]).getExpanded();
			total[0]++;
			// past maxResults a row is only counted, since its bounds and text are a native call each
			if (into.size() < maxResults) {
				org.eclipse.swt.graphics.Rectangle rowBounds = rowBounds(rows[i]);
				org.eclipse.swt.graphics.Rectangle inShell = WidgetTools.mapToCapture(table.getDisplay(), table, shell, rowBounds);
				JsonObject row = new JsonObject().put("path", rowPath) //$NON-NLS-1$
						.put("kind", "row") //$NON-NLS-1$ //$NON-NLS-2$
						.put("class", rows[i].getClass().getName()) //$NON-NLS-1$
						.put("text", rows[i].getText()) //$NON-NLS-1$
						.put("selected", Boolean.valueOf(selected.contains(rows[i]))) //$NON-NLS-1$
						.put("bounds", //$NON-NLS-1$
								Bounds.describe(rowBounds)) //$NON-NLS-1$
						.put("boundsInShell", Bounds.describe(inShell)) //$NON-NLS-1$
						.put("boundsInDisplay", Bounds.describe(table.getDisplay().map(table, null, rowBounds))); //$NON-NLS-1$
				if ((table.getStyle() & SWT.CHECK) != 0) {
					boolean checked = node ? ((org.eclipse.swt.widgets.TreeItem) rows[i]).getChecked()
							: ((org.eclipse.swt.widgets.TableItem) rows[i]).getChecked();
					boolean grayed = node ? ((org.eclipse.swt.widgets.TreeItem) rows[i]).getGrayed()
							: ((org.eclipse.swt.widgets.TableItem) rows[i]).getGrayed();
					row.put("checked", Boolean.valueOf(checked)).put("grayed", Boolean.valueOf(grayed)); //$NON-NLS-1$ //$NON-NLS-2$
				}
				JsonArray cells = WidgetTools.cellsOf(rows[i]);
				if (cells != null) {
					row.put("cells", cells); //$NON-NLS-1$
				}
				if (node) {
					row.put("childCount", Integer.valueOf(children)) //$NON-NLS-1$
							.put("expanded", Boolean.valueOf(expanded)); //$NON-NLS-1$
					if (children > 0 && !expanded) {
						row.put("collapsedNote", //$NON-NLS-1$
								"This node has children that are NOT rows yet, so no path here addresses them. Open it with eclipse_expand_row and ask again."); //$NON-NLS-1$
					}
				}
				into.add(row);
			}
			if (expanded && children > 0) {
				emitRows(((org.eclipse.swt.widgets.TreeItem) rows[i]).getItems(), table, rowPath, selected,
						maxResults, into, total);
			}
		}
	}

	private static org.eclipse.swt.graphics.Rectangle rowBounds(org.eclipse.swt.widgets.Item item) {
		return switch (item) {
		case org.eclipse.swt.widgets.TableItem row -> row.getBounds();
		case org.eclipse.swt.widgets.TreeItem row -> row.getBounds();
		default -> null;
		};
	}

	/** A widget's label or content, which is usually the only readable thing about it. */
	private static String textOf(Widget widget) {
		String text = switch (widget) {
		case org.eclipse.swt.widgets.Item item -> item.getText();
		case org.eclipse.swt.widgets.Label label -> label.getText();
		case org.eclipse.swt.widgets.Button button -> button.getText();
		// only the head: an editor's getText copies the whole document for one node
		case org.eclipse.swt.widgets.Text field -> field.getCharCount() == 0 ? null
				: field.getText(0, Math.min(field.getCharCount(), MAX_TEXT + 1) - 1);
		case org.eclipse.swt.custom.StyledText field -> field.getCharCount() == 0 ? null
				: field.getTextRange(0, Math.min(field.getCharCount(), MAX_TEXT + 1));
		case org.eclipse.swt.widgets.Combo combo -> combo.getText();
		case org.eclipse.swt.widgets.Link link -> link.getText();
		case org.eclipse.swt.widgets.Group group -> group.getText();
		case org.eclipse.swt.custom.CLabel label -> label.getText();
		default -> null;
		};
		if (text == null || text.isEmpty()) {
			return null;
		}
		// an editor's whole document would drown the tree it is one node of
		return text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) + "..." : text; //$NON-NLS-1$
	}

	/** The tooltip, which is the only thing that tells icon-only tool items apart. */
	private static String toolTipOf(Widget widget) {
		String tip = switch (widget) {
		case org.eclipse.swt.widgets.ToolItem item -> item.getToolTipText();
		case org.eclipse.swt.widgets.Control control -> control.getToolTipText();
		default -> null;
		};
		return tip == null || tip.isEmpty() ? null : tip;
	}
}
