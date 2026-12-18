package com.vogella.eclipse.mcp.ui.internal;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Monitor;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Widget;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchPartReference;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PlatformUI;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.Json;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Answers what a widget is and how the CSS engine sees it.
 * <p>
 * Addressed by part id and a widget path rather than by screen coordinates. A
 * path survives a window resize and a restart, and a pixel does not, and a
 * client cannot point at anything in the first place.
 */
public final class WidgetTools {

	private WidgetTools() {
	}

	/** The root control of a part, or of a shell. */
	static Control rootOf(String partId, String shellTitle, boolean includeToolbar) {
		Display display = Workbenches.display();
		if (partId == null || partId.isBlank()) {
			Shell shell = ScreenshotTools.Capture.findShell(display, shellTitle);
			return shell;
		}
		if (!Workbenches.ide()) {
			Control control = Workbenches.e4Part(partId);
			return control != null && includeToolbar ? ScreenshotTools.Capture.stackOf(control) : control;
		}
		IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
		IWorkbenchPage page = window == null ? null : window.getActivePage();
		if (page == null) {
			return null;
		}
		IWorkbenchPartReference reference = PartAddress.find(page, partId);
		var part = reference == null ? null : reference.getPart(true);
		Control control = part == null ? null : ScreenshotTools.Capture.controlOf(part);
		return control != null && includeToolbar ? ScreenshotTools.Capture.stackOf(control) : control;
	}

	/**
	 * Walks a slash separated path from {@code root}.
	 * <p>
	 * A plain index is a child control; an {@code i} prefixed one is an item, as in
	 * {@code 2/i0} for the first button of the ToolBar at {@code 2}. Indices rather
	 * than names, because most SWT widgets have no stable name at all, and the tree
	 * dump is what a caller reads them from.
	 */
	static Widget resolve(Control root, String path) {
		if (path == null || path.isBlank() || "/".equals(path)) { //$NON-NLS-1$
			return root;
		}
		Widget current = root;
		for (String segment : path.split("/")) { //$NON-NLS-1$
			String step = segment.strip();
			if (step.isEmpty()) {
				continue;
			}
			boolean item = step.startsWith("i"); //$NON-NLS-1$
			boolean row = step.startsWith("r"); //$NON-NLS-1$
			int index;
			try {
				index = Integer.parseInt(item || row ? step.substring(1) : step);
			} catch (NumberFormatException e) {
				return null;
			}
			Widget[] candidates = row ? rowsOf(current)
					: item ? itemsOf(current)
							: current instanceof Composite composite ? composite.getChildren() : new Widget[0];
			if (index < 0 || index >= candidates.length) {
				return null;
			}
			current = candidates[index];
		}
		return current;
	}

	/** The path eclipse_get_widget_tree reports for a Control under {@code root}, or null when it is not below it; Items are not addressed. */
	static String pathOf(Control root, Control control) {
		StringBuilder path = new StringBuilder();
		for (Control current = control; current != root; current = current.getParent()) {
			if (current == null) {
				return null;
			}
			int index = Arrays.asList(current.getParent() == null ? new Control[0] : current.getParent().getChildren()).indexOf(current);
			if (index < 0) {
				return null;
			}
			path.insert(0, path.isEmpty() ? String.valueOf(index) : index + "/"); //$NON-NLS-1$
		}
		return path.isEmpty() ? "/" : path.toString(); //$NON-NLS-1$
	}

	/** The text of each column of a row, or {@code null} for a widget without columns, where 'text' says it all. */
	public static JsonArray cellsOf(Widget row) {
		int columns = switch (row) {
		case org.eclipse.swt.widgets.TreeItem item -> item.getParent().getColumnCount();
		case org.eclipse.swt.widgets.TableItem item -> item.getParent().getColumnCount();
		default -> 0;
		};
		if (columns < 2) {
			return null;
		}
		JsonArray cells = new JsonArray();
		for (int i = 0; i < columns; i++) {
			cells.add(row instanceof org.eclipse.swt.widgets.TreeItem item ? item.getText(i)
					: ((org.eclipse.swt.widgets.TableItem) row).getText(i));
		}
		return cells;
	}

	/**
	 * The rows of a Table or Tree, which an r prefixed path segment addresses.
	 * <p>
	 * A TreeItem answers its own children, so a nested row is addressable as
	 * {@code 0/0/1/r1/r2}. Without that a path could only ever name a top level
	 * row, and everything under a node was unreachable however it got expanded.
	 */
	static Widget[] rowsOf(Widget widget) {
		return switch (widget) {
		case org.eclipse.swt.widgets.Table table -> table.getItems();
		case org.eclipse.swt.widgets.Tree tree -> tree.getItems();
		case org.eclipse.swt.widgets.TreeItem row -> row.getItems();
		default -> new Widget[0];
		};
	}

