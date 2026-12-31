package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IEditorReference;
import org.eclipse.ui.IWorkbenchPage;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Lists the open editors and closes them.
 */
public final class EditorTools {

	private static final long UI_TIMEOUT_SECONDS = 15;

	private EditorTools() {
	}

	/** What is open, in tab order, and which of it is unsaved. */
	public static final class ListEditors implements IMcpTool {

		@Override
		public String getName() {
			return "eclipse_list_editors";
		}

		@Override
		public String getDescription() {
			return "Lists open editors in tab order with file, active and unsaved state. Read-only.";
		}

		@Override
		public String getInputSchema() {
			return """
					{"type":"object","properties":{},"additionalProperties":false}""";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			return UiThread.call(UI_TIMEOUT_SECONDS, ListEditors::collect);
		}

		private static JsonObject collect() {
			IWorkbenchPage page = ViewTools.activePage();
			if (page == null) {
				return new JsonObject().put("editors", new JsonArray())
						.put("total", Integer.valueOf(0))
						.put("dirty", Integer.valueOf(0))
						.put("note", "The workbench has no active page.");
			}
			IEditorPart active = page.getActiveEditor();
			JsonArray editors = new JsonArray();
			int dirty = 0;
			for (IEditorReference reference : page.getEditorReferences()) {
				IEditorPart editor = reference.getEditor(false);
				boolean isDirty = reference.isDirty();
				if (isDirty) {
					dirty++;
				}
				editors.add(new JsonObject().put("title", reference.getTitle())
						.put("id", reference.getId())
						.put("path", path(reference))
						.put("dirty", Boolean.valueOf(isDirty))
						.put("active", Boolean.valueOf(editor != null && editor == active))
						.put("pinned", Boolean.valueOf(reference.isPinned())));
			}
			return new JsonObject().put("total", Integer.valueOf(editors.size()))
					.put("dirty", Integer.valueOf(dirty))
					.put("editors", editors);
		}
	}

	/** Closes editors, and refuses to lose unsaved work by accident. */
	public static final class CloseEditor implements IMcpTool {

		@Override
		public String getName() {
			return "eclipse_close_editor";
		}

		@Override
		public String getDescription() {
			return "Closes editors by path, title or all. CHANGES WHAT THE IDE SHOWS. A dirty editor is refused unless save or discardUnsaved (LOSES THE CHANGES) is passed. No save prompt opens.";
		}

		@Override
		public String getInputSchema() {
			return """
					{
					  "type": "object",
					  "properties": {
					    "path":           {"type":"string","description":"Workspace path of the editor's file."},
					    "title":          {"type":"string","description":"Editor tab title or substring."},
					    "all":            {"type":"boolean","default":false},
					    "save":           {"type":"boolean","default":false,"description":"Save a dirty editor before closing."},
					    "discardUnsaved": {"type":"boolean","default":false,"description":"Close a dirty editor and LOSE its changes."}
					  },
					  "additionalProperties": false
					}""";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			String path = args.getString("path");
			String title = args.getString("title");
			boolean all = args.getBoolean("all", false);
			if (path == null && title == null && !all) {
				return McpToolResult
						.error("Select editors with 'path', 'title' or 'all'; refusing to close every editor by omission.");
			}
			boolean save = args.getBoolean("save", false);
			boolean discard = args.getBoolean("discardUnsaved", false);
			return UiThread.call(UI_TIMEOUT_SECONDS, () -> close(path, title, all, save, discard));
		}

		private static JsonObject close(String path, String title, boolean all, boolean save, boolean discard) {
			IWorkbenchPage page = ViewTools.activePage();
			if (page == null) {
				return new JsonObject().put("closed", Integer.valueOf(0))
						.put("reason", "The workbench has no active page.");
			}
			List<IEditorReference> selected = new ArrayList<>();
			for (IEditorReference reference : page.getEditorReferences()) {
				if (all || (path != null && path.equals(path(reference)))
						|| (title != null && reference.getTitle() != null
								&& reference.getTitle().toLowerCase(Locale.ROOT).contains(title.toLowerCase(Locale.ROOT)))) {
					selected.add(reference);
				}
			}
			if (selected.isEmpty()) {
				return new JsonObject().put("closed", Integer.valueOf(0))
						.put("reason", "No open editor matches.")
						.put("openEditors", ListEditors.collect().remove("editors"));
			}

			JsonArray closed = new JsonArray();
			JsonArray refused = new JsonArray();
			JsonArray saved = new JsonArray();
			List<IEditorReference> closing = new ArrayList<>();
			for (IEditorReference reference : selected) {
				JsonObject entry = new JsonObject().put("title", reference.getTitle()).put("path", path(reference));
				if (!reference.isDirty()) {
					closing.add(reference);
					closed.add(entry);
					continue;
				}
				if (save) {
					IEditorPart editor = reference.getEditor(true);
					IFile file = editor == null ? null : editor.getEditorInput().getAdapter(IFile.class);
					if (file != null && !(file.exists() && file.isSynchronized(IResource.DEPTH_ZERO))) {
						// the editor would ask in a modal dialog whether to overwrite
						refused.add(entry.put("reason", "The file changed on disk or was deleted since the editor opened it, so saving would ask. Pass discardUnsaved to lose the editor's changes, or let the user save."));
						continue;
					}
					if (editor != null) {
						// through the editor, not through closeEditors(refs, true), which is
						// the path that can raise a save prompt nobody is there to answer
						editor.doSave(new NullProgressMonitor());
					}
					if (editor == null || editor.isDirty()) {
						refused.add(entry.put("reason", "The save did not clear the dirty state."));
						continue;
					}
					saved.add(entry);
					closing.add(reference);
					closed.add(entry);
				} else if (discard) {
					closing.add(reference);
					closed.add(entry.put("discardedUnsavedChanges", Boolean.TRUE));
				} else {
					refused.add(entry.put("reason",
							"It has unsaved changes. Pass save to save it first, or discardUnsaved to lose them."));
				}
			}
			if (!closing.isEmpty()) {
				page.closeEditors(closing.toArray(IEditorReference[]::new), false);
			}
			List<IEditorReference> open = List.of(page.getEditorReferences());
			long left = closing.stream().filter(open::contains).count();
			return new JsonObject().put("closed", Long.valueOf(closed.size() - left))
					.put("stillOpen", left == 0 ? null : Long.valueOf(left))
					.put("refused", Integer.valueOf(refused.size()))
					.put("saved", saved)
					.put("closedEditors", closed)
					.put("refusedEditors", refused);
		}
	}

	/** The workspace path the editor shows, or {@code null} for anything not file backed. */
	static String path(IEditorReference reference) {
		return PartAddress.inputPath(reference);
	}
}
