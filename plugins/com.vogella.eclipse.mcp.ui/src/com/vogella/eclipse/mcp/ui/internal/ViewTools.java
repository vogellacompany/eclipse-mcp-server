package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.ui.IViewPart;
import org.eclipse.ui.IViewReference;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.views.IViewDescriptor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Opens and closes workbench views.
 */
public final class ViewTools {

	private static final long UI_TIMEOUT_SECONDS = 10;

	private static final int MAX_CANDIDATES = 20;

	private ViewTools() {
	}

	/** Opens a view, by id or by the label a person reads. */
	public static final class Show implements IMcpTool {

		@Override
		public String getName() {
			return "eclipse_show_view";
		}

		@Override
		public String getDescription() {
			return "Opens a view in the active perspective. CHANGES THE PERSPECTIVE LAYOUT, which persists across restarts.";
		}

		@Override
		public String getInputSchema() {
			return """
					{
					  "type": "object",
					  "properties": {
					    "view":{"type":"string","description":"View id or label."},
					    "secondaryId":{"type":"string"},
					    "activate":{"type":"boolean","default":true,"description":"Give the view focus."}
					  },
					  "required": ["view"],
					  "additionalProperties": false
					}""";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			String wanted = args.getString("view");
			if (wanted == null) {
				return ToolErrors.missingArgument("view");
			}
			String secondaryId = args.getString("secondaryId");
			boolean activate = args.getBoolean("activate", true);
			return UiThread.call(UI_TIMEOUT_SECONDS, () -> show(wanted, secondaryId, activate));
		}

		private static JsonObject show(String wanted, String secondaryId, boolean activate) {
			IWorkbenchPage page = activePage();
			if (page == null) {
				return new JsonObject().put("shown", Boolean.FALSE)
						.put("reason", "The workbench has no active page.");
			}
			List<IViewDescriptor> matches = match(wanted);
			if (matches.isEmpty()) {
				return new JsonObject().put("shown", Boolean.FALSE)
						.put("reason", "No registered view matches '%s'.".formatted(wanted));
			}
			if (matches.size() > 1) {
				return new JsonObject().put("shown", Boolean.FALSE)
						.put("reason", "'%s' matches %d views; name one of them exactly."
								.formatted(wanted, Integer.valueOf(matches.size())))
						.put("candidates", describe(matches));
			}
			IViewDescriptor descriptor = matches.get(0);
			boolean alreadyOpen = page.findViewReference(descriptor.getId(), secondaryId) != null;
			try {
				IViewPart view = page.showView(descriptor.getId(), secondaryId,
						activate ? IWorkbenchPage.VIEW_ACTIVATE : IWorkbenchPage.VIEW_VISIBLE);
				return new JsonObject().put("shown", Boolean.TRUE)
						.put("id", descriptor.getId())
						.put("title", view.getTitle())
						.put("secondaryId", secondaryId)
						.put("wasAlreadyOpen", Boolean.valueOf(alreadyOpen))
						.put("activated", Boolean.valueOf(activate))
						.put("perspective", perspective(page));
			} catch (CoreException e) {
				return new JsonObject().put("shown", Boolean.FALSE)
						.put("id", descriptor.getId())
						.put("reason", String.valueOf(e.getMessage()));
			}
		}
	}

	/** Closes a view that is open in the active perspective. */
	public static final class Hide implements IMcpTool {

		@Override
		public String getName() {
			return "eclipse_hide_view";
		}

		@Override
		public String getDescription() {
			return "Closes an open view (not an editor) in the active perspective. CHANGES THE PERSPECTIVE LAYOUT, which persists across restarts.";
		}

		@Override
		public String getInputSchema() {
			return """
					{
					  "type": "object",
					  "properties": {
					    "view":{"type":"string","description":"View id or tab title."},
					    "secondaryId":{"type":"string"}
					  },
					  "required": ["view"],
					  "additionalProperties": false
					}""";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			String wanted = args.getString("view");
			if (wanted == null) {
				return ToolErrors.missingArgument("view");
			}
			String secondaryId = args.getString("secondaryId");
			return UiThread.call(UI_TIMEOUT_SECONDS, () -> hide(wanted, secondaryId));
		}

