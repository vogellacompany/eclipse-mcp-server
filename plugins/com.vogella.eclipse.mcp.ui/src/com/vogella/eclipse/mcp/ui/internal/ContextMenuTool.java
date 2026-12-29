package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Menu;
import org.eclipse.swt.widgets.MenuItem;
import org.eclipse.swt.widgets.Widget;
import org.eclipse.ui.IWorkbenchPart;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reports the context menu of a part without opening it on screen.
 */
public final class ContextMenuTool implements IMcpTool {

	private static final long UI_TIMEOUT_SECONDS = 15;

	@Override
	public String getName() {
		return "eclipse_get_context_menu";
	}

	@Override
	public String getDescription() {
		return "Reports what a part's context menu shows for the current selection: label, enablement and command per entry. Changes nothing and shows nothing on screen, so the menu need not be open; eclipse_get_open_menus reads one that is.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "part":       {"type":"string","description":"Defaults to the active part; id@editor input path or title if several."},
				    "path":       {"type":"string","description":"Only this submenu, by label, nested with /, e.g. 'Team/Advanced'; a / or \\\\ inside a label is escaped with \\\\, as inPath shows."},
				    "widget":     {"type":"string","description":"Widget path in the part; defaults to the focus control, then the viewer."},
				    "maxDepth":   {"type":"integer","default":2,"minimum":1,"maximum":6,"description":"Submenu levels to open."},
				    "maxResults": {"type":"integer","default":300,"minimum":1,"maximum":2000}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String partId = args.getString("part");
		String path = args.getString("path");
		String widget = args.getString("widget");
		int maxDepth = args.getInt("maxDepth", 2, 1, 6);
		int maxResults = args.getInt("maxResults", 300, 1, 2000);
		return UiThread.call(UI_TIMEOUT_SECONDS, () -> collect(partId, widget, path, maxDepth, maxResults));
	}

	private static JsonObject collect(String partId, String widget, String path, int maxDepth, int maxResults) {
		String id;
		Control control;
		if (Workbenches.ide()) {
			IWorkbenchPart part = SelectionTools.partFor(partId);
			id = part == null ? null : part.getSite().getId();
			control = part == null ? null : controlFor(part, widget);
		} else {
			PartAddress.Candidate<Control> part = Workbenches.e4PartOrActive(partId);
			id = part == null ? null : part.id();
			control = part == null ? null : part.ref();
		}
		if (id == null) {
			throw new IllegalArgumentException(partId == null || partId.isBlank()
					? "There is no active part. Give 'part'."
					: "No open part has the id '%s'. eclipse_list_ui_targets lists the open parts.".formatted(partId));
		}
		if (control == null) {
			throw new IllegalStateException("The part '%s' has no control that could carry a context menu.".formatted(id));
		}
		List<Menu> shown = new ArrayList<>();
		try {
			Menu menu = Workbenches.ide() ? detect(control) : e4Menu(control, widget);
			if (menu == null) {
				return new JsonObject().put("part", id)
						.put("found", Boolean.FALSE)
						.put("reason",
								"The control answered no menu after a MenuDetect, so this part contributes no context menu, or it builds one only for a real mouse event.");
			}
			show(menu, shown);
			JsonArray items = new JsonArray();
			// counted at every depth; past the cap submenus of skipped items stay closed, so total is a lower bound
			int[] total = { 0 };
			int[] emitted = { 0 };
			Menu start = menu;
			if (path != null && !path.isBlank()) {
				start = submenu(menu, path, shown);
				if (start == null) {
					return new JsonObject().put("part", id)
							.put("found", Boolean.FALSE)
							.put("path", path)
							.put("reason", "No submenu '%s' in this context menu.".formatted(path))
							.put("topLevel", labels(menu));
				}
			}
			walk(start, 0, maxDepth, maxResults, items, total, emitted, shown);
			return new JsonObject().put("part", id)
					.put("found", Boolean.TRUE)
					.put("path", path)
					.put("total", Integer.valueOf(total[0]))
					.put("reported", Integer.valueOf(emitted[0]))
					.put("truncated", Boolean.valueOf(total[0] > emitted[0]))
					.put("items", items)
					.put("note",
							"Built for the selection the part has now, and taken down again; nothing was shown on screen. An item with no command is a contribution that carries none, a separator or a submenu.");
		} finally {
			// every menu that was told to show is told to hide, in reverse, so no
			// listener is left believing its menu is up
			for (int i = shown.size() - 1; i >= 0; i--) {
				hide(shown.get(i));
			}
		}
	}