	/**
	 * The items of a widget, which are not children and are therefore invisible to a
	 * walk over controls.
	 * <p>
	 * A ToolItem is an Item and not a Control, so the buttons of a view toolbar have
	 * no place in a control hierarchy at all, while the CSS engine models each of
	 * them as its own stylable element. Enumerating them is what lets the inspector
	 * address one, pseudo classes included.
	 */
	static Widget[] itemsOf(Widget widget) {
		return switch (widget) {
		case org.eclipse.swt.widgets.ToolBar bar -> bar.getItems();
		case org.eclipse.swt.custom.CTabFolder folder -> folder.getItems();
		case org.eclipse.swt.widgets.TabFolder folder -> folder.getItems();
		case org.eclipse.swt.widgets.CoolBar bar -> bar.getItems();
		case org.eclipse.swt.widgets.ExpandBar bar -> bar.getItems();
		// the columns rather than the rows: a table's rows are data, its columns are
		// what a stylesheet talks about
		case org.eclipse.swt.widgets.Table table -> table.getColumns();
		case org.eclipse.swt.widgets.Tree tree -> tree.getColumns();
		default -> new Widget[0];
		};
	}

	/** The bounds of a widget in the coordinates of a capture of {@code target}, {@code null} when it has none. */
	static Rectangle boundsRelativeTo(Display display, Widget widget, Control target) {
		if (widget == target) {
			Rectangle own = target.getBounds();
			return new Rectangle(0, 0, own.width, own.height);
		}
		Rectangle own = rectangleOf(widget);
		Control parent = parentOf(widget);
		if (own == null || parent == null) {
			return null;
		}
		return mapToCapture(display, parent, target, own);
	}

	/**
	 * Maps a rectangle into the coordinates a capture of {@code target} has.
	 * <p>
	 * A {@code part} capture prints the part from its top left corner, which is
	 * where {@code Display.map} answers from, so the map is used as is. A stack
	 * capture is not trustworthy on a HiDPI monitor (see docs/platform-bugs.md),
	 * so no attempt is made to correct its client-area offset here. A shell
	 * capture reads the screen from the shell's bounds, which on Cocoa include
	 * the title bar above the client area {@code Display.map} answers in.
	 */
	public static Rectangle mapToCapture(Display display, Control from, Control target, Rectangle rectangle) {
		if (target instanceof Shell shell) {
			// through the screen: adding clientInset to a mapped rectangle rounds twice on a fractional zoom
			Rectangle onScreen = display.map(from, null, rectangle);
			Rectangle bounds = shell.getBounds();
			return new Rectangle(onScreen.x - bounds.x, onScreen.y - bounds.y, onScreen.width, onScreen.height);
		}
		return display.map(from, target, rectangle);
	}

	/** Where the shell's client area starts inside its bounds: the title bar on Cocoa, nothing where the bounds exclude the decorations. */
	static Point clientInset(Shell shell) {
		Point client = shell.getDisplay().map(shell, null, 0, 0);
		Rectangle bounds = shell.getBounds();
		return new Point(client.x - bounds.x, client.y - bounds.y);
	}

	static Rectangle rectangleOf(Widget widget) {
		return switch (widget) {
		case Control control -> control.getBounds();
		case org.eclipse.swt.widgets.ToolItem item -> item.getBounds();
		case org.eclipse.swt.custom.CTabItem item -> item.getBounds();
		case org.eclipse.swt.widgets.TabItem item -> item.getBounds();
		case org.eclipse.swt.widgets.CoolItem item -> item.getBounds();
		case org.eclipse.swt.widgets.TableItem row -> row.getBounds();
		case org.eclipse.swt.widgets.TreeItem row -> row.getBounds();
		default -> null;
		};
	}

	/** The bounds of a control or of an item, {@code null} when the widget has none. */
	static String bounds(Widget widget) {
		Rectangle rectangle = switch (widget) {
		case Control control -> control.getBounds();
		case org.eclipse.swt.widgets.ToolItem item -> item.getBounds();
		case org.eclipse.swt.custom.CTabItem item -> item.getBounds();
		case org.eclipse.swt.widgets.TabItem item -> item.getBounds();
		case org.eclipse.swt.widgets.CoolItem item -> item.getBounds();
		default -> null;
		};
		if (rectangle == null) {
			return null;
		}
		return Bounds.describe(rectangle);
	}

	/** The control a widget hangs under, which for an item is the widget that owns it. */
	static Control parentOf(Widget widget) {
		return switch (widget) {
		case Control control -> control.getParent();
		case org.eclipse.swt.widgets.ToolItem item -> item.getParent();
		case org.eclipse.swt.custom.CTabItem item -> item.getParent();
		case org.eclipse.swt.widgets.TabItem item -> item.getParent();
		case org.eclipse.swt.widgets.CoolItem item -> item.getParent();
		case org.eclipse.swt.widgets.TableItem row -> row.getParent();
		case org.eclipse.swt.widgets.TreeItem row -> row.getParent();
		case org.eclipse.swt.widgets.TableColumn column -> column.getParent();
		case org.eclipse.swt.widgets.TreeColumn column -> column.getParent();
		default -> null;
		};
	}