		private static JsonObject hide(String wanted, String secondaryId) {
			IWorkbenchPage page = activePage();
			if (page == null) {
				return new JsonObject().put("hidden", Boolean.FALSE)
						.put("reason", "The workbench has no active page.");
			}
			// resolved against open views: a closed view cannot be closed, and the registered label is not the tab text with a secondary id
			List<IViewReference> open = new ArrayList<>(List.of(page.getViewReferences()));
			List<IViewReference> matches = new ArrayList<>();
			for (IViewReference reference : open) {
				if (secondaryId != null && !secondaryId.equals(reference.getSecondaryId())) {
					continue;
				}
				if (reference.getId().equals(wanted) || wanted.equalsIgnoreCase(reference.getTitle())) {
					matches.add(reference);
				}
			}
			if (matches.isEmpty()) {
				JsonArray openViews = new JsonArray();
				for (IViewReference reference : open) {
					openViews.add(new JsonObject().put("id", reference.getId())
							.put("title", reference.getTitle())
							.put("secondaryId", reference.getSecondaryId()));
				}
				return new JsonObject().put("hidden", Boolean.FALSE)
						.put("reason", "No open view matches '%s'.".formatted(wanted))
						.put("openViews", openViews);
			}
			if (matches.size() > 1) {
				JsonArray candidates = new JsonArray();
				for (IViewReference reference : matches) {
					candidates.add(new JsonObject().put("id", reference.getId())
							.put("secondaryId", reference.getSecondaryId()));
				}
				return new JsonObject().put("hidden", Boolean.FALSE)
						.put("reason", "'%s' is open %d times; pass secondaryId to say which."
								.formatted(wanted, Integer.valueOf(matches.size())))
						.put("candidates", candidates);
			}
			IViewReference reference = matches.get(0);
			JsonObject result = new JsonObject().put("hidden", Boolean.TRUE)
					.put("id", reference.getId())
					.put("title", reference.getTitle())
					.put("secondaryId", reference.getSecondaryId())
					.put("perspective", perspective(page));
			page.hideView(reference);
			return result;
		}
	}

	static IWorkbenchPage activePage() {
		IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
		return window == null ? null : window.getActivePage();
	}

	private static String perspective(IWorkbenchPage page) {
		return page.getPerspective() == null ? null : page.getPerspective().getLabel();
	}

	/**
	 * Narrows from exact id, to exact label, to substring, and stops at the first
	 * step that finds anything. Without the ordering, an exact id that is also a
	 * substring of three other ids comes back ambiguous.
	 */
	static List<IViewDescriptor> match(String wanted) {
		IViewDescriptor[] all = PlatformUI.getWorkbench().getViewRegistry().getViews();
		for (IViewDescriptor descriptor : all) {
			if (descriptor.getId().equals(wanted)) {
				return List.of(descriptor);
			}
		}
		List<IViewDescriptor> byLabel = new ArrayList<>();
		for (IViewDescriptor descriptor : all) {
			if (wanted.equalsIgnoreCase(descriptor.getLabel())) {
				byLabel.add(descriptor);
			}
		}
		if (!byLabel.isEmpty()) {
			return byLabel;
		}
		String needle = wanted.toLowerCase(Locale.ROOT);
		List<IViewDescriptor> partial = new ArrayList<>();
		for (IViewDescriptor descriptor : all) {
			if (descriptor.getLabel().toLowerCase(Locale.ROOT).contains(needle)
					|| descriptor.getId().toLowerCase(Locale.ROOT).contains(needle)) {
				partial.add(descriptor);
			}
		}
		return partial;
	}

	static JsonArray describe(List<IViewDescriptor> descriptors) {
		return describe(descriptors, MAX_CANDIDATES);
	}

	static JsonArray describe(List<IViewDescriptor> descriptors, int limit) {
		JsonArray array = new JsonArray();
		for (IViewDescriptor descriptor : descriptors.subList(0, Math.min(limit, descriptors.size()))) {
			array.add(new JsonObject().put("id", descriptor.getId())
					.put("label", descriptor.getLabel())
					.put("category", category(descriptor)));
		}
		return array;
	}

	private static String category(IViewDescriptor descriptor) {
		String[] path = descriptor.getCategoryPath();
		return path == null || path.length == 0 ? null : String.join("/", path);
	}
}
