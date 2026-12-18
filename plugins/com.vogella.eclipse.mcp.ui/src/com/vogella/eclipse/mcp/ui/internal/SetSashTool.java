package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.SashForm;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Sash;
import org.eclipse.swt.widgets.Widget;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Moves a sash of a SashForm to a pixel position by sending it the Selection event a finished drag sends.
 */
public final class SetSashTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_set_sash";
	}

	@Override
	public String getDescription() {
		return "Sets a SashForm split so the visible control before the sash gets 'position' pixels. CHANGES WHAT IS ON SCREEN. 'clamped' means a minimum size applied. Workbench part stacks are not SashForms.";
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
				    "path":{"type":"string","description":"SashForm or Sash path from eclipse_get_widget_tree."},
				    "position":{"type":"integer","minimum":0,"description":"Width or height in pixels of the control before the sash."},
				    "sashIndex":{"type":"integer","minimum":0,"default":0,"description":"With a SashForm path: which sash, hidden controls skipped."}
				  },
				  "required": ["path","position"],
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String path = args.getString("path");
		if (path == null || !args.has("position")) {
			return McpToolResult.error("The arguments 'path' and 'position' are required; eclipse_get_widget_tree reports the paths.");
		}
		int position = args.getInt("position", 0, 0, 100_000);
		Integer sashIndex = args.has("sashIndex") ? Integer.valueOf(args.getInt("sashIndex", 0, 0, 1000)) : null;
		String part = args.getString("part");
		String shell = Shells.spec(args);
		return UiThread.call(15, () -> {
			Control root = WidgetTools.rootOf(part, shell, false);
			if (root == null) {
				return refusal("No such part or shell, or the part is not open. Use eclipse_list_ui_targets.");
			}
			Widget target = WidgetTools.resolve(root, path);
			if (target == null) {
				return refusal("The path '%s' does not resolve under this part or shell.".formatted(path));
			}
			int slash = path.lastIndexOf('/');
			String formPath = target instanceof SashForm ? path : slash >= 0 ? path.substring(0, slash) : "";
			return set(target, sashIndex, position, formPath);
		});
	}

	/**
	 * Moves sash {@code sashIndex} of the SashForm {@code target} is, or belongs to, so the control before it is
	 * {@code position} pixels; {@code formPath}, when known, prefixes the children's paths. Runs on the UI thread.
	 */
	public static JsonObject set(Widget target, Integer sashIndex, int position, String formPath) {
		SashForm form;
		int index;
		if (target instanceof Sash sash && sash.getParent() instanceof SashForm parent) {
			form = parent;
			index = sashesOf(form).indexOf(sash);
			if (sashIndex != null && sashIndex.intValue() != index) {
				return refusal("The path names sash %d, and sashIndex says %d; give one of them."
						.formatted(Integer.valueOf(index), sashIndex));
			}
		} else if (target instanceof SashForm sashForm) {
			form = sashForm;
			index = sashIndex == null ? 0 : sashIndex.intValue();
		} else {
			return refusal("The widget is a %s, not a SashForm or one of its sashes.".formatted(target.getClass().getSimpleName()));
		}
		if (form.getMaximizedControl() != null) {
			return refusal("The SashForm shows one control maximized and has no visible sash.");
		}
		boolean sideBySide = form.getOrientation() == SWT.HORIZONTAL;
		Rectangle area = form.getClientArea();
		if (!form.isVisible() || (sideBySide ? area.width : area.height) <= 0) {
			return refusal("The SashForm is not visible, so it has no size to split.");
		}
		List<Sash> sashes = sashesOf(form);
		List<Control> controls = visibleControls(form);
		if (sashes.size() != Math.max(0, controls.size() - 1)) {
			// a control was shown or hidden and SashForm rebuilds its sashes on the next layout
			form.layout(true);
			sashes = sashesOf(form);
			controls = visibleControls(form);
		}
		if (index < 0 || index >= sashes.size() || index + 1 >= controls.size()) {
			return refusal("The SashForm has %d sashes between %d visible controls, so there is no sash %d."
					.formatted(Integer.valueOf(sashes.size()), Integer.valueOf(controls.size()), Integer.valueOf(index)));
		}
		Sash sash = sashes.get(index);
		if (!sash.isEnabled()) {
			return refusal("Sash %d is disabled, so a user could not drag it either.".formatted(Integer.valueOf(index)));
		}
		Control before = controls.get(index);
		JsonObject result = new JsonObject().put("orientation", sideBySide ? "horizontal" : "vertical")
				.put("sashIndex", Integer.valueOf(index)).put("requestedPosition", Integer.valueOf(position))
				.put("previousPosition", Integer.valueOf(size(before, sideBySide)))
				.put("weightsBefore", weights(form));
		Rectangle bounds = sash.getBounds();
		int shift = position - size(before, sideBySide);
		int x = sideBySide ? bounds.x + shift : bounds.x;
		int y = sideBySide ? bounds.y : bounds.y + shift;
		// a person's drag moves the sash, where SashForm may hold it at a side's minimum, and is released where it stopped
		Event moving = drag(bounds, x, y);
		moving.detail = SWT.DRAG;
		sash.notifyListeners(SWT.Selection, moving);
		boolean clamped = moving.x != x || moving.y != y;
		if (!sash.isDisposed()) {
			sash.notifyListeners(SWT.Selection, drag(bounds, moving.x, moving.y));
		}
		if (form.isDisposed()) {
			return result.put("changed", Boolean.TRUE).put("sashFormDisposed", Boolean.TRUE);
		}
		int effective = before.isDisposed() ? -1 : size(before, sideBySide);
		result.put("position", Integer.valueOf(effective))
				.put("clamped", Boolean.valueOf(clamped))
				.put("weightsAfter", weights(form))
				.put("children", children(form, formPath));
		if (formPath != null) {
			result.put("sashFormPath", formPath);
		}
		if (effective != position) {
			result.put("note", clamped
					? "SashForm keeps each side of a sash at a minimum size, and 'position' is where the sash stopped."
					: "The control ended up at a different size than requested; a listener on the sash or the layout moved it.");
		}
		return result.put("changed", Boolean.TRUE);
	}

	/** A Selection event of a drag of the sash at {@code x}, {@code y}, released unless its detail says otherwise. */
	private static Event drag(Rectangle bounds, int x, int y) {
		Event event = new Event();
		event.x = x;
		event.y = y;
		event.width = bounds.width;
		event.height = bounds.height;
		event.doit = true;
		return event;
	}

	/** The sashes in the order SashForm keeps them, which is the order of the controls they separate. */
	private static List<Sash> sashesOf(SashForm form) {
		List<Sash> sashes = new ArrayList<>();
		for (Control child : form.getChildren()) {
			if (child instanceof Sash sash) {
				sashes.add(sash);
			}
		}
		return sashes;
	}

	private static List<Control> visibleControls(SashForm form) {
		List<Control> controls = new ArrayList<>();
		for (Control child : form.getChildren()) {
			if (!(child instanceof Sash) && child.getVisible()) {
				controls.add(child);
			}
		}
		return controls;
	}

	private static int size(Control control, boolean sideBySide) {
		Rectangle bounds = control.getBounds();
		return sideBySide ? bounds.width : bounds.height;
	}

	private static JsonArray weights(SashForm form) {
		JsonArray weights = new JsonArray();
		for (int weight : form.getWeights()) {
			weights.add(Integer.valueOf(weight));
		}
		return weights;
	}

	private static JsonArray children(SashForm form, String formPath) {
		JsonArray children = new JsonArray();
		Control[] all = form.getChildren();
		for (int i = 0; i < all.length; i++) {
			Control child = all[i];
			Rectangle bounds = child.getBounds();
			Rectangle inShell = form.getDisplay().map(form, form.getShell(), bounds);
			Rectangle inDisplay = form.getDisplay().map(form, null, bounds);
			JsonObject entry = new JsonObject().put("index", Integer.valueOf(i));
			if (formPath != null) {
				entry.put("path", formPath.isEmpty() ? String.valueOf(i) : formPath + "/" + i);
			}
			children.add(entry.put("type", child.getClass().getSimpleName())
					.put("visible", Boolean.valueOf(child.getVisible()))
					.put("bounds", rectangle(bounds))
					.put("boundsInShell", rectangle(inShell))
					.put("boundsInDisplay", rectangle(inDisplay)));
		}
		return children;
	}

	private static JsonObject rectangle(Rectangle bounds) {
		return new JsonObject().put("x", Integer.valueOf(bounds.x)).put("y", Integer.valueOf(bounds.y))
				.put("width", Integer.valueOf(bounds.width)).put("height", Integer.valueOf(bounds.height));
	}

	private static JsonObject refusal(String reason) {
		return new JsonObject().put("changed", Boolean.FALSE).put("reason", reason);
	}
}
