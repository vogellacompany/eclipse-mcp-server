package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Widget;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

public final class InspectWidgetTool implements IMcpTool {

	private static final List<String> DEFAULT_PROPERTIES = List.of("background-color", "color", //$NON-NLS-1$ //$NON-NLS-2$
			"font-family", "font-size", "font-weight", "border-color", "swt-selected-tab-fill"); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$

	@Override
	public String getName() {
		return "eclipse_inspect_widget"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Reports one widget: class, style bits, CSS element, id, classes, bounds, ancestors and CSS properties. 'computed' is the live value; only 'declared' and 'origin' show a rule set it. With backgroundImage set, the reported colors are not what is on screen. Read only."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "part":{"type":"string","description":"Part id; omit to address a shell. id@editor input path or title if ambiguous."},
				    "shellTitle":{"type":"string","description":"Shell title substring."},
				    "shell":{"type":"string","description":"'popup', index from eclipse_list_ui_targets, or bounds. Wins over shellTitle."},
				    "path":{"type":"string","description":"Path from eclipse_get_widget_tree, e.g. 0/2/1 or 2/i0; omit for the root."},
				    "properties":{"type":"array","items":{"type":"string"},"description":"CSS properties; default colours, font and swt-selected-tab-fill."},
				    "pseudo":{"type":"string","description":"Pseudo class such as hover, selected, checked."},
				    "includeToolbar":{"type":"boolean","default":false,"description":"Start at the part stack."}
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
		String pseudo = args.getString("pseudo"); //$NON-NLS-1$
		List<String> properties = new ArrayList<>();
		if (arguments != null && arguments.get("properties") instanceof List<?> list) { //$NON-NLS-1$
			list.forEach(value -> properties.add(String.valueOf(value)));
		}
		if (properties.isEmpty()) {
			properties.addAll(DEFAULT_PROPERTIES);
		}
		return UiThread.call(15, () -> inspect(partId, shellTitle, path, properties, pseudo,
				args.getBoolean("includeToolbar", false))); //$NON-NLS-1$
	}

	private static JsonArray styleNames(Widget widget) {
		JsonArray names = new JsonArray();
		WidgetStyle.names(widget).forEach(names::add);
		return names;
	}

	private static JsonObject inspect(String partId, String shellTitle, String path, List<String> properties,
			String pseudo, boolean includeToolbar) {
		Control root = WidgetTools.rootOf(partId, shellTitle, includeToolbar);
		if (root == null) {
			return new JsonObject().put("found", Boolean.FALSE) //$NON-NLS-1$
					.put("reason", //$NON-NLS-1$
							"No such part or shell, or the part is not open. Use eclipse_list_ui_targets.");
		}
		Widget control = WidgetTools.resolve(root, path);
		if (control == null) {
			return new JsonObject().put("found", Boolean.FALSE) //$NON-NLS-1$
					.put("reason", //$NON-NLS-1$
							"The path '%s' does not resolve. Read a current one from eclipse_get_widget_tree."
									.formatted(path));
		}
		JsonArray ancestors = new JsonArray();
		for (Control parent = WidgetTools.parentOf(control); parent != null; parent = parent.getParent()) {
			ancestors.add(CssStyling.describe(parent).put("class", parent.getClass().getName())); //$NON-NLS-1$
		}
		JsonObject result = CssStyling.describe(control).put("found", Boolean.TRUE) //$NON-NLS-1$
				.put("path", path == null || path.isBlank() ? "/" : path.strip()) //$NON-NLS-1$ //$NON-NLS-2$
				.put("kind", WidgetTools.kindOf(control)) //$NON-NLS-1$
				.put("class", control.getClass().getName()) //$NON-NLS-1$
				.put("style", styleNames(control)) //$NON-NLS-1$
				.put("styleBits", "0x" + Integer.toHexString(control.getStyle())) //$NON-NLS-1$ //$NON-NLS-2$
				.put("accessibleName", AccessibleNames.of(control)) //$NON-NLS-1$
				.put("bounds", WidgetTools.bounds(control)) //$NON-NLS-1$
				.put("visible", control instanceof Control visible ? Boolean.valueOf(visible.isVisible()) : null) //$NON-NLS-1$
				.put("pseudo", pseudo); //$NON-NLS-1$
		CssStyling.styles(control, properties, pseudo, result);
		if (control instanceof Control painted && painted.getBackgroundImage() != null) {
			// the image is on screen and the reported colour is not, and it is not the
			// colour under the image either: CTabFolder.updateBkImages clears it
			result.put("backgroundImage", Boolean.TRUE) //$NON-NLS-1$
					.put("backgroundImageNote", //$NON-NLS-1$
							"This control paints a background image, so nothing reported here is what is on screen. Do not read the computed background-color as the colour under the image either: a CTabFolder handing its children a gradient calls setBackground(null) on each of them first, so the value read back is the window system's default for that widget and has no relationship to the theme. Three different colours are then in play for one widget, and the computed one is the least relevant.");
		}
		return result.put("ancestors", ancestors) //$NON-NLS-1$
				.put("matchedRulesNote", //$NON-NLS-1$
						"Which rules matched, and from which stylesheet, is not reported: the engine keeps the merged declaration and not the rules it came from. 'declared' is that declaration, so it says whether a rule decided the property; finding the rule itself still means reading the stylesheets.");
	}
}
