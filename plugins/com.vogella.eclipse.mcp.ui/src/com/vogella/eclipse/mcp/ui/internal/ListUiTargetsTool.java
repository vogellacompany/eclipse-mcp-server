package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.e4.ui.model.application.ui.basic.MPart;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.ui.IViewReference;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchPartReference;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.views.IViewDescriptor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/** Lists shells and parts, so that a caller does not have to guess ids. */
public final class ListUiTargetsTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_list_ui_targets"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Lists open shells (title, modal, bounds) and workbench parts (id, title, visible); tells which dialog is open. nativeDialogs lists native file pickers and message boxes, detected on Windows only."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "includeAvailableViews":{"type":"boolean","default":false,"description":"Also list all registered views; use filter."},
				    "filter":{"type":"string","description":"Substring of view id or label, for availableViews."},
				    "maxResults":{"type":"integer","default":100,"minimum":1,"maximum":1000}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		boolean includeAvailableViews = args.getBoolean("includeAvailableViews", false); //$NON-NLS-1$
		String filter = args.getString("filter"); //$NON-NLS-1$
		int maxResults = args.getInt("maxResults", 100, 1, 1000); //$NON-NLS-1$
		return ScreenshotTools.onUi(() -> collect(includeAvailableViews, filter, maxResults), JsonObject::toString);
	}

	private static JsonObject collect(boolean includeAvailableViews, String filter, int maxResults) {
		Display display = Workbenches.display();
		JsonArray shells = new JsonArray();
		Shell[] ordered = display.getShells();
		for (int i = 0; i < ordered.length; i++) {
			Shell shell = ordered[i];
			Rectangle bounds = shell.getBounds();
			shells.add(new JsonObject().put("index", Integer.valueOf(i)) //$NON-NLS-1$
					.put("title", shell.getText()) //$NON-NLS-1$
					.put("kind", Shells.kind(shell)) //$NON-NLS-1$
					.put("firstControl", Shells.firstControlName(shell)) //$NON-NLS-1$
					.put("modal", Shells.isModal(shell)) //$NON-NLS-1$
					.put("visible", shell.isVisible()) //$NON-NLS-1$
					.put("bounds", Bounds.describe(bounds))); //$NON-NLS-1$
		}
		JsonArray parts = new JsonArray();
		var e4Candidates = Workbenches.e4Candidates();
		for (MPart part : Workbenches.e4Parts()) {
			String address = e4Candidates.stream().filter(c -> c.ref() == part.getWidget()).findFirst()
					.map(c -> PartAddress.address(c, e4Candidates)).orElse(part.getElementId());
			JsonObject entry = new JsonObject().put("id", part.getElementId()) //$NON-NLS-1$
					.put("title", part.getLocalizedLabel()) //$NON-NLS-1$
					.put("kind", "part") //$NON-NLS-1$ //$NON-NLS-2$
					.put("visible", Boolean.valueOf(((Control) part.getWidget()).isVisible())); //$NON-NLS-1$
			if (!address.equals(part.getElementId())) {
				entry.put("address", address); //$NON-NLS-1$
			}
			parts.add(entry);
		}
		IWorkbenchWindow window = Workbenches.ide() ? PlatformUI.getWorkbench().getActiveWorkbenchWindow() : null;
		IWorkbenchPage page = window == null ? null : window.getActivePage();
		if (page != null) {
			var candidates = PartAddress.candidates(page);
			for (var candidate : candidates) {
				var reference = candidate.ref();
				JsonObject entry = new JsonObject().put("id", candidate.id()) //$NON-NLS-1$
						.put("title", candidate.title()) //$NON-NLS-1$
						.put("kind", reference instanceof IViewReference ? "view" : "editor") //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
						.put("visible", candidate.visible()); //$NON-NLS-1$
				if (candidate.path() != null) {
					entry.put("input", candidate.path()); //$NON-NLS-1$
				}
				String address = PartAddress.address(candidate, candidates);
				if (!address.equals(candidate.id())) {
					entry.put("address", address); //$NON-NLS-1$
				}
				parts.add(entry);
			}
		}
		JsonObject result = new JsonObject().put("shells", shells).put("parts", parts); //$NON-NLS-1$ //$NON-NLS-2$
		JsonArray nativeDialogs = new JsonArray();
		NativeDialogs.list(display).forEach(dialog -> nativeDialogs.add(dialog.describe()));
		if (nativeDialogs.size() > 0) {
			result.put("nativeDialogs", nativeDialogs); //$NON-NLS-1$
		}
		if (includeAvailableViews && Workbenches.ide()) {
			addAvailableViews(result, filter, maxResults);
		}
		String unsupported = ScreenshotTools.unsupportedReason();
		if (unsupported != null) {
			result.put("captureUnsupported", unsupported); //$NON-NLS-1$
		}
		return result;
	}

	/** Every registered view, which is the set eclipse_show_view can open. */
	private static void addAvailableViews(JsonObject result, String filter, int maxResults) {
		String needle = filter == null ? null : filter.toLowerCase(Locale.ROOT);
		List<IViewDescriptor> matching = new ArrayList<>();
		for (IViewDescriptor descriptor : PlatformUI.getWorkbench().getViewRegistry().getViews()) {
			if (needle == null || descriptor.getId().toLowerCase(Locale.ROOT).contains(needle)
					|| descriptor.getLabel().toLowerCase(Locale.ROOT).contains(needle)) {
				matching.add(descriptor);
			}
		}
		matching.sort((a, b) -> a.getLabel().compareToIgnoreCase(b.getLabel()));
		result.put("availableViews", ViewTools.describe(matching, maxResults)) //$NON-NLS-1$
				.put("availableViewsTotal", Integer.valueOf(matching.size())) //$NON-NLS-1$
				.put("availableViewsTruncated", Boolean.valueOf(matching.size() > maxResults)); //$NON-NLS-1$
	}

	static List<IWorkbenchPartReference> allReferences(IWorkbenchPage page) {
		List<IWorkbenchPartReference> references = new ArrayList<>();
		references.addAll(Arrays.asList(page.getViewReferences()));
		references.addAll(Arrays.asList(page.getEditorReferences()));
		return references;
	}
}
