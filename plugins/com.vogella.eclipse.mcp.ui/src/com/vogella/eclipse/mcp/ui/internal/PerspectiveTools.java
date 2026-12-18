package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.ui.IPerspectiveDescriptor;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.PlatformUI;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Lists, switches and resets perspectives.
 */
public final class PerspectiveTools {

	private static final long UI_TIMEOUT_SECONDS = 15;

	private PerspectiveTools() {
	}

	/** Every registered perspective, and which of them is showing. */
	public static final class ListPerspectives implements IMcpTool {

		@Override
		public String getName() {
			return "eclipse_list_perspectives";
		}

		@Override
		public String getDescription() {
			return "Lists registered perspectives and which are open and active. Read-only.";
		}

		@Override
		public String getInputSchema() {
			return """
					{
					  "type": "object",
					  "properties": {
					    "filter":     {"type":"string","description":"Case insensitive substring of id or label."},
					    "maxResults": {"type":"integer","default":100,"minimum":1,"maximum":500}
					  },
					  "additionalProperties": false
					}""";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			String filter = args.getString("filter");
			int maxResults = args.getInt("maxResults", 100, 1, 500);
			return UiThread.call(UI_TIMEOUT_SECONDS, () -> collect(filter, maxResults));
		}

		private static JsonObject collect(String filter, int maxResults) {
			IWorkbenchPage page = ViewTools.activePage();
			IPerspectiveDescriptor active = page == null ? null : page.getPerspective();
			List<IPerspectiveDescriptor> open = page == null ? List.of()
					: List.of(page.getOpenPerspectives());

			String needle = filter == null ? null : filter.toLowerCase(Locale.ROOT);
			List<IPerspectiveDescriptor> matching = new ArrayList<>();
			for (IPerspectiveDescriptor descriptor : PlatformUI.getWorkbench().getPerspectiveRegistry()
					.getPerspectives()) {
				if (needle == null || descriptor.getId().toLowerCase(Locale.ROOT).contains(needle)
						|| descriptor.getLabel().toLowerCase(Locale.ROOT).contains(needle)) {
					matching.add(descriptor);
				}
			}
			matching.sort((a, b) -> a.getLabel().compareToIgnoreCase(b.getLabel()));

			JsonArray perspectives = new JsonArray();
			for (IPerspectiveDescriptor descriptor : matching.subList(0, Math.min(maxResults, matching.size()))) {
				perspectives.add(describe(descriptor).put("open", Boolean.valueOf(open.contains(descriptor)))
						.put("active", Boolean.valueOf(descriptor.equals(active))));
			}
			JsonArray openIds = new JsonArray();
			for (IPerspectiveDescriptor descriptor : open) {
				openIds.add(descriptor.getId());
			}
			return new JsonObject().put("active", active == null ? null : describe(active))
					.put("open", openIds)
					.put("perspectives", perspectives)
					.put("total", Integer.valueOf(matching.size()))
					.put("truncated", Boolean.valueOf(matching.size() > maxResults));
		}
	}

	/** Shows another perspective in the active window. */
	public static final class Switch implements IMcpTool {

		@Override
		public String getName() {
			return "eclipse_switch_perspective";
		}

		@Override
		public String getDescription() {
			return "Switches the active window to a perspective by id or label. CHANGES WHAT THE USER SEES. Reports previousPerspective; an ambiguous name is refused with candidates.";
		}

		@Override
		public String getInputSchema() {
			return """
					{
					  "type": "object",
					  "required": ["perspective"],
					  "properties": {
					    "perspective": {"type":"string","description":"Perspective id or label, e.g. Java. See eclipse_list_perspectives."},
					    "reset":       {"type":"boolean","default":false,"description":"Also reset its layout, DISCARDING the user's changes to it."}
					  },
					  "additionalProperties": false
					}""";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			String wanted = args.getString("perspective");
			if (wanted == null) {
				return ToolErrors.missingArgument("perspective");
			}
			boolean reset = args.getBoolean("reset", false);
			return UiThread.call(UI_TIMEOUT_SECONDS, () -> apply(wanted, reset));
		}

