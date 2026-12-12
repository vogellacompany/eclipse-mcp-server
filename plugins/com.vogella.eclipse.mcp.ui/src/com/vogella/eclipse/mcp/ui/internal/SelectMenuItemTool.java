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
 * Selects an entry of the menu bar or of a part's context menu by its labels.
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
		return "eclipse_select_menu_item"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Selects a main menu or context menu entry by its labels through SWT events, e.g. 'File/New/Project...'; on macOS 'Application/Quit' reaches the application menu. CHANGES WHAT THE IDE DOES: whatever the entry does. It runs after the call returns, so verify the effect. An unresolved path answers the labels available there."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "path":{"type":"string","description":"Labels separated by /, without mnemonics. Empty with dryRun lists the top level."},
				    "part":{"type":"string","description":"Use this part's context menu; id@editor input path or title if ambiguous."},
				    "contextMenu":{"type":"boolean","default":false,"description":"Use the active part's context menu."},
				    "widget":{"type":"string","description":"With part: context menu of this widget path."},
				    "dryRun":{"type":"boolean","default":false,"description":"Report the entry or list a submenu, selecting nothing."}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String path = args.getString("path", ""); //$NON-NLS-1$ //$NON-NLS-2$
		String partId = args.getString("part"); //$NON-NLS-1$
		String widget = args.getString("widget"); //$NON-NLS-1$
		boolean context = partId != null || widget != null || args.getBoolean("contextMenu", false); //$NON-NLS-1$
		boolean dryRun = args.getBoolean("dryRun", false); //$NON-NLS-1$
		if (path.isBlank() && !dryRun) {
			return McpToolResult.error("Give the 'path' of the entry to select, e.g. 'File/New/Project...', or pass dryRun true to list the top level."); //$NON-NLS-1$
		}
		return UiThread.call(UI_TIMEOUT_SECONDS, () -> select(path, partId, widget, context, dryRun));
	}

	private static JsonObject select(String path, String partId, String widget, boolean context, boolean dryRun) {
		List<Menu> shown = new ArrayList<>();
		JsonObject result = new JsonObject().put("path", path) //$NON-NLS-1$
				.put("menu", context ? "context" : "menuBar"); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
		MenuItem chosen = null;
		try {
			Menu current = context ? contextMenu(partId, widget, result) : menuBar();
			if (current == null) {
				return result.put("selected", Boolean.FALSE) //$NON-NLS-1$
						.put("reason", context //$NON-NLS-1$
								? "The part answered no context menu, or there is no such part. eclipse_list_ui_targets lists the open parts." //$NON-NLS-1$
								: "No workbench window has a menu bar."); //$NON-NLS-1$
			}
			if (context) {
				ContextMenuTool.show(current, shown);
			}
			String[] segments = path.isBlank() ? new String[0] : path.split("/"); //$NON-NLS-1$
			Menu appMenu = context ? null : appMenu();
			String under = "the top level"; //$NON-NLS-1$
			if (appMenu != null && segments.length > 0 && isAppMenu(segments[0].strip())) {
				// macOS keeps About, Preferences and Quit there, and e4 hides the model's own items for them
				current = appMenu;
				under = segments[0].strip();
				segments = java.util.Arrays.copyOfRange(segments, 1, segments.length);
				result.put("menu", "application"); //$NON-NLS-1$ //$NON-NLS-2$
				if (segments.length == 0) {
					result.put("available", entries(appMenu)); //$NON-NLS-1$
					return dryRun ? result.put("selected", Boolean.FALSE).put("dryRun", Boolean.TRUE) //$NON-NLS-1$ //$NON-NLS-2$
							: result.put("selected", Boolean.FALSE).put("reason", //$NON-NLS-1$ //$NON-NLS-2$
									"'%s' is a submenu; add the entry under it to the path.".formatted(under)); //$NON-NLS-1$
				}
			}
			for (int i = 0; i < segments.length; i++) {
				MenuItem item = find(current, segments[i].strip(), current == appMenu);
				if (item == null) {
					String parent = i == 0 ? under : prefixed(under, String.join("/", List.of(segments).subList(0, i))); //$NON-NLS-1$
					result.put("selected", Boolean.FALSE) //$NON-NLS-1$
							.put("reason", "No single entry '%s' under '%s'.".formatted(segments[i].strip(), parent)) //$NON-NLS-1$
							.put("available", entries(current)); //$NON-NLS-1$
					if (appMenu != null && current != appMenu && i == 0) {
						result.put("appMenuNote", "On macOS Quit, About and Preferences live in the application menu: use 'Application/Quit', 'Application/About' or 'Application/Preferences'."); //$NON-NLS-1$ //$NON-NLS-2$
					}
					return result;
				}
				boolean last = i == segments.length - 1;
				if (!last) {
					if (item.getMenu() == null) {
						return result.put("selected", Boolean.FALSE) //$NON-NLS-1$
								.put("reason", "'%s' is an entry, not a submenu, so the path cannot go past it." //$NON-NLS-1$
										.formatted(ContextMenuTool.label(item)));
					}
					current = item.getMenu();
					ContextMenuTool.show(current, shown);
					continue;
				}
				result.put("entry", describe(item)); //$NON-NLS-1$
				if (item.getMenu() != null) {
					ContextMenuTool.show(item.getMenu(), shown);
					result.put("available", entries(item.getMenu())); //$NON-NLS-1$
					if (dryRun) {
						return result.put("selected", Boolean.FALSE).put("dryRun", Boolean.TRUE); //$NON-NLS-1$ //$NON-NLS-2$
					}
					return result.put("selected", Boolean.FALSE) //$NON-NLS-1$
							.put("reason", "'%s' is a submenu; add the entry under it to the path.".formatted(ContextMenuTool.label(item))); //$NON-NLS-1$
				}
				chosen = item;
			}
			if (chosen == null) {
				// an empty path with dryRun: the top level
				JsonArray available = entries(current);
				if (appMenu != null && current != appMenu) {
					available.add(new JsonObject().put("label", APPLICATION).put("enabled", Boolean.TRUE) //$NON-NLS-1$ //$NON-NLS-2$
							.put("hasSubmenu", Boolean.TRUE).put("note", "The macOS application menu: About, Preferences, Quit.")); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				}
				return result.put("selected", Boolean.FALSE).put("dryRun", Boolean.TRUE) //$NON-NLS-1$ //$NON-NLS-2$
						.put("available", available); //$NON-NLS-1$
			}
			if ((chosen.getStyle() & SWT.SEPARATOR) != 0) {
				chosen = null;
				return result.put("selected", Boolean.FALSE).put("reason", "That is a separator."); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			}
			if (!chosen.isEnabled()) {
				String label = ContextMenuTool.label(chosen);
				chosen = null;
				return result.put("selected", Boolean.FALSE) //$NON-NLS-1$
						.put("reason", "'%s' is disabled for the current state, so a person could not pick it either." //$NON-NLS-1$
								.formatted(label));
			}
			if (dryRun) {
				chosen = null;
				return result.put("selected", Boolean.FALSE).put("dryRun", Boolean.TRUE) //$NON-NLS-1$ //$NON-NLS-2$
						.put("note", "Resolved and enabled; nothing was selected."); //$NON-NLS-1$ //$NON-NLS-2$
			}
			toggle(chosen);
			boolean listened = chosen.getListeners(SWT.Selection).length > 0;
			result.put("selected", Boolean.TRUE) //$NON-NLS-1$
					.put("checkedAfter", (chosen.getStyle() & (SWT.CHECK | SWT.RADIO)) != 0 //$NON-NLS-1$
							? Boolean.valueOf(chosen.getSelection())
							: null)
					.put("note", listened //$NON-NLS-1$
							? "The selection is dispatched once this call returns. Verify what it did with eclipse_list_ui_targets or eclipse_screenshot; a dialog it opened is answered with eclipse_dismiss_dialog." //$NON-NLS-1$
							: "The entry has no SWT selection listener, so selecting it most likely does nothing."); //$NON-NLS-1$
			dispatch(chosen, shown);
			return result;
		} finally {
			// the selection hides its menus itself, after it has run
			if (chosen == null) {
				hideAll(shown);
			}
		}
	}

	private static final String APPLICATION = "Application"; //$NON-NLS-1$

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
			Control control = partId == null ? null : Workbenches.e4Part(partId);
			if (control == null) {
				return null;
			}
			result.put("part", partId); //$NON-NLS-1$
			if (widget != null) {
				result.put("widgetIgnored", "A part without the 3.x workbench answers its first menu, whatever the widget."); //$NON-NLS-1$ //$NON-NLS-2$
			}
			return firstMenu(control);
		}
		IWorkbenchPart part = SelectionTools.partFor(partId);
		if (part == null) {
			return null;
		}
		result.put("part", part.getSite().getId()); //$NON-NLS-1$
		Control control = ContextMenuTool.controlFor(part, widget);
		return control == null ? null : ContextMenuTool.detect(control);
	}

	/** An E4 part registers its context menu on a control inside it, often the viewer's, not on the part itself. */
	private static Menu firstMenu(Control control) {
		Menu menu = ContextMenuTool.detect(control);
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

	private static String prefixed(String under, String path) {
		return "the top level".equals(under) ? path : under + "/" + path; //$NON-NLS-1$ //$NON-NLS-2$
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
		String withName = Display.getAppName() == null ? null : bare + " " + Display.getAppName(); //$NON-NLS-1$
		String prefix = bare.toLowerCase(java.util.Locale.ROOT) + " "; //$NON-NLS-1$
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
		if (stripped.endsWith("...")) { //$NON-NLS-1$
			return stripped.substring(0, stripped.length() - 3).strip();
		}
		return stripped.endsWith("…") ? stripped.substring(0, stripped.length() - 1).strip() : stripped; //$NON-NLS-1$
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
		return new JsonObject().put("label", ContextMenuTool.label(item)) //$NON-NLS-1$
				.put("enabled", Boolean.valueOf(item.isEnabled())) //$NON-NLS-1$
				.put("command", ContextMenuTool.commandOf(item)) //$NON-NLS-1$
				.put("checked", check ? Boolean.valueOf(item.getSelection()) : null) //$NON-NLS-1$
				.put("hasSubmenu", Boolean.valueOf(item.getMenu() != null)); //$NON-NLS-1$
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