	/**
	 * Where a widget sits, in a shell capture and on the screen.
	 * <p>
	 * Both, because neither answers on its own. The parent-relative bounds cannot
	 * be summed up the ancestor chain: a Group offsets its children by its label,
	 * so the total misses by the trim of every composite on the way. And a click
	 * needs the screen position, not the one in the image.
	 */
	static void addPlacement(JsonObject json, Widget widget) {
		Control parent = parentOf(widget);
		Rectangle own = rectangleOf(widget);
		if (own == null) {
			return;
		}
		Display display = widget.getDisplay();
		Shell shell = widget instanceof Control control ? control.getShell()
				: parent == null ? null : parent.getShell();
		if (shell == null) {
			return;
		}
		// a shell's own bounds are already display coordinates, and mapping them
		// from a parent it does not have would answer about the wrong window
		Rectangle inShell = widget == shell ? new Rectangle(0, 0, own.width, own.height)
				: parent == null ? null : mapToCapture(display, parent, shell, own);
		if (inShell == null) {
			return;
		}
		json.put("boundsInShell", Bounds.describe(inShell)) //$NON-NLS-1$
				.put("boundsInDisplay", Bounds.describe(widget == shell ? own : display.map(parent, null, own))); //$NON-NLS-1$
	}

	/** Whether a widget is a control or an item, because the two are not interchangeable. */
	static String kindOf(Widget widget) {
		return widget instanceof Control ? "control" : "item"; //$NON-NLS-1$ //$NON-NLS-2$
	}

	/** Moves the pointer onto a widget or a screen point and posts a real button press and release. */
	public static final class Click implements IMcpTool {

		/** Cocoa delivers a posted move asynchronously; UI thread only. */
		private static final PointerWait COCOA_WAIT = PointerWait.system();

		@Override
		public String getName() {
			return "eclipse_click"; //$NON-NLS-1$
		}