		private static JsonObject apply(String wanted, boolean reset) {
			IWorkbenchPage page = ViewTools.activePage();
			if (page == null) {
				return new JsonObject().put("switched", Boolean.FALSE)
						.put("reason", "The workbench has no active page.");
			}
			List<IPerspectiveDescriptor> matches = match(wanted);
			if (matches.isEmpty()) {
				return new JsonObject().put("switched", Boolean.FALSE)
						.put("reason", "No registered perspective matches '%s'.".formatted(wanted))
						.put("note", "Use eclipse_list_perspectives to see the ids.");
			}
			if (matches.size() > 1) {
				JsonArray candidates = new JsonArray();
				for (IPerspectiveDescriptor descriptor : matches) {
					candidates.add(describe(descriptor));
				}
				return new JsonObject().put("switched", Boolean.FALSE)
						.put("reason", "'%s' matches %d perspectives; name one of them exactly."
								.formatted(wanted, Integer.valueOf(matches.size())))
						.put("candidates", candidates);
			}
			IPerspectiveDescriptor target = matches.get(0);
			IPerspectiveDescriptor previous = page.getPerspective();
			page.setPerspective(target);
			if (reset) {
				page.resetPerspective();
			}
			return new JsonObject().put("switched", Boolean.TRUE)
					.put("id", target.getId())
					.put("label", target.getLabel())
					.put("wasAlreadyActive", Boolean.valueOf(target.equals(previous)))
					.put("reset", Boolean.valueOf(reset))
					.put("previousPerspective", previous == null ? null : describe(previous))
					.put("note", "Pass previousPerspective.id back to return to it.");
		}
	}

	/** Puts the active perspective back to the layout it was registered with. */
	public static final class Reset implements IMcpTool {

		@Override
		public String getName() {
			return "eclipse_reset_perspective";
		}

		@Override
		public String getDescription() {
			return "Resets the active perspective to its registered layout without a dialog. CHANGES WHAT THE USER SEES and DISCARDS the current layout; cannot be undone.";
		}

		@Override
		public String getInputSchema() {
			return """
					{
					  "type": "object",
					  "properties": {
					    "confirm": {"type":"boolean","default":false,"description":"Must be true."}
					  },
					  "additionalProperties": false
					}""";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			if (!args.getBoolean("confirm", false)) {
				return McpToolResult
						.error("Resetting discards the current layout of the active perspective and cannot be undone. Pass confirm true.");
			}
			return UiThread.call(UI_TIMEOUT_SECONDS, PerspectiveTools::reset);
		}
	}

	private static JsonObject reset() {
		IWorkbenchPage page = ViewTools.activePage();
		if (page == null) {
			return new JsonObject().put("reset", Boolean.FALSE)
					.put("reason", "The workbench has no active page.");
		}
		IPerspectiveDescriptor active = page.getPerspective();
		if (active == null) {
			return new JsonObject().put("reset", Boolean.FALSE)
					.put("reason", "The active page has no perspective.");
		}
		page.resetPerspective();
		return new JsonObject().put("reset", Boolean.TRUE).put("perspective", describe(active));
	}

	static JsonObject describe(IPerspectiveDescriptor descriptor) {
		return new JsonObject().put("id", descriptor.getId()).put("label", descriptor.getLabel());
	}

	/**
	 * Exact id, then exact label, then substring, stopping at the first step that
	 * matches anything, for the same reason {@link ViewTools#match} does it.
	 */
	static List<IPerspectiveDescriptor> match(String wanted) {
		IPerspectiveDescriptor[] all = PlatformUI.getWorkbench().getPerspectiveRegistry().getPerspectives();
		for (IPerspectiveDescriptor descriptor : all) {
			if (descriptor.getId().equals(wanted)) {
				return List.of(descriptor);
			}
		}
		List<IPerspectiveDescriptor> byLabel = new ArrayList<>();
		for (IPerspectiveDescriptor descriptor : all) {
			if (wanted.equalsIgnoreCase(descriptor.getLabel())) {
				byLabel.add(descriptor);
			}
		}
		if (!byLabel.isEmpty()) {
			return byLabel;
		}
		String needle = wanted.toLowerCase(Locale.ROOT);
		List<IPerspectiveDescriptor> partial = new ArrayList<>();
		for (IPerspectiveDescriptor descriptor : all) {
			if (descriptor.getLabel().toLowerCase(Locale.ROOT).contains(needle)
					|| descriptor.getId().toLowerCase(Locale.ROOT).contains(needle)) {
				partial.add(descriptor);
			}
		}
		return partial;
	}
}
