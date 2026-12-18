package com.vogella.eclipse.mcp.ui.internal;

import java.util.Map;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.runtime.Adapters;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jface.text.ITextSelection;
import org.eclipse.jface.viewers.ISelectionProvider;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IEditorReference;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.texteditor.ITextEditor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reports the file in the active editor, the cursor position and the selection.
 */
public final class GetEditorContextTool implements IMcpTool {

	private static final int MAX_SELECTED_TEXT = 2000;

	private static final long UI_TIMEOUT_SECONDS = 5;

	@Override
	public String getName() {
		return "eclipse_get_editor_context";
	}

	@Override
	public String getDescription() {
		return "Returns the active editor's file, cursor position and selection, plus all open editors with dirty flags. Use it to resolve 'this method' or 'this file'. eclipse_read_working_copy returns unsaved text.";
	}

	@Override
	public String getInputSchema() {
		return """
				{"type":"object","properties":{},"additionalProperties":false}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		if (!PlatformUI.isWorkbenchRunning()) {
			return McpToolResult.of(noEditor().toString());
		}
		return UiThread.call(UI_TIMEOUT_SECONDS, GetEditorContextTool::collect);
	}

	private static JsonObject collect() {
		IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
		IWorkbenchPage page = window == null ? null : window.getActivePage();
		IEditorPart editor = page == null ? null : page.getActiveEditor();
		if (editor == null) {
			return noEditor();
		}
		IFile file = Adapters.adapt(editor.getEditorInput(), IFile.class);
		JsonObject context = new JsonObject().put("hasActiveEditor", true)
				.put("title", editor.getTitle())
				.put("path", file == null ? null : file.getFullPath().toString())
				.put("project", file == null ? null : file.getProject().getName())
				.put("dirty", editor.isDirty());
		addSelection(editor, context);
		context.put("openEditors", openEditors(page));
		return context;
	}

	/**
	 * Every open editor with its dirty flag. A file read from disk while its editor
	 * is dirty is not the file the user is looking at, and nothing outside the IDE
	 * can tell.
	 */
	private static JsonArray openEditors(IWorkbenchPage page) {
		JsonArray editors = new JsonArray();
		for (IEditorReference reference : page.getEditorReferences()) {
			editors.add(new JsonObject().put("title", reference.getTitle())
					.put("path", EditorTools.path(reference))
					.put("dirty", reference.isDirty()));
		}
		return editors;
	}

	private static void addSelection(IEditorPart editor, JsonObject context) {
		ITextEditor textEditor = TextEditors.of(editor);
		if (textEditor == null) {
			return;
		}
		ISelectionProvider provider = textEditor.getSelectionProvider();
		if (provider == null || !(provider.getSelection() instanceof ITextSelection selection)) {
			return;
		}
		context.put("cursorLine", selection.getStartLine() + 1);
		context.put("cursorOffset", selection.getOffset());
		context.put("selectionLength", selection.getLength());
		String text = selection.getText();
		if (text == null) {
			return;
		}
		boolean truncated = text.length() > MAX_SELECTED_TEXT;
		context.put("selectedText", truncated ? text.substring(0, MAX_SELECTED_TEXT) : text);
		context.put("selectedTextTruncated", truncated);
	}

	private static JsonObject noEditor() {
		return new JsonObject().put("hasActiveEditor", false);
	}
}
