package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Menu;
import org.eclipse.swt.widgets.MenuItem;
import org.eclipse.ui.IWorkbenchPart;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PlatformUI;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Selects an entry of the menu bar, a part's context menu or a tool item's drop-down by its labels.
 * <p>
 * A native menu is not an SWT control, so the pointer cannot be checked against
 * it and {@code eclipse_click} refuses there, and on Windows it runs a modal
 * loop of its own. Driving the SWT model instead sends the same events a person
 * causes, Show to populate each menu on the way and Selection on the item,
 * without the menu ever appearing, so neither the pointer nor the window system
 * is involved.
 */
public final class SelectMenuItemTool implements IMcpTool {

	private static final long UI_TIMEOUT_SECONDS = 15;

	@Override
	public String getName() {
		return "eclipse_select_menu_item";
	}

	@Override
	public String getDescription() {
		return "Selects an entry of the main menu, a context menu or a tool item's drop-down, such as a view menu, by its labels through SWT events, e.g. 'File/New/Project...'; on macOS 'Application/Quit' reaches the application menu. CHANGES WHAT THE IDE DOES: whatever the entry does. It runs after the call returns, so verify the effect. An unresolved path answers the labels available there.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "path":{"type":"string","description":"Labels separated by /, without mnemonics; a / or \\\\ inside a label is escaped with \\\\, as inPath shows. Empty with dryRun lists the top level."},
				    "part":{"type":"string","description":"Use this part's context menu, or with toolItem the tool items of its stack; id@editor input path or title if ambiguous."},
				    "contextMenu":{"type":"boolean","default":false,"description":"Use the active part's context menu."},
				    "widget":{"type":"string","description":"With part: context menu of this widget path. With toolItem: a candidate's path."},
				    "toolItem":{"type":"string","description":"Use the drop-down of the tool item with this text or tool tip, in part's stack or the window; 'View Menu' with part is the view's menu. Activates the item's part, as a click does."},
				    "dryRun":{"type":"boolean","default":false,"description":"Report the entry or list a submenu, selecting nothing."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String path = args.getString("path", "");
		String partId = args.getString("part");
		String widget = args.getString("widget");
		String toolItem = args.getString("toolItem");
		if (toolItem != null && args.getBoolean("contextMenu", false)) {
			return McpToolResult.error("'toolItem' does not combine with 'contextMenu'.");
		}
		boolean context = toolItem == null && (partId != null || widget != null || args.getBoolean("contextMenu", false));
		boolean dryRun = args.getBoolean("dryRun", false);
		if (path.isBlank() && !dryRun) {
			return McpToolResult.error("Give the 'path' of the entry to select, e.g. 'File/New/Project...', or pass dryRun true to list the top level.");
		}
		return UiThread.call(UI_TIMEOUT_SECONDS, () -> select(path, partId, widget, toolItem, context, dryRun));
	}

	private static JsonObject select(String path, String partId, String widget, String toolItem, boolean context,
			boolean dryRun) {
		List<Menu> shown = new ArrayList<>();
		JsonObject result = new JsonObject().put("path", path)
				.put("menu", toolItem != null ? "toolItem" : context ? "context" : "menuBar");
		MenuItem chosen = null;
		try {
			Menu current = toolItem != null ? DropDownMenu.locate(partId, toolItem, widget, result)
					: context ? contextMenu(partId, widget, result) : menuBar();
			if (current == null && toolItem != null) {
				return result.put("selected", Boolean.FALSE);
			}
			if (current == null) {
				return result.put("selected", Boolean.FALSE)
						.put("reason", context
								? "The part answered no context menu, or there is no such part. eclipse_list_ui_targets lists the open parts."
								: "No workbench window has a menu bar.");
			}
			if (context || toolItem != null) {
				ContextMenuTool.show(current, shown);
			}
			String[] segments = segments(path);
			Menu appMenu = context || toolItem != null ? null : appMenu();
			String under = "the top level";
			if (appMenu != null && segments.length > 0 && isAppMenu(segments[0].strip())) {
				// macOS keeps About, Preferences and Quit there, and e4 hides the model's own items for them
				current = appMenu;
				under = segments[0].strip();
				segments = java.util.Arrays.copyOfRange(segments, 1, segments.length);
				result.put("menu", "application");
				if (segments.length == 0) {
					result.put("available", entries(appMenu));
					return dryRun ? result.put("selected", Boolean.FALSE).put("dryRun", Boolean.TRUE)
							: result.put("selected", Boolean.FALSE).put("reason",
									"'%s' is a submenu; add the entry under it to the path.".formatted(under));
				}
			}
			for (int i = 0; i < segments.length; i++) {
				MenuItem item = find(current, segments[i].strip(), current == appMenu);
				if (item == null) {
					String parent = i == 0 ? under : prefixed(under, String.join("/",
							List.of(segments).subList(0, i).stream().map(SelectMenuItemTool::escaped).toList()));
					result.put("selected", Boolean.FALSE)
							.put("reason", "No single entry '%s' under '%s'.".formatted(segments[i].strip(), parent))
							.put("available", entries(current));
					if (appMenu != null && current != appMenu && i == 0) {
						result.put("appMenuNote", "On macOS Quit, About and Preferences live in the application menu: use 'Application/Quit', 'Application/About' or 'Application/Preferences'.");
					}
					return result;
				}
				boolean last = i == segments.length - 1;
				if (!last) {
					if (item.getMenu() == null) {
						return result.put("selected", Boolean.FALSE)
								.put("reason", "'%s' is an entry, not a submenu, so the path cannot go past it."
										.formatted(escaped(ContextMenuTool.label(item))));
					}
					current = item.getMenu();
					ContextMenuTool.show(current, shown);
					continue;
				}
				result.put("entry", describe(item));
				if (item.getMenu() != null) {
					ContextMenuTool.show(item.getMenu(), shown);
					result.put("available", entries(item.getMenu()));
					if (dryRun) {
						return result.put("selected", Boolean.FALSE).put("dryRun", Boolean.TRUE);
					}
					return result.put("selected", Boolean.FALSE)
							.put("reason", "'%s' is a submenu; add the entry under it to the path.".formatted(escaped(ContextMenuTool.label(item))));
				}
				chosen = item;
			}
			if (chosen == null) {
				// an empty path with dryRun: the top level
				JsonArray available = entries(current);
				if (appMenu != null && current != appMenu) {
					available.add(new JsonObject().put("label", APPLICATION).put("enabled", Boolean.TRUE)
							.put("hasSubmenu", Boolean.TRUE).put("note", "The macOS application menu: About, Preferences, Quit."));
				}
				return result.put("selected", Boolean.FALSE).put("dryRun", Boolean.TRUE)
						.put("available", available);
			}
			if ((chosen.getStyle() & SWT.SEPARATOR) != 0) {
				chosen = null;
				return result.put("selected", Boolean.FALSE).put("reason", "That is a separator.");
			}
			if (!chosen.isEnabled()) {
				String label = ContextMenuTool.label(chosen);
				chosen = null;
				return result.put("selected", Boolean.FALSE)
						.put("reason", "'%s' is disabled for the current state, so a person could not pick it either."
								.formatted(label));
			}
			if (dryRun) {
				chosen = null;
				return result.put("selected", Boolean.FALSE).put("dryRun", Boolean.TRUE)
						.put("note", "Resolved and enabled; nothing was selected.");
			}
			toggle(chosen);
			boolean listened = chosen.getListeners(SWT.Selection).length > 0;
			result.put("selected", Boolean.TRUE)
					.put("checkedAfter", (chosen.getStyle() & (SWT.CHECK | SWT.RADIO)) != 0
							? Boolean.valueOf(chosen.getSelection())
							: null)
					.put("note", listened
							? "The selection is dispatched once this call returns. Verify what it did with eclipse_list_ui_targets or eclipse_screenshot; a dialog it opened is answered with eclipse_dismiss_dialog."
							: "The entry has no SWT selection listener, so selecting it most likely does nothing.");
			dispatch(chosen, shown);
			return result;
		} finally {
			// the selection hides its menus itself, after it has run
			if (chosen == null) {
				hideAll(shown);
			}
		}
	}

	/** The labels in a path, where a backslash escapes a slash or a backslash inside a label. */
	public static String[] segments(String path) {
		if (path.isBlank()) {
			return new String[0];
		}
		List<String> segments = new ArrayList<>();
		StringBuilder label = new StringBuilder();
		for (int i = 0; i < path.length(); i++) {
			char c = path.charAt(i);
			if (c == '\\' && i + 1 < path.length() && (path.charAt(i + 1) == '/' || path.charAt(i + 1) == '\\')) {
				label.append(path.charAt(++i));
			} else if (c == '/') {
				segments.add(label.toString());
				label.setLength(0);
			} else {
				label.append(c);
			}
		}
		segments.add(label.toString());
		// a slash at the end names no further entry
		while (!segments.isEmpty() && segments.getLast().isEmpty()) {
			segments.removeLast();
		}
		return segments.toArray(String[]::new);
	}

	/** A label the way a path has to spell it. */
	public static String escaped(String label) {
		return label.replace("\\", "\\\\").replace("/", "\\/");
	}

	/** Adds how a path spells the label where that differs from the label itself. */
	static void putPathSpelling(JsonObject entry, String label) {
		if (!escaped(label).equals(label)) {
			entry.put("inPath", escaped(label));
		}
	}

	private static final String APPLICATION = "Application";

	/** The macOS application menu, or null where the platform has none. */
	private static Menu appMenu() {
		Display display = Display.getCurrent();
		return display == null ? null : display.getSystemMenu();
	}

	private static boolean isAppMenu(String segment) {
		String name = Display.getAppName();
		return APPLICATION.equalsIgnoreCase(segment) || name != null && name.equalsIgnoreCase(segment);
	}

	private static Menu menuBar() {
		if (!Workbenches.ide()) {
			Shell shell = Workbenches.activeWindowShell();
			return shell == null ? null : shell.getMenuBar();
		}
		IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
		if (window == null && PlatformUI.getWorkbench().getWorkbenchWindows().length > 0) {
			// no active window is what an IDE that is not in front has
			window = PlatformUI.getWorkbench().getWorkbenchWindows()[0];
		}
		return window == null ? null : window.getShell().getMenuBar();
	}

	private static Menu contextMenu(String partId, String widget, JsonObject result) {
		if (!Workbenches.ide()) {
			PartAddress.Candidate<Control> part = Workbenches.e4PartOrActive(partId);
			if (part == null) {
				return null;
			}
			result.put("part", part.id());
			return ContextMenuTool.e4Menu(part.ref(), widget);
		}
		IWorkbenchPart part = SelectionTools.partFor(partId);
		if (part == null) {
			return null;
		}
		result.put("part", part.getSite().getId());
		Control control = ContextMenuTool.controlFor(part, widget);
		return control == null ? null : ContextMenuTool.detect(control);
	}

	private static String prefixed(String under, String path) {
		return "the top level".equals(under) ? path : under + "/" + path;
	}

	private static MenuItem find(Menu menu, String wanted, boolean inAppMenu) {
		String bare = withoutEllipsis(wanted);
		for (MenuItem item : menu.getItems()) {
			if ((item.getStyle() & SWT.SEPARATOR) == 0
					&& withoutEllipsis(ContextMenuTool.label(item)).equalsIgnoreCase(bare)) {
				return item;
			}
		}
		if (!inAppMenu) {
			return null;
		}
		// its labels carry the application name, as in 'Quit Eclipse'; several other prefix matches are refused
		String withName = Display.getAppName() == null ? null : bare + " " + Display.getAppName();
		String prefix = bare.toLowerCase(java.util.Locale.ROOT) + " ";
		List<MenuItem> prefixed = new ArrayList<>();
		for (MenuItem item : menu.getItems()) {
			if ((item.getStyle() & SWT.SEPARATOR) != 0) {
				continue;
			}
			String label = withoutEllipsis(ContextMenuTool.label(item));
			if (withName != null && label.equalsIgnoreCase(withName)) {
				return item;
			}
			if (label.toLowerCase(java.util.Locale.ROOT).startsWith(prefix)) {
				prefixed.add(item);
			}
		}
		return prefixed.size() == 1 ? prefixed.get(0) : null;
	}

	private static String withoutEllipsis(String label) {
		String stripped = label.strip();
		if (stripped.endsWith("...")) {
			return stripped.substring(0, stripped.length() - 3).strip();
		}
		return stripped.endsWith("…") ? stripped.substring(0, stripped.length() - 1).strip() : stripped;
	}

	private static JsonArray entries(Menu menu) {
		JsonArray entries = new JsonArray();
		for (MenuItem item : menu.getItems()) {
			if ((item.getStyle() & SWT.SEPARATOR) == 0) {
				entries.add(describe(item));
			}
		}
		return entries;
	}

	private static JsonObject describe(MenuItem item) {
		boolean check = (item.getStyle() & (SWT.CHECK | SWT.RADIO)) != 0;
		String label = ContextMenuTool.label(item);
		JsonObject entry = new JsonObject().put("label", label);
		putPathSpelling(entry, label);
		return entry.put("enabled", Boolean.valueOf(item.isEnabled()))
				.put("command", ContextMenuTool.commandOf(item))
				.put("checked", check ? Boolean.valueOf(item.getSelection()) : null)
				.put("hasSubmenu", Boolean.valueOf(item.getMenu() != null));
	}

	/**
	 * What the window system does to a check or radio entry before it reports the
	 * pick: a check flips, and a radio is set while the rest of its run of radio
	 * entries is cleared without an event of their own, as SWT's win32 selectRadio
	 * does.
	 */
	private static void toggle(MenuItem item) {
		if ((item.getStyle() & SWT.CHECK) != 0) {
			item.setSelection(!item.getSelection());
		} else if ((item.getStyle() & SWT.RADIO) != 0) {
			Menu parent = item.getParent();
			if ((parent.getStyle() & SWT.NO_RADIO_GROUP) == 0) {
				MenuItem[] items = parent.getItems();
				int index = parent.indexOf(item);
				for (int i = index - 1; i >= 0 && (items[i].getStyle() & SWT.RADIO) != 0; i--) {
					items[i].setSelection(false);
				}
				for (int i = index + 1; i < items.length && (items[i].getStyle() & SWT.RADIO) != 0; i++) {
					items[i].setSelection(false);
				}
			}
			item.setSelection(true);
		}
	}

	/**
	 * Sends the Selection after this call has returned, then hides the menus.
	 * <p>
	 * Queued rather than run through {@code UiThread.exec}, because the point is
	 * that the call does not wait: an entry that opens a modal dialog holds the UI
	 * thread inside its handler, and the answer has to be out by then. Hidden
	 * after the selection rather than before, because the e4 menu renderer removes
	 * dynamic contributions when a menu hides, which would dispose the very entry
	 * about to be selected.
	 */
	private static void dispatch(MenuItem item, List<Menu> shown) {
		item.getDisplay().asyncExec(() -> {
			try {
				if (!item.isDisposed()) {
					Event event = new Event();
					event.type = SWT.Selection;
					event.widget = item;
					item.notifyListeners(SWT.Selection, event);
				}
			} finally {
				hideAll(shown);
			}
		});
	}

	private static void hideAll(List<Menu> shown) {
		for (int i = shown.size() - 1; i >= 0; i--) {
			ContextMenuTool.hide(shown.get(i));
		}
	}
}
