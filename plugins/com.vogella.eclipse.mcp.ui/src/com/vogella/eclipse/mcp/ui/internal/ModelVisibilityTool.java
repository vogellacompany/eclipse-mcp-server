package com.vogella.eclipse.mcp.ui.internal;

import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.e4.core.contexts.IEclipseContext;
import org.eclipse.e4.ui.model.application.MApplication;
import org.eclipse.e4.ui.model.application.ui.MUIElement;
import org.eclipse.e4.ui.model.application.ui.basic.MPart;
import org.eclipse.e4.ui.model.application.ui.menu.MMenuElement;
import org.eclipse.e4.ui.model.application.ui.menu.MToolBar;
import org.eclipse.e4.ui.model.application.ui.menu.MToolBarElement;
import org.eclipse.e4.ui.workbench.modeling.EModelService;
import org.eclipse.ui.PlatformUI;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Shows and hides elements of the e4 application model by id.
 * <p>
 * This is the other visibility, and the difference from
 * eclipse_set_ide_visibility matters. That one calls
 * {@code Shell.setVisible} and touches nothing the workbench remembers, so it
 * cannot outlive the session. This one writes the model, which is what reaches
 * a trim bar or one window of several, and which the workbench PERSISTS on
 * exit: an element hidden here comes back hidden at the next start.
 */
public final class ModelVisibilityTool implements IMcpTool {

	private static final long UI_TIMEOUT_SECONDS = 10;

	@Override
	public String getName() {
		return "eclipse_set_model_visibility";
	}