	/** The control whose menu is meant: the widget asked for, else the focus control, else the part's viewer. */
	static Control controlFor(IWorkbenchPart part, String widget) {
		Control root = ScreenshotTools.Capture.controlOf(part);
		Control asked = askedFor(root, widget);
		Control withMenu = asked == null ? null : nearestMenu(asked, root);
		if (withMenu != null) {
			return withMenu;
		}
		return widget != null ? asked : viewerControl(part);
	}

	/** The menu of an E4 part: that of the widget or focus control, else the first one a control in it builds. */
	static Menu e4Menu(Control root, String widget) {
		Menu menu = null;
		for (Control current = askedFor(root, widget); menu == null && current != null; current = current == root ? null : current.getParent()) {
			// a menu detect nobody answers goes on to the parent
			menu = detect(current);
		}
		return menu != null || widget != null ? menu : firstMenu(root);
	}

	/** A menu can exist only after its control, often a viewer's inside the part, was asked for it. */
	private static Menu firstMenu(Control control) {
		Menu menu = detect(control);
		if (menu != null) {
			return menu;
		}
		if (control instanceof org.eclipse.swt.widgets.Composite composite) {
			for (Control child : composite.getChildren()) {
				menu = firstMenu(child);
				if (menu != null) {
					return menu;
				}
			}
		}
		return null;
	}

	/** The control the widget path names, else the focus control where it is inside the part, else {@code null}. */
	private static Control askedFor(Control root, String widget) {
		if (widget != null) {
			Widget target = root == null ? null : WidgetTools.resolve(root, widget);
			Control control = target instanceof Control own ? own : target == null ? null : WidgetTools.parentOf(target);
			if (control == null) {
				throw new IllegalArgumentException("The widget path '%s' does not resolve under this part.".formatted(widget));
			}
			return control;
		}
		Control focus = root == null ? null : root.getDisplay().getFocusControl();
		return focus != null && WidgetTools.Click.isInside(focus, root) ? focus : null;
	}

	/** This control or the closest ancestor up to {@code root} that has a menu, or {@code null}. */
	private static Control nearestMenu(Control control, Control root) {
		for (Control current = control; current != null; current = current.getParent()) {
			if (current.getMenu() != null) {
				return current;
			}
			if (current == root) {
				return null;
			}
		}
		return null;
	}

	/** The control a right click would land on, which is the viewer's, not the part's composite. */
	static Control viewerControl(IWorkbenchPart part) {
		if (part.getSite().getSelectionProvider() instanceof org.eclipse.jface.viewers.Viewer viewer
				&& viewer.getControl() != null && !viewer.getControl().isDisposed()) {
			return viewer.getControl();
		}
		Control root = ScreenshotTools.Capture.controlOf(part);
		return root == null ? null : withMenu(root, 0);
	}

	/** The first control under this one that has a menu, which is where the contribution went. */
	private static Control withMenu(Control control, int depth) {
		if (control.getMenu() != null) {
			return control;
		}
		if (depth > 6 || !(control instanceof org.eclipse.swt.widgets.Composite composite)) {
			return depth == 0 ? control : null;
		}
		for (Control child : composite.getChildren()) {
			Control found = withMenu(child, depth + 1);
			if (found != null) {
				return found;
			}
		}
		return depth == 0 ? control : null;
	}

	/**
	 * Asks the control for its menu the way a right click does.
	 * <p>
	 * The MenuManager builds the menu when the control reports a MenuDetect, so
	 * without this the control answers the menu it was last given, or none at all.
	 * The event carries the selection's own position, since a viewer decides what
	 * to contribute from where the click landed.
	 */
	static Menu detect(Control control) {
		Event event = new Event();
		event.type = SWT.MenuDetect;
		event.widget = control;
		Point at = control.toDisplay(1, 1);
		event.x = at.x;
		event.y = at.y;
		control.notifyListeners(SWT.MenuDetect, event);
		return control.getMenu();
	}

	/** Populates a menu, which is what a dynamic contribution such as Team waits for. */
	static void show(Menu menu, List<Menu> shown) {
		if (menu == null || menu.isDisposed() || shown.contains(menu)) {
			return;
		}
		shown.add(menu);
		Event event = new Event();
		event.type = SWT.Show;
		event.widget = menu;
		menu.notifyListeners(SWT.Show, event);
	}

