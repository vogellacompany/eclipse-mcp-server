package com.vogella.eclipse.mcp.ui.internal;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.swt.accessibility.ACC;
import org.eclipse.swt.accessibility.Accessible;
import org.eclipse.swt.accessibility.AccessibleControlEvent;
import org.eclipse.swt.accessibility.AccessibleControlListener;
import org.eclipse.swt.accessibility.AccessibleEvent;
import org.eclipse.swt.accessibility.AccessibleListener;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reads the menus that are open right now without closing them, from what a menu drawn by SWT tells a screen reader.
 */
public final class OpenMenusTool implements IMcpTool {

	private static final long UI_TIMEOUT_SECONDS = 10;

	@Override
	public String getName() {
		return "eclipse_get_open_menus";
	}

	@Override
	public String getDescription() {
		return "Lists the entries of the menus open right now, submenus included, with display bounds to click, and leaves them open. Only for an SWT that draws its menus itself; native menus cannot be read. An entry without boundsInDisplay is scrolled out of view.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "menuBar":    {"type":"boolean","default":false,"description":"Also list the titles of the active window's menu bar."},
				    "maxResults": {"type":"integer","default":200,"minimum":1,"maximum":1000}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		boolean menuBar = args.getBoolean("menuBar", false);
		int maxResults = args.getInt("maxResults", 200, 1, 1000);
		return UiThread.call(UI_TIMEOUT_SECONDS, () -> read(Workbenches.display(),
				menuBar ? Workbenches.activeWindowShell() : null, maxResults));
	}

	/** The open menus of the display, and the menu bar of {@code barOwner} unless that is null. */
	public static JsonObject read(Display display, Shell barOwner, int maxResults) {
		int[] total = new int[1];
		JsonArray menus = new JsonArray();
		for (Shell shell : display.getShells()) {
			if (shell.isDisposed() || !shell.isVisible()) {
				continue;
			}
			for (Control child : shell.getChildren()) {
				Accessible accessible = child.isVisible() ? existing(child) : null;
				if (accessible != null && role(accessible, ACC.CHILDID_SELF) == ACC.ROLE_MENU) {
					menus.add(describe(accessible, maxResults, total));
				}
			}
		}
		JsonObject answer = new JsonObject().put("menus", menus);
		if (menus.isEmpty()) {
			answer.put("note", "No menu drawn by SWT is open. A native menu may be, which cannot be read; eclipse_get_context_menu and eclipse_select_menu_item with dryRun list entries without bounds.");
		}
		if (barOwner != null) {
			Accessible bar = menuBar(barOwner);
			answer.put("menuBar", bar == null ? null : describe(bar, maxResults, total))
					.put("menuBarNote", bar == null ? "The window has no menu bar drawn by SWT, so its titles have no readable bounds." : null);
		}
		return answer.put("total", Integer.valueOf(total[0])).put("truncated", Boolean.valueOf(total[0] > maxResults));
	}

	private static Accessible menuBar(Shell shell) {
		Accessible window = existing(shell);
		if (window == null) {
			return null;
		}
		// on GTK the shell announces the bar only by index, behind its native children, so its own list has to do
		List<?> created = field(Accessible.class, window, "children") instanceof List<?> list ? list : List.of();
		return Stream.concat(Stream.of(children(window)), created.stream())
				.filter(Accessible.class::isInstance).map(Accessible.class::cast)
				.filter(child -> role(child, ACC.CHILDID_SELF) == ACC.ROLE_MENUBAR && children(child).length > 0)
				.findFirst().orElse(null);
	}

	private static JsonObject describe(Accessible menu, int maxResults, int[] total) {
		JsonArray items = new JsonArray();
		for (Object child : children(menu)) {
			if (child instanceof Integer id && total[0]++ < maxResults) {
				items.add(item(menu, id.intValue()));
			}
		}
		return new JsonObject().put("submenuOf", name(menu, ACC.CHILDID_SELF))
				.put("boundsInDisplay", bounds(menu, ACC.CHILDID_SELF)).put("items", items);
	}

	private static JsonObject item(Accessible menu, int id) {
		int role = role(menu, id);
		if (role == ACC.ROLE_SEPARATOR) {
			return new JsonObject().put("separator", Boolean.TRUE).put("boundsInDisplay", bounds(menu, id));
		}
		AccessibleControlEvent event = event(menu, id);
		controlListeners(menu).forEach(listener -> listener.getState(event));
		int state = event.detail;
		boolean checkable = role == ACC.ROLE_CHECKMENUITEM || role == ACC.ROLE_RADIOMENUITEM;
		return new JsonObject().put("label", name(menu, id))
				.put("enabled", Boolean.valueOf((state & ACC.STATE_DISABLED) == 0))
				.put("selected", (state & ACC.STATE_SELECTED) != 0 ? Boolean.TRUE : null)
				.put("checked", checkable ? Boolean.valueOf((state & ACC.STATE_CHECKED) != 0) : null)
				.put("hasSubmenu", (state & (ACC.STATE_EXPANDED | ACC.STATE_COLLAPSED)) != 0 ? Boolean.TRUE : null)
				.put("boundsInDisplay", bounds(menu, id));
	}

	private static Object[] children(Accessible accessible) {
		AccessibleControlEvent event = event(accessible, ACC.CHILDID_SELF);
		controlListeners(accessible).forEach(listener -> listener.getChildren(event));
		return event.children == null ? new Object[0] : event.children;
	}

	private static int role(Accessible accessible, int id) {
		AccessibleControlEvent event = event(accessible, id);
		controlListeners(accessible).forEach(listener -> listener.getRole(event));
		return event.detail;
	}

	private static String bounds(Accessible accessible, int id) {
		AccessibleControlEvent event = event(accessible, id);
		controlListeners(accessible).forEach(listener -> listener.getLocation(event));
		Rectangle bounds = new Rectangle(event.x, event.y, event.width, event.height);
		return bounds.isEmpty() ? null : Bounds.describe(bounds);
	}

	private static String name(Accessible accessible, int id) {
		AccessibleEvent event = new AccessibleEvent(accessible);
		event.childID = id;
		listeners(accessible, "accessibleListeners", AccessibleListener.class).forEach(listener -> listener.getName(event));
		return event.result;
	}

	private static AccessibleControlEvent event(Accessible accessible, int id) {
		AccessibleControlEvent event = new AccessibleControlEvent(accessible);
		event.childID = id;
		return event;
	}

	/** The control's accessible if it already has one, since getAccessible would create a native object. */
	private static Accessible existing(Control control) {
		return field(Control.class, control, "accessible") instanceof Accessible accessible ? accessible : null;
	}

	private static List<AccessibleControlListener> controlListeners(Accessible accessible) {
		return listeners(accessible, "accessibleControlListeners", AccessibleControlListener.class);
	}

	private static <T> List<T> listeners(Accessible accessible, String field, Class<T> type) {
		return field(Accessible.class, accessible, field) instanceof List<?> list
				? list.stream().filter(type::isInstance).map(type::cast).toList()
				: List.of();
	}

	private static Object field(Class<?> owner, Object target, String name) {
		try {
			Field field = owner.getDeclaredField(name);
			field.setAccessible(true);
			return field.get(target);
		} catch (ReflectiveOperationException | RuntimeException e) {
			return null;
		}
	}
}