	@Override
	public String getDescription() {
		return "Shows or hides an e4 application model element by id (trim bars, menus, model menu and toolbar items, windows). CHANGES WHAT THE USER SEES AND PERSISTS across restarts; dry run by default. Hiding the only window leaves the IDE invisible on every later start.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "required": ["elementId"],
				  "properties": {
				    "elementId":    {"type":"string","description":"Model element id as in Model Spy, e.g. org.eclipse.ui.trim.status."},
				    "visible":      {"type":"boolean","description":"false removes it from the layout."},
				    "toBeRendered": {"type":"boolean","description":"false discards the widget; refused for a window."},
				    "dryRun":       {"type":"boolean","default":true},
				    "maxResults":   {"type":"integer","default":20,"minimum":1,"maximum":200}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		if (!PlatformUI.isWorkbenchRunning()) {
			return McpToolResult.error(Workbenches.noIde());
		}
		ToolArguments args = ToolArguments.of(arguments);
		String elementId = args.getString("elementId");
		if (elementId == null) {
			return McpToolResult.error("The argument 'elementId' is required. eclipse_get_widget_tree and the Model Spy show the ids.");
		}
		Boolean visible = args.has("visible") ? Boolean.valueOf(args.getBoolean("visible", true)) : null;
		Boolean rendered = args.has("toBeRendered") ? Boolean.valueOf(args.getBoolean("toBeRendered", true)) : null;
		if (visible == null && rendered == null) {
			return McpToolResult.error("Nothing to change: pass 'visible', 'toBeRendered', or both.");
		}
		boolean dryRun = args.getBoolean("dryRun", true);
		int maxResults = args.getInt("maxResults", 20, 1, 200);

		UiThread.Outcome outcome = UiThread.run(UI_TIMEOUT_SECONDS,
				() -> apply(elementId, visible, rendered, dryRun, maxResults));
		if (outcome.error() != null) {
			return McpToolResult.error("Could not change the model: " + outcome.error());
		}
		JsonObject result = outcome.value();
		return Boolean.FALSE.equals(result.remove("ok")) ? McpToolResult.error(result.toString())
				: McpToolResult.of(result.toString());
	}

	private static JsonObject apply(String elementId, Boolean visible, Boolean rendered, boolean dryRun,
			int maxResults) {
		IEclipseContext context = PlatformUI.getWorkbench().getService(IEclipseContext.class);
		EModelService modelService = context == null ? null : context.get(EModelService.class);
		MApplication application = context == null ? null : context.get(MApplication.class);
		if (modelService == null || application == null) {
			return new JsonObject().put("ok", Boolean.FALSE)
					.put("error", "This workbench exposes no e4 model service.");
		}
		List<MUIElement> found = find(modelService, application, elementId);
		if (found.isEmpty()) {
			return new JsonObject().put("ok", Boolean.FALSE)
					.put("error",
							"No model element with id '%s'. eclipse_get_widget_tree and the Model Spy list the ids; a view's id is the part id."
									.formatted(elementId));
		}
		JsonArray elements = new JsonArray();
		int changed = 0;
		for (MUIElement element : found) {
			// every match is changed; maxResults only caps what is reported
			boolean report = elements.size() < maxResults;
			JsonObject entry = new JsonObject().put("id", element.getElementId())
					.put("type", element.getClass().getInterfaces().length == 0 ? element.getClass().getSimpleName()
							: element.getClass().getInterfaces()[0].getSimpleName())
					.put("wasVisible", Boolean.valueOf(element.isVisible()))
					.put("wasToBeRendered", Boolean.valueOf(element.isToBeRendered()));
			String part = owningPart(modelService, element);
			if (part != null) {
				entry.put("part", part);
			}
			boolean isWindow = element instanceof org.eclipse.e4.ui.model.application.ui.basic.MWindow;
			if (rendered != null && !rendered.booleanValue() && isWindow) {
				if (report) {
					elements.add(entry.put("changed", Boolean.FALSE)
							.put("refusedBecause",
									"Discarding a window's widget leaves the workbench without one, and the model remembers it. Hide the IDE with eclipse_set_ide_visibility instead, which does not persist."));
				}
				continue;
			}
			if (!dryRun) {
				if (visible != null) {
					element.setVisible(visible.booleanValue());
				}
				if (rendered != null) {
					element.setToBeRendered(rendered.booleanValue());
				}
				changed++;
			}
			if (report) {
				elements.add(entry.put("changed", Boolean.valueOf(!dryRun))
						.put("visible", visible == null ? Boolean.valueOf(element.isVisible()) : visible)
						.put("toBeRendered", rendered == null ? Boolean.valueOf(element.isToBeRendered()) : rendered));
			}
		}
		return new JsonObject().put("elementId", elementId)
				.put("matched", Integer.valueOf(found.size()))
				.put("changed", Integer.valueOf(changed))
				.put("truncated", Boolean.valueOf(found.size() > elements.size()))
				.put("elements", elements)
				.put("note", note(dryRun, visible));
	}

	/** Every element with the id, including the menus and toolbars of parts. */
	public static List<MUIElement> find(EModelService modelService, MApplication application, String elementId) {
		return modelService.findElements(application, elementId, MUIElement.class, null,
				EModelService.ANYWHERE | EModelService.IN_MAIN_MENU | EModelService.IN_PART);
	}

	/** The id of the part whose menu or toolbar holds the element, or {@code null}. */
	public static String owningPart(EModelService modelService, MUIElement element) {
		for (MUIElement e = modelService.getContainer(element); e != null; e = modelService.getContainer(e)) {
			if (e instanceof MPart part) {
				return part.getElementId();
			}
			if (!(e instanceof MMenuElement || e instanceof MToolBarElement || e instanceof MToolBar)) {
				return null;
			}
		}
		return null;
	}

	private static String note(boolean dryRun, Boolean visible) {
		if (dryRun) {
			return "Nothing was changed. Pass dryRun false to apply it, and note that the workbench saves the model on exit, so this outlives the session.";
		}
		if (Boolean.FALSE.equals(visible)) {
			return "THIS IS REMEMBERED: the workbench saves the model when it exits, so the element stays hidden after a restart. Call this again with visible true to bring it back; nothing in the IDE's own menus will.";
		}
		return "The model was changed, and the workbench saves it on exit, so this survives a restart.";
	}
}