	static void hide(Menu menu) {
		if (menu == null || menu.isDisposed()) {
			return;
		}
		try {
			Event event = new Event();
			event.type = SWT.Hide;
			event.widget = menu;
			menu.notifyListeners(SWT.Hide, event);
			// it was never made visible, so this is belt and braces against a
			// contribution that showed it itself
			menu.setVisible(false);
		} catch (RuntimeException e) {
			// a menu disposed by its own listener is nothing to report
		}
	}

	private static Menu submenu(Menu menu, String path, List<Menu> shown) {
		Menu current = menu;
		for (String segment : SelectMenuItemTool.segments(path)) {
			String wanted = segment.strip();
			Menu next = null;
			for (MenuItem item : current.getItems()) {
				if (label(item).equalsIgnoreCase(wanted) && item.getMenu() != null) {
					next = item.getMenu();
					break;
				}
			}
			if (next == null) {
				return null;
			}
			show(next, shown);
			current = next;
		}
		return current;
	}

	private static void walk(Menu menu, int depth, int maxDepth, int maxResults, JsonArray into, int[] total,
			int[] emitted, List<Menu> shown) {
		for (MenuItem item : menu.getItems()) {
			total[0]++;
			if (emitted[0] >= maxResults) {
				continue;
			}
			boolean separator = (item.getStyle() & SWT.SEPARATOR) != 0;
			boolean check = (item.getStyle() & (SWT.CHECK | SWT.RADIO)) != 0;
			JsonObject entry = new JsonObject().put("label", separator ? null : label(item))
					.put("separator", Boolean.valueOf(separator))
					.put("enabled", Boolean.valueOf(item.isEnabled()))
					.put("command", commandOf(item))
					.put("selected", check ? Boolean.valueOf(item.getSelection()) : null)
					.put("hasSubmenu", Boolean.valueOf(item.getMenu() != null));
			if (!separator) {
				SelectMenuItemTool.putPathSpelling(entry, label(item));
			}
			if (item.getMenu() != null && depth + 1 < maxDepth) {
				show(item.getMenu(), shown);
				JsonArray children = new JsonArray();
				walk(item.getMenu(), depth + 1, maxDepth, maxResults, children, total, emitted, shown);
				entry.put("items", children);
			}
			into.add(entry);
			emitted[0]++;
		}
	}

	private static JsonArray labels(Menu menu) {
		JsonArray labels = new JsonArray();
		for (MenuItem item : menu.getItems()) {
			if ((item.getStyle() & SWT.SEPARATOR) == 0) {
				// spelled the way 'path' needs it
				labels.add(SelectMenuItemTool.escaped(label(item)));
			}
		}
		return labels;
	}

	/** The label as a person reads it, without the mnemonic marker or the accelerator. */
	static String label(MenuItem item) {
		String text = item.getText();
		if (text == null) {
			return "";
		}
		int tab = text.indexOf('\t');
		return (tab < 0 ? text : text.substring(0, tab)).replace("&", "").strip();
	}

	/**
	 * The command an item runs, or {@code null}.
	 * <p>
	 * The contribution behind the widget knows it, and there are two kinds in a
	 * workbench menu: the 3.x {@code CommandContributionItem} and the e4 handled
	 * item, whose class is internal. Both are asked through the shape they share
	 * rather than by importing the internal one.
	 */
	static String commandOf(MenuItem item) {
		return commandOf(item.getData());
	}

	/** The same for the contribution itself. */
	public static String commandOf(Object data) {
		if (data == null) {
			return null;
		}
		// the 3.x type is only asked for where its workbench runs, since an E4 application can lack the bundle
		if (Workbenches.ide() && data instanceof org.eclipse.ui.menus.CommandContributionItem contribution
				&& contribution.getCommand() != null) {
			return contribution.getCommand().getId();
		}
		String fromModel = invokeChain(data, "getModel", "getCommand", "getElementId");
		return fromModel != null ? fromModel : invokeChain(data, "getCommand", "getId");
	}

	/** Walks a chain of no argument getters, answering null as soon as one is missing. */
	private static String invokeChain(Object start, String... methods) {
		Object current = start;
		for (String method : methods) {
			if (current == null) {
				return null;
			}
			try {
				current = current.getClass().getMethod(method).invoke(current);
			} catch (ReflectiveOperationException | RuntimeException e) {
				return null;
			}
		}
		return current == null ? null : String.valueOf(current);
	}
}
