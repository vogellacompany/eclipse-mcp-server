package com.vogella.eclipse.mcp.ide.internal;

import java.util.Map;

import org.eclipse.core.filesystem.EFS;
import org.eclipse.core.filesystem.IFileStore;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.OperationCanceledException;
import org.eclipse.core.runtime.Path;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.BadLocationException;
import org.eclipse.ui.IEditorDescriptor;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PartInitException;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.ide.FileStoreEditorInput;
import org.eclipse.ui.ide.IDE;
import org.eclipse.ui.part.FileEditorInput;
import org.eclipse.ui.texteditor.ITextEditor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.json.JsonObject;
import com.vogella.eclipse.mcp.ui.internal.TextEditors;
import com.vogella.eclipse.mcp.ui.internal.UiThread;
import com.vogella.eclipse.mcp.ui.internal.Workbenches;

/**
 * Opens a file in the IDE and puts the cursor on a line.
 */
public final class OpenInEditorTool implements IMcpTool {

	private static final long UI_TIMEOUT_SECONDS = 10;

	@Override
	public String getName() {
		return "eclipse_open"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Opens a file in an editor, optionally at a line, to show it to the person at the IDE. CHANGES WHAT THE IDE SHOWS but writes nothing. With useSystemEditor true it LAUNCHES AN EXTERNAL PROGRAM where that is the default editor."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "required": ["path"],
				  "properties": {
				    "path": {"type":"string","description":"Workspace path, or an absolute disk path for a file outside the workspace."},
				    "line": {"type":"integer","minimum":1,"description":"1 based."},
				    "activate": {"type":"boolean","default":true},
				    "useSystemEditor": {"type":"boolean","default":false,"description":"Launch an external default editor instead of using the Generic Editor."},
				    "editorId": {"type":"string","description":"Editor to open it with instead of the default, for example org.eclipse.ui.DefaultTextEditor for a text view of a file a form editor owns. An editor that launches an external program needs useSystemEditor."}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String path = args.getString("path"); //$NON-NLS-1$
		if (path == null) {
			return ToolErrors.missingArgument("path"); //$NON-NLS-1$
		}
		if (!PlatformUI.isWorkbenchRunning()) {
			return McpToolResult.error(Workbenches.noIde());
		}
		// getFile throws for a path without a project and a name
		IFile file = new Path(path).segmentCount() < 2 ? null
				: ResourcesPlugin.getWorkspace().getRoot().getFile(new Path(path));
		IFileStore external = null;
		if (file == null || !file.exists()) {
			// a workspace path and an absolute path on disk look the same, so the
			// workspace answers first and the disk only for what it does not have
			java.nio.file.Path disk = diskPathAt(path);
			IFile inWorkspace = disk == null ? null : workspaceFileAt(disk);
			if (inWorkspace != null) {
				file = inWorkspace;
			} else if (disk != null && java.nio.file.Files.isRegularFile(disk)) {
				external = EFS.getLocalFileSystem().getStore(IPath.fromOSString(path));
			} else if (disk == null) {
				return McpToolResult.error(
						"No file at the workspace path '%s', and it is not a valid file system path either.".formatted(path)); //$NON-NLS-1$
			} else {
				return McpToolResult.error(
						"No file at the workspace path '%s', and no file at that path on disk either.".formatted(path)); //$NON-NLS-1$
			}
		}
		int line = args.getInt("line", -1, -1, Integer.MAX_VALUE); //$NON-NLS-1$
		boolean activate = args.getBoolean("activate", true); //$NON-NLS-1$

		boolean useSystemEditor = args.getBoolean("useSystemEditor", false); //$NON-NLS-1$
		String requestedEditor = args.getString("editorId"); //$NON-NLS-1$

		IFile workspaceFile = file;
		IFileStore store = external;
		return UiThread.call(UI_TIMEOUT_SECONDS,
				() -> open(workspaceFile, store, line, activate, useSystemEditor, requestedEditor));
	}

	/** The path parsed for the disk, or null when the text is not a syntactically valid path. */
	private static java.nio.file.Path diskPathAt(String path) {
		try {
			return java.nio.file.Path.of(path);
		} catch (RuntimeException e) {
			return null;
		}
	}

	/** The workspace file at an absolute disk path, when a project contains it. */
	private static IFile workspaceFileAt(java.nio.file.Path disk) {
		if (!disk.isAbsolute()) {
			return null;
		}
		for (IFile candidate : ResourcesPlugin.getWorkspace().getRoot().findFilesForLocationURI(disk.toUri())) {
			if (candidate.exists()) {
				return candidate;
			}
		}
		return null;
	}

	/** Opens the workspace file, or the file outside the workspace when {@code store} is set. */
	private static JsonObject open(IFile file, IFileStore store, int line, boolean activate, boolean useSystemEditor,
			String requestedEditor) {
		IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
		IWorkbenchPage page = window == null ? null : window.getActivePage();
		if (page == null) {
			return new JsonObject().put("opened", false) //$NON-NLS-1$
					.put("reason", "The workbench has no active page."); //$NON-NLS-1$ //$NON-NLS-2$
		}
		IEditorDescriptor requested = requestedEditor == null ? null
				: PlatformUI.getWorkbench().getEditorRegistry().findEditor(requestedEditor);
		if (requestedEditor != null && requested == null) {
			return new JsonObject().put("opened", false) //$NON-NLS-1$
					.put("reason", "No editor has the id '%s'.".formatted(requestedEditor)); //$NON-NLS-1$ //$NON-NLS-2$
		}
		if (requested != null && requested.isOpenExternal() && !useSystemEditor) {
			return new JsonObject().put("opened", false) //$NON-NLS-1$
					.put("reason", "The editor '%s' launches an external program; pass useSystemEditor to allow that." //$NON-NLS-1$ //$NON-NLS-2$
							.formatted(requestedEditor));
		}
		try {
			// never interactive, since the unassociated file strategy may otherwise ask in a dialog
			IEditorDescriptor descriptor = store == null ? IDE.getEditorDescriptor(file, true, false)
					: IDE.getEditorDescriptorForFileStore(store, false);
			boolean external = descriptor.isOpenExternal();
			String editorId = requestedEditor != null ? requestedEditor
					: external && !useSystemEditor ? textEditorId() : descriptor.getId();
			IEditorPart editor;
			if (requested != null) {
				// an editor already open on the file is reused only when it is this one
				editor = page.openEditor(
						store == null ? new FileEditorInput(file) : new FileStoreEditorInput(store), editorId,
						activate, IWorkbenchPage.MATCH_INPUT | IWorkbenchPage.MATCH_ID);
			} else {
				editor = store == null ? IDE.openEditor(page, file, editorId, activate)
						: page.openEditor(new FileStoreEditorInput(store), editorId, activate);
			}
			JsonObject result = new JsonObject().put("opened", true) //$NON-NLS-1$
					.put("path", store == null ? file.getFullPath().toString() : store.toString()) //$NON-NLS-1$
					.put("external", store != null) //$NON-NLS-1$
					.put("editorId", editorId); //$NON-NLS-1$
			if (editor == null) {
				// the system editor leaves no part in the workbench
				return result.put("editor", null) //$NON-NLS-1$
						.put("launchedExternally", true) //$NON-NLS-1$
						.put("note", "Handed to the external program '%s', so no editor opened in Eclipse." //$NON-NLS-1$ //$NON-NLS-2$
								.formatted(label(requested != null ? requested : descriptor)));
			}
			result.put("editor", editor.getTitle()).put("editorId", editor.getSite().getId()); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			if (requestedEditor == null && external && !useSystemEditor) {
				result.put("note", "The default editor for this name is the external program '%s', so the file was opened in a text editor of Eclipse instead; pass useSystemEditor to launch the program." //$NON-NLS-1$ //$NON-NLS-2$
						.formatted(label(descriptor)));
			}
			result.put("revealedLine", line > 0 ? Integer.valueOf(reveal(editor, line)) : null); //$NON-NLS-1$
			return result;
		} catch (PartInitException | OperationCanceledException e) {
			return new JsonObject().put("opened", false) //$NON-NLS-1$
					.put("reason", e.getMessage()); //$NON-NLS-1$
		}
	}

	private static String label(IEditorDescriptor descriptor) {
		return descriptor.getLabel().replace("&", ""); //$NON-NLS-1$ //$NON-NLS-2$
	}

	/** The Generic Editor, or the plain text editor where it is not installed. */
	private static String textEditorId() {
		String generic = "org.eclipse.ui.genericeditor.GenericEditor"; //$NON-NLS-1$
		return PlatformUI.getWorkbench().getEditorRegistry().findEditor(generic) != null ? generic
				: "org.eclipse.ui.DefaultTextEditor"; //$NON-NLS-1$
	}

	/** Returns the line actually revealed, which is clamped to the end of the file. */
	private static int reveal(IEditorPart editor, int line) {
		ITextEditor textEditor = TextEditors.of(editor);
		if (textEditor == null) {
			return -1;
		}
		IDocument document = textEditor.getDocumentProvider().getDocument(textEditor.getEditorInput());
		if (document == null) {
			return -1;
		}
		int zeroBased = Math.min(line - 1, document.getNumberOfLines() - 1);
		try {
			textEditor.selectAndReveal(document.getLineOffset(zeroBased), 0);
			return zeroBased + 1;
		} catch (BadLocationException e) {
			return -1;
		}
	}
}