		@Override
		public String getDescription() {
			return "Clicks a widget or screen point with a real mouse event. CHANGES WHAT THE IDE DOES and MOVES THE MOUSE POINTER (the user's real one, also on GNOME Wayland), and brings the IDE forward. Nothing is pressed if the pointer does not arrive or something else is on top. The press is dispatched after the answer, so verify the effect; where it is delivered inside the call (synthetic, or a headless backend refusing posted buttons) a listener that opens a dialog answers dialogOpen. Check pointerDisturbed. Native menus, double clicks and modifiers are not supported; synthetic delivery suits an inactive IDE or a user at work."; //$NON-NLS-1$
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
					    "includeToolbar":{"type":"boolean","default":false,"description":"Root the path in the part stack (view toolbar, tabs)."},
					    "path":{"type":"string","description":"Widget, item (0/i2) or row (0/r3) path; omit for the root."},
					    "x":{"type":"integer","minimum":0,"description":"Offset in the widget, a shell's from its outer bounds as eclipse_get_widget_tree reports them; default centre."},
					    "y":{"type":"integer","minimum":0,"description":"Offset in the widget, counted like x."},
					    "displayX":{"type":"integer","description":"Screen x, with displayY, instead of a widget."},
					    "displayY":{"type":"integer"},
					    "button":{"type":"string","enum":["left","middle","right","none"],"default":"left","description":"none only moves the pointer."},
					    %s
					  },
					  "additionalProperties": false
					}""".formatted(SyntheticInput.SCHEMA); //$NON-NLS-1$
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			int button = switch (args.getString("button", "left").toLowerCase(Locale.ROOT)) { //$NON-NLS-1$ //$NON-NLS-2$
			case "left" -> 1; //$NON-NLS-1$
			case "middle" -> 2; //$NON-NLS-1$
			case "right" -> 3; //$NON-NLS-1$
			case "none" -> 0; //$NON-NLS-1$
			default -> -1;
			};
			if (button < 0) {
				return McpToolResult.error("Unknown button '%s'; use left, middle, right or none.".formatted(args.getString("button"))); //$NON-NLS-1$ //$NON-NLS-2$
			}
			SyntheticInput.Delivery delivery;
			try {
				delivery = SyntheticInput.Delivery.of(args.getString("delivery")); //$NON-NLS-1$
			} catch (IllegalArgumentException e) {
				return McpToolResult.error(e.getMessage());
			}
			String partId = args.getString("part"); //$NON-NLS-1$
			String shellSpec = Shells.spec(args);
			String path = args.getString("path"); //$NON-NLS-1$
			boolean absolute = args.has("displayX") || args.has("displayY"); //$NON-NLS-1$ //$NON-NLS-2$
			if (absolute && delivery == SyntheticInput.Delivery.SYNTHETIC) {
				return McpToolResult.error("Synthetic delivery needs a widget to deliver to; give part or shell and path instead of displayX and displayY."); //$NON-NLS-1$
			}
			if (absolute) {
				if (!args.has("displayX") || !args.has("displayY")) { //$NON-NLS-1$ //$NON-NLS-2$
					return McpToolResult.error("Give both 'displayX' and 'displayY'."); //$NON-NLS-1$
				}
				if (partId != null || shellSpec != null || path != null || args.has("x") || args.has("y")) { //$NON-NLS-1$ //$NON-NLS-2$
					return McpToolResult.error(
							"Give either a widget (part, shell, path, x, y) or displayX and displayY, not both."); //$NON-NLS-1$
				}
			}
			Integer offsetX = args.has("x") ? Integer.valueOf(args.getInt("x", 0, 0, 100_000)) : null; //$NON-NLS-1$ //$NON-NLS-2$
			Integer offsetY = args.has("y") ? Integer.valueOf(args.getInt("y", 0, 0, 100_000)) : null; //$NON-NLS-1$ //$NON-NLS-2$
			int displayX = args.getInt("displayX", 0, -100_000, 100_000); //$NON-NLS-1$
			int displayY = args.getInt("displayY", 0, -100_000, 100_000); //$NON-NLS-1$
			boolean includeToolbar = args.getBoolean("includeToolbar", false); //$NON-NLS-1$
			if (MutterRemoteDesktop.applies() && delivery != SyntheticInput.Delivery.SYNTHETIC && !UiThread.onUiThread()) {
				return mutterClick(absolute, displayX, displayY, partId, shellSpec, path, offsetX, offsetY, includeToolbar,
						button, delivery);
			}
			DialogWatch watch = new DialogWatch();
			// a snapshot taken right before the press, since the dialog answer is written while the press still runs
			AtomicReference<String> clicking = new AtomicReference<>("{}"); //$NON-NLS-1$
			UiThread.Outcome outcome = UiThread.run(10, () -> {
				Display display = Workbenches.display();
				watch.mark(display);
				Aim aim = aim(display, absolute, displayX, displayY, partId, shellSpec, path, offsetX, offsetY,
						includeToolbar, button, delivery, clicking);
				if (aim.answer() != null) {
					return aim.answer();
				}
				Control owner = aim.owner();
				org.eclipse.swt.graphics.Point local = aim.local();
				JsonObject result = aim.result();
				org.eclipse.swt.graphics.Point point = aim.point();
				boolean fallback = delivery == SyntheticInput.Delivery.AUTO && owner != null;
				Warp warp = warp(display, point, result, "nothing was pressed", "clicking"); //$NON-NLS-1$ //$NON-NLS-2$
				if (warp.failure() != null) {
					return fallback ? synthetic(owner, local, button, result, warp.failure())
							: result.put("clicked", Boolean.FALSE).put("reason", warp.failure()); //$NON-NLS-1$ //$NON-NLS-2$
				}
				Control under = warp.under();
				if (button == 0) {
					result.put("clicked", Boolean.FALSE); //$NON-NLS-1$
					if (owner != null) {
						boolean onTarget = under != null && isInside(under, owner);
						result.put("onTarget", Boolean.valueOf(onTarget)); //$NON-NLS-1$
						if (!onTarget) {
							result.put("note", OFF_TARGET_NOTE); //$NON-NLS-1$
						}
					}
					return result;
				}
				if (under == null && fallback) {
					return synthetic(owner, local, button, result, "The point is not over an SWT control of this IDE."); //$NON-NLS-1$
				}
				if (under == null) {
					return result.put("clicked", Boolean.FALSE) //$NON-NLS-1$
							.put("reason", NOT_OVER_A_CONTROL //$NON-NLS-1$
									.formatted(whatIsThere(display, point, NativeForeground.otherWindowAtPointer(), result)));
				}
				if (owner != null && !isInside(under, owner)) {
					return result.put("clicked", Boolean.FALSE) //$NON-NLS-1$
							.put("reason", "A %s covers the widget at that point, so nothing was pressed. Close whatever is on top, or address that control instead." //$NON-NLS-1$
									.formatted(under.getClass().getSimpleName()));
				}
				clicking.set(result.toString());
				String failure;
				boolean halfPosted = false;
				if (HeadlessInput.applies() && post(display, SWT.MouseDown, button)) {
					// queued, so a listener that opens a modal dialog runs after this call has answered
					result.put("method", HeadlessInput.METHOD + "Post"); //$NON-NLS-1$ //$NON-NLS-2$
					halfPosted = !post(display, SWT.MouseUp, button);
					failure = halfPosted ? "Display.post took the press but refused the release, so the button may still be down." : null; //$NON-NLS-1$
				} else if (HeadlessInput.applies()) {
					// this backend refuses posted buttons, so the click runs inside the call and a dialog it opens holds it
					result.put("method", HeadlessInput.METHOD).put("postRefused", Boolean.TRUE); //$NON-NLS-1$ //$NON-NLS-2$
					failure = HeadlessInput.mouseButton(button, true);
					if (failure == null) {
						failure = HeadlessInput.mouseButton(button, false);
					}
				} else if (XTestInput.unavailableReason() == null) {
					result.put("method", "xtest"); //$NON-NLS-1$ //$NON-NLS-2$
					if (!MonitorPlacement.isWayland() && !NativeForeground.isForeground(display)
							&& XTestInput.noWindowManager()) {
						// nothing else focuses the clicked window, and keys follow the focus
						under.getShell().forceActive();
						result.put("focusClaimed", Boolean.TRUE); //$NON-NLS-1$
					}
					failure = XTestInput.click(button);
				} else {
					result.put("method", "displayPost"); //$NON-NLS-1$ //$NON-NLS-2$
					failure = post(display, SWT.MouseDown, button) && post(display, SWT.MouseUp, button) ? null
							: "Display.post refused the button event."; //$NON-NLS-1$
				}
				if (failure != null && fallback && !halfPosted) {
					return synthetic(owner, local, button, result, failure);
				}
				result.put("delivery", "os").put("synthetic", Boolean.FALSE); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				result.put("clicked", Boolean.valueOf(failure == null)) //$NON-NLS-1$
						.put("button", button == 1 ? "left" : button == 2 ? "middle" : "right"); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$
				if (failure != null) {
					result.put("reason", failure); //$NON-NLS-1$
				} else {
					org.eclipse.swt.graphics.Point after = display.getCursorLocation();
					boolean disturbed = disturbed(point, after);
					result.put("pointerDisturbed", Boolean.valueOf(disturbed)); //$NON-NLS-1$
					if (disturbed) {
						result.put("pointerAfterPress", after.x + "," + after.y); //$NON-NLS-1$ //$NON-NLS-2$
					}
					result.put("note", "The click is dispatched once this call returns. Verify what it did with eclipse_screenshot or eclipse_list_ui_targets."); //$NON-NLS-1$ //$NON-NLS-2$
				}
				return result;
			}, watch, dialog -> dialogOpen(clicking.get(), dialog, button));
			return outcome.error() == null ? McpToolResult.of(outcome.value().toString()) : outcome.errorResult();
		}

		/** The answer for a click whose listener opened a dialog and waits in it, which a synchronous delivery holds. */
		private static JsonObject dialogOpen(String snapshot, DialogWatch.Seen dialog, int button) {
			JsonObject result = new JsonObject();
			if (Json.parse(snapshot) instanceof Map<?, ?> fields) {
				fields.forEach((key, value) -> result.put(String.valueOf(key), value));
			}
			return result.put("clicked", Boolean.valueOf(button != 0)) //$NON-NLS-1$
					.put("dialogOpen", Boolean.TRUE) //$NON-NLS-1$
					.put("dialog", dialog.title()) //$NON-NLS-1$
					.put("nativeDialog", Boolean.valueOf(dialog.nativeDialog())) //$NON-NLS-1$
					.put("note", "This dialog opened while the click was delivered, most likely by a listener that now waits in it; the rest of the click follows once it closes. Answer it with eclipse_dismiss_dialog or eclipse_press_widget."); //$NON-NLS-1$ //$NON-NLS-2$
		}

		/** Whether the pointer is off where it was put, by more than the rounding of a scaled display. */
		public static boolean disturbed(org.eclipse.swt.graphics.Point expected, org.eclipse.swt.graphics.Point pointer) {
			return Math.abs(pointer.x - expected.x) > 2 || Math.abs(pointer.y - expected.y) > 2;
		}

		private static final String OFF_TARGET_NOTE = "The pointer is over something other than the addressed widget, such as a menu, a popup or another window, so whatever opens at the pointer opens there."; //$NON-NLS-1$

		private static final String NOT_OVER_A_CONTROL = "The point is not over an SWT control of this IDE, so nothing was pressed: %s. For a menu entry use eclipse_select_menu_item, which picks it by its labels without the pointer."; //$NON-NLS-1$

		/** Where a click goes, or the answer that ends it before the pointer moves. */
		private record Aim(org.eclipse.swt.graphics.Point point, Control owner, org.eclipse.swt.graphics.Point local,
				JsonObject result, JsonObject answer) {

			static Aim answer(JsonObject answer) {
				return new Aim(null, null, null, null, answer);
			}
		}

		/** Resolves the clicked point on the UI thread. */
		private static Aim aim(Display display, boolean absolute, int displayX, int displayY, String partId,
				String shellSpec, String path, Integer offsetX, Integer offsetY, boolean includeToolbar, int button,
				SyntheticInput.Delivery delivery, AtomicReference<String> snapshot) {
			Control owner = null;
			org.eclipse.swt.graphics.Point local = null;
			JsonObject result = new JsonObject();
			org.eclipse.swt.graphics.Point point;
			if (absolute) {
				point = new org.eclipse.swt.graphics.Point(displayX, displayY);
			} else {
				Control root = rootOf(partId, shellSpec, includeToolbar);
				if (root == null) {
					return Aim.answer(refusal("No such part or shell, or the part is not open. Use eclipse_list_ui_targets.")); //$NON-NLS-1$
				}
				Widget target = resolve(root, path);
				if (target == null) {
					return Aim.answer(refusal("The path '%s' does not resolve under this root.".formatted(path))); //$NON-NLS-1$
				}
				owner = target instanceof Control control ? control : parentOf(target);
				Rectangle own = target instanceof Control control
						? new Rectangle(0, 0, control.getSize().x, control.getSize().y)
						: rectangleOf(target);
				// a shell's offsets count from its outer bounds, which the widget tree reports, not from its client area
				Shell targetShell = target instanceof Shell shell ? shell : null;
				if (owner == null || own == null) {
					return Aim.answer(refusal("A %s has no bounds to click.".formatted(target.getClass().getSimpleName()))); //$NON-NLS-1$
				}
				if (!owner.isVisible() || own.width <= 0 || own.height <= 0) {
					return Aim.answer(refusal("The %s is not showing, so there is nothing on screen to click." //$NON-NLS-1$
							.formatted(target.getClass().getSimpleName())));
				}
				Rectangle onScreen = targetShell != null ? targetShell.getBounds() : display.map(owner, null, own);
				int dx = offsetX == null ? own.width / 2 : offsetX.intValue();
				int dy = offsetY == null ? own.height / 2 : offsetY.intValue();
				if (dx >= own.width || dy >= own.height) {
					return Aim.answer(refusal("The offset %d,%d lies outside the widget, which is %dx%d." //$NON-NLS-1$
							.formatted(Integer.valueOf(dx), Integer.valueOf(dy), Integer.valueOf(own.width),
									Integer.valueOf(own.height))));
				}
				point = new org.eclipse.swt.graphics.Point(onScreen.x + dx, onScreen.y + dy);
				local = targetShell != null ? display.map(null, targetShell, point)
						: new org.eclipse.swt.graphics.Point(own.x + dx, own.y + dy);
				result.put("target", target.getClass().getSimpleName()) //$NON-NLS-1$
						.put("boundsInDisplay", Bounds.describe(onScreen)); //$NON-NLS-1$
				if (delivery == SyntheticInput.Delivery.SYNTHETIC) {
					snapshot.set(result.put("delivery", "synthetic").toString()); //$NON-NLS-1$ //$NON-NLS-2$
					return Aim.answer(synthetic(owner, local, button, result, null));
				}
			}
			return new Aim(point, owner, local, result, null);
		}

		/**
		 * Clicks on native Wayland through mutter's RemoteDesktop session, moving relatively off the UI thread
		 * and checking what is under the pointer before pressing, as warp does elsewhere.
		 */
		private static McpToolResult mutterClick(boolean absolute, int displayX, int displayY, String partId,
				String shellSpec, String path, Integer offsetX, Integer offsetY, boolean includeToolbar, int button,
				SyntheticInput.Delivery delivery) {
			AtomicReference<Aim> aimed = new AtomicReference<>();
			UiThread.Outcome outcome = UiThread.run(10, () -> {
				Display display = Workbenches.display();
				Aim aim = aim(display, absolute, displayX, displayY, partId, shellSpec, path, offsetX, offsetY,
						includeToolbar, button, delivery, new AtomicReference<>());
				String offScreen = aim.answer() == null ? offScreen(display, aim.point()) : null;
				if (offScreen == null) {
					aimed.set(aim);
				} else {
					String reason = "%s, so the pointer stayed where it was and nothing was pressed.".formatted(offScreen); //$NON-NLS-1$
					JsonObject result = aim.result().put("point", aim.point().x + "," + aim.point().y) //$NON-NLS-1$ //$NON-NLS-2$
							.put("moved", Boolean.FALSE); //$NON-NLS-1$
					aimed.set(Aim.answer(delivery == SyntheticInput.Delivery.AUTO && aim.owner() != null
							? synthetic(aim.owner(), aim.local(), button, result, reason)
							: result.put("clicked", Boolean.FALSE).put("reason", reason))); //$NON-NLS-1$ //$NON-NLS-2$
				}
				return new JsonObject();
			});
			if (outcome.error() != null) {
				return outcome.errorResult();
			}
			Aim aim = aimed.get();
			if (aim.answer() != null) {
				return McpToolResult.of(aim.answer().toString());
			}
			org.eclipse.swt.graphics.Point point = aim.point();
			Control owner = aim.owner();
			JsonObject result = aim.result().put("point", point.x + "," + point.y).put("method", MutterRemoteDesktop.METHOD); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			boolean fallback = delivery == SyntheticInput.Delivery.AUTO && owner != null;
			MutterRemoteDesktop.Arrival arrival = MutterRemoteDesktop.moveTo(point, result);
			if (arrival.pointer() != null) {
				result.put("pointer", arrival.pointer().x + "," + arrival.pointer().y); //$NON-NLS-1$ //$NON-NLS-2$
			}
			AtomicReference<String> refusal = new AtomicReference<>();
			AtomicBoolean synthetic = new AtomicBoolean();
			AtomicBoolean covered = new AtomicBoolean();
			UiThread.Outcome checked = UiThread.run(10, () -> {
				if (arrival.failure() != null) {
					result.put("moved", Boolean.FALSE); //$NON-NLS-1$
					refusal.set("The pointer did not arrive, so nothing was pressed: %s.".formatted(arrival.failure())); //$NON-NLS-1$
				} else {
					result.put("moved", Boolean.TRUE); //$NON-NLS-1$
					Control under = arrival.under() == null || arrival.under().isDisposed() ? null : arrival.under();
					result.put("controlUnderPointer", under == null ? null : under.getClass().getSimpleName()); //$NON-NLS-1$
					if (button == 0) {
						if (owner != null) {
							boolean onTarget = under != null && isInside(under, owner);
							result.put("onTarget", Boolean.valueOf(onTarget)); //$NON-NLS-1$
							if (!onTarget) {
								result.put("note", OFF_TARGET_NOTE); //$NON-NLS-1$
							}
						}
					} else if (under == null) {
						refusal.set(NOT_OVER_A_CONTROL.formatted(
								whatIsThere(Workbenches.display(), point, NativeForeground.otherWindowAtPointer(), result)));
					} else if (owner != null && !isInside(under, owner)) {
						// as on X11, a covered widget is never clicked synthetically through what covers it
						covered.set(true);
						refusal.set("A %s covers the widget at that point, so nothing was pressed. Close whatever is on top, or address that control instead." //$NON-NLS-1$
								.formatted(under.getClass().getSimpleName()));
					}
				}
				if (refusal.get() != null && fallback && !covered.get() && !owner.isDisposed()) {
					synthetic(owner, aim.local(), button, result, refusal.get());
					synthetic.set(true);
					refusal.set(null);
				}
				return result;
			});
			if (checked.error() != null) {
				return checked.errorResult();
			}
			if (synthetic.get() || (button == 0 && refusal.get() == null)) {
				if (button == 0) {
					result.put("clicked", Boolean.FALSE); //$NON-NLS-1$
				}
				return McpToolResult.of(result.toString());
			}
			if (refusal.get() != null) {
				return McpToolResult.of(result.put("clicked", Boolean.FALSE).put("reason", refusal.get()).toString()); //$NON-NLS-1$ //$NON-NLS-2$
			}
			String failure = MutterRemoteDesktop.click(button);
			if (failure != null && fallback) {
				UiThread.Outcome fellBack = UiThread.run(10, () -> owner.isDisposed()
						? result.put("clicked", Boolean.FALSE).put("delivery", "os").put("synthetic", Boolean.FALSE) //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$
								.put("reason", failure) //$NON-NLS-1$
						: synthetic(owner, aim.local(), button, result, failure));
				return fellBack.error() != null ? fellBack.errorResult() : McpToolResult.of(result.toString());
			}
			result.put("delivery", "os").put("synthetic", Boolean.FALSE) //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
					.put("clicked", Boolean.valueOf(failure == null)) //$NON-NLS-1$
					.put("button", button == 1 ? "left" : button == 2 ? "middle" : "right"); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$
			if (failure != null) {
				result.put("reason", failure); //$NON-NLS-1$
			} else {
				result.put("note", "The click is dispatched once this call returns. Verify what it did with eclipse_screenshot or eclipse_list_ui_targets."); //$NON-NLS-1$ //$NON-NLS-2$
			}
			return McpToolResult.of(result.toString());
		}

		/**
		 * Says what is at a point that has no control of this IDE under it, and reports
		 * {@code coveredBy} when another application's window there has a known title.
		 */
		public static String whatIsThere(Display display, org.eclipse.swt.graphics.Point point, String otherWindow,
				JsonObject result) {
			if (otherWindow != null) {
				result.put("coveredBy", otherWindow); //$NON-NLS-1$
				return "another application's window, '%s', is in front at that point".formatted(otherWindow); //$NON-NLS-1$
			}
			for (Shell shell : display.getShells()) {
				if (shell.isVisible() && !shell.getMinimized() && shell.getBounds().contains(point)) {
					return "something in front of this IDE's window covers that point: another application's window, an open native menu, which is no control, or on a compositing desktop running the IDE under XWayland, the compositor keeping the pointer from reaching it"; //$NON-NLS-1$
				}
			}
			return "no window of this IDE is at that point, so check the coordinates and that the IDE is on screen"; //$NON-NLS-1$
		}

		/** Delivers the click at SWT level and reports it as such. */
		private static JsonObject synthetic(Control owner, org.eclipse.swt.graphics.Point local, int button,
				JsonObject result, String osFailure) {
			SyntheticInput.click(owner, local, button, result);
			return result.put("clicked", Boolean.valueOf(button != 0 && !owner.isDisposed())) //$NON-NLS-1$
					.put("delivery", "synthetic") //$NON-NLS-1$ //$NON-NLS-2$
					.put("synthetic", Boolean.TRUE) //$NON-NLS-1$
					.put("osFailure", osFailure) //$NON-NLS-1$
					.put("note", SyntheticInput.NOTE); //$NON-NLS-1$
		}

		/** Where the pointer landed: the control under it, or why it did not arrive. */
		public record Warp(Control under, String failure) {
		}

		/** Why a display point cannot be reached because no monitor shows it, or {@code null} when one does. */
		public static String offScreen(Display display, org.eclipse.swt.graphics.Point point) {
			StringBuilder monitors = new StringBuilder();
			for (Monitor monitor : display.getMonitors()) {
				Rectangle bounds = monitor.getBounds();
				if (bounds.contains(point)) {
					return null;
				}
				monitors.append(monitors.isEmpty() ? "" : ", ").append(Bounds.describe(bounds)); //$NON-NLS-1$ //$NON-NLS-2$
			}
			return monitors.isEmpty() ? null
					: "%d,%d is on no monitor; the monitors are %s".formatted(Integer.valueOf(point.x), //$NON-NLS-1$
							Integer.valueOf(point.y), monitors);
		}

		/**
		 * Moves the pointer to a display point and reads it back, refusing a point on
		 * no monitor, which the window system would clamp to an edge.
		 */
		public static Warp warp(Display display, org.eclipse.swt.graphics.Point point, JsonObject result, String nothing,
				String action) {
			org.eclipse.swt.graphics.Point previous = display.getCursorLocation();
			result.put("point", point.x + "," + point.y) //$NON-NLS-1$ //$NON-NLS-2$
					.put("previousPointer", previous.x + "," + previous.y); //$NON-NLS-1$ //$NON-NLS-2$
			String offScreen = offScreen(display, point);
			if (offScreen != null) {
				result.put("moved", Boolean.FALSE); //$NON-NLS-1$
				return new Warp(null, "%s, so the pointer stayed where it was and %s.".formatted(offScreen, nothing)); //$NON-NLS-1$
			}
			if (HeadlessInput.applies()) {
				String failure = HeadlessInput.mouseMove(point.x, point.y);
				if (failure != null) {
					result.put("moved", Boolean.FALSE); //$NON-NLS-1$
					return new Warp(null, "The pointer was not moved, so %s: %s.".formatted(nothing, failure)); //$NON-NLS-1$
				}
			} else {
				Event move = new Event();
				move.type = SWT.MouseMove;
				move.x = point.x;
				move.y = point.y;
				if (!display.post(move)) {
					result.put("moved", Boolean.FALSE); //$NON-NLS-1$
					return new Warp(null, switch (SWT.getPlatform()) {
					case "win32" -> "Display.post refused to move the pointer, so %s. Windows refuses posted input on a locked screen or the secure desktop and while an elevated window has the input; retry, or pass delivery synthetic." //$NON-NLS-1$ //$NON-NLS-2$
							.formatted(nothing);
					case "cocoa" -> "Display.post refused to move the pointer, so %s. macOS refuses posted events unless the IDE's process has the Accessibility permission; grant it, or pass delivery synthetic." //$NON-NLS-1$ //$NON-NLS-2$
							.formatted(nothing);
					default -> "Display.post refused to move the pointer, so %s. GTK4 refuses every posted event." //$NON-NLS-1$
							.formatted(nothing);
					});
				}
			}
			org.eclipse.swt.graphics.Point arrived = arrival(display, previous, point, result);
			Control under = display.getCursorControl();
			result.put("pointer", arrived.x + "," + arrived.y) //$NON-NLS-1$ //$NON-NLS-2$
					.put("controlUnderPointer", under == null ? null : under.getClass().getSimpleName()); //$NON-NLS-1$
			if (!PointerWait.isAt(arrived, point)) {
				result.put("moved", Boolean.FALSE); //$NON-NLS-1$
				return new Warp(under, switch (SWT.getPlatform()) {
				case "cocoa" -> "The pointer did not arrive, so %s. macOS drops posted pointer events unless the IDE's process has the Accessibility permission (System Settings, Privacy & Security, Accessibility); grant it, drive the pointer from outside the IDE, or pass delivery synthetic." //$NON-NLS-1$ //$NON-NLS-2$
						.formatted(nothing);
				case HeadlessInput.METHOD -> "The pointer did not arrive, so %s. The headless backend took the move but reports the pointer elsewhere." //$NON-NLS-1$
						.formatted(nothing);
				case "win32" -> "The pointer did not arrive, so %s. Windows ignores a posted move on a locked screen or while an elevated window has the input, and a physical mouse can move it at the same moment; retry, or pass delivery synthetic." //$NON-NLS-1$ //$NON-NLS-2$
						.formatted(nothing);
				default -> "The pointer did not arrive, so %s. Native Wayland ignores pointer warps; %s needs the IDE on an X11 display without a compositor, such as Xvfb, or on GNOME's native Wayland outside a batch run in one UI turn, where mutter's RemoteDesktop moves the pointer. Other Wayland compositors offer xdg-desktop-portal's RemoteDesktop, which asks for consent in a dialog and is not supported." //$NON-NLS-1$
						.formatted(nothing, action);
				});
			}
			result.put("moved", Boolean.TRUE); //$NON-NLS-1$
			return new Warp(under, null);
		}

		/** Where the pointer is once it reached the point or, on Cocoa, the wait ran out. */
		private static org.eclipse.swt.graphics.Point arrival(Display display, org.eclipse.swt.graphics.Point previous,
				org.eclipse.swt.graphics.Point point, JsonObject result) {
			// elsewhere a move that did not arrive never will, and a wait blocks the UI thread
			if (!WindowCapture.COCOA) {
				return display.getCursorLocation();
			}
			PointerWait.Arrival arrival = COCOA_WAIT.await(previous, point, display::getCursorLocation);
			if (!arrival.arrived()) {
				result.put("pointerWaitMillis", Long.valueOf(arrival.waitedMillis())); //$NON-NLS-1$
				if (arrival.skipped()) {
					result.put("pointerWaitSkipped", Boolean.TRUE); //$NON-NLS-1$
				}
			}
			return arrival.point();
		}

		private static boolean post(Display display, int type, int button) {
			Event event = new Event();
			event.type = type;
			event.button = button;
			return display.post(event);
		}

		static boolean isInside(Control control, Control ancestor) {
			for (Control current = control; current != null; current = current.getParent()) {
				if (current == ancestor) {
					return true;
				}
			}
			return false;
		}

		private static JsonObject refusal(String reason) {
			return new JsonObject().put("clicked", Boolean.FALSE).put("moved", Boolean.FALSE).put("reason", reason); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
		}
	}

}
