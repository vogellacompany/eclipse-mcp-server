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

/** Selects a tab, whatever kind of editor happens to be behind it. */
public final class SelectTabTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_select_tab";
	}

	@Override
	public String getDescription() {
		return "Selects a CTabFolder or TabFolder tab, e.g. a page of a multi page editor, so it gets rendered. Name it by path or find text. CHANGES WHAT IS ON SCREEN.";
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
				    "path":{"type":"string","description":"Tab item path from eclipse_get_widget_tree with includeItems, or folder path with index; with find, the widget to search below."},
				    "find":{"type":"string","description":"Tab text instead of path; not with index."},
				    "index":{"type":"integer","minimum":0,"maximum":200,"description":"Item index when path is the folder."},
				    "notify":{"type":"boolean","default":true,"description":"Fire the selection event; without it the page may not be built."}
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
		if (path == null && find == null) {
			return McpToolResult.error("The argument 'path' or 'find' is required; eclipse_get_widget_tree with includeItems reports the paths.");
		}
		if (find != null && args.has("index")) {
			return McpToolResult.error("'index' goes with the path of a folder, not with 'find'.");
		}
		Integer index = args.has("index") ? Integer.valueOf(args.getInt("index", 0, 0, 200)) : null;
		return UiThread.call(15,
				() -> select(partId, shellTitle, path, find, index, args.getBoolean("notify", true)));
	}

	private static JsonObject select(String partId, String shellTitle, String path, String find, Integer index,
			boolean notify) {
		Control root = WidgetTools.rootOf(partId, shellTitle, false);
		if (root == null) {
			return new JsonObject().put("selected", Boolean.FALSE)
					.put("reason", "No such part or shell, or the part is not open. Use eclipse_list_ui_targets.");
		}
		if (find != null) {
			WidgetLocator.Located found = WidgetLocator.locate(root, path, find, WidgetLocator.Target.TAB);
			if (found.widget() == null) {
				return found.describe(new JsonObject().put("selected", Boolean.FALSE));
			}
			return found.describe(select(found.widget(), found.path(), notify));
		}
		Widget target = WidgetTools.resolve(root, path);
		if (target == null) {
			return new JsonObject().put("selected", Boolean.FALSE)
					.put("reason", "The path '%s' does not resolve under this part.".formatted(path));
		}
		if (index != null) {
			Widget[] items = WidgetTools.itemsOf(target);
			if (index.intValue() >= items.length) {
				return new JsonObject().put("selected", Boolean.FALSE)
						.put("reason", "That folder has %d items, so index %d is out of range."
								.formatted(Integer.valueOf(items.length), index));
			}
			target = items[index.intValue()];
		}
		return select(target, path, notify);
	}

	private static JsonObject select(Widget target, String path, boolean notify) {
		return switch (target) {
		case org.eclipse.swt.custom.CTabItem item -> apply(item.getParent(), item, notify);
		case org.eclipse.swt.widgets.TabItem item -> apply(item.getParent(), item, notify);
		default -> new JsonObject().put("selected", Boolean.FALSE)
				.put("reason",
						"'%s' is a %s, not a tab item. Ask eclipse_get_widget_tree with includeItems for the item paths, which carry an i prefix."
								.formatted(path, target.getClass().getSimpleName()));
		};
	}

	public static JsonObject apply(org.eclipse.swt.custom.CTabFolder folder,
			org.eclipse.swt.custom.CTabItem item, boolean notify) {
		int before = folder.getSelectionIndex();
		// read first: building the page can rebuild the folder's items
		String text = item.getText();
		folder.setSelection(item);
		String failure = notify ? fire(folder, item) : null;
		if (folder.isDisposed()) {
			return report(before, -1, text, notify, failure, true);
		}
		folder.layout(true, true);
		return report(before, folder.getSelectionIndex(), text, notify, failure, false);
	}

	public static JsonObject apply(org.eclipse.swt.widgets.TabFolder folder,
			org.eclipse.swt.widgets.TabItem item, boolean notify) {
		int before = folder.getSelectionIndex();
		// read first: building the page can rebuild the folder's items
		String text = item.getText();
		folder.setSelection(item);
		String failure = notify ? fire(folder, item) : null;
		if (folder.isDisposed()) {
			return report(before, -1, text, notify, failure, true);
		}
		folder.layout(true, true);
		return report(before, folder.getSelectionIndex(), text, notify, failure, false);
	}

	/**
	 * The part that setSelection does not do.
	 * <p>
	 * SWT fires nothing for a programmatic selection, and an editor that builds
	 * its page in the selection listener therefore leaves the page empty: the tab
	 * is highlighted, the content is not there, and a screenshot shows the gap
	 * rather than the page.
	 */
	private static String fire(Widget folder, Widget item) {
		org.eclipse.swt.widgets.Event event = new org.eclipse.swt.widgets.Event();
		event.widget = folder;
		event.item = item;
		try {
			folder.notifyListeners(org.eclipse.swt.SWT.Selection, event);
			return null;
		} catch (RuntimeException e) {
			// the tab has switched by now, so this is not a failed call
			return e.toString();
		}
	}

	private static JsonObject report(int before, int after, String text, boolean notified, String failure,
			boolean folderDisposed) {
		JsonObject answer = new JsonObject().put("selected", Boolean.TRUE)
				.put("previousIndex", Integer.valueOf(before))
				.put("index", Integer.valueOf(after))
				.put("text", text)
				.put("listenersNotified", Boolean.valueOf(notified));
		if (failure != null) {
			answer.put("listenerFailure", failure);
		}
		if (folderDisposed) {
			return answer.put("folderDisposed", Boolean.TRUE).put("note",
					"A listener disposed the tab folder, so its paths are gone: ask eclipse_get_widget_tree again.");
		}
		return answer.put("note",
				"The page is rendered now, so eclipse_screenshot and eclipse_get_widget_tree report it with real bounds. Selecting another tab hides it again the same way.");
	}
}
