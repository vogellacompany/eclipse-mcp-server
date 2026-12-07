package com.vogella.eclipse.mcp.ui.internal;

import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.part.MultiPageEditorPart;
import org.eclipse.ui.part.MultiPageEditorSite;
import org.eclipse.ui.texteditor.ITextEditor;

/**
 * Finds the text editor behind an editor part, which a multi-page editor holds as its active page.
 * Reads widgets, so call it on the UI thread.
 */
public final class TextEditors {

	private TextEditors() {
	}

	/** The editor itself, or the active page of a multi-page editor, if it is a text editor; otherwise {@code null}. */
	public static ITextEditor of(IEditorPart editor) {
		if (editor instanceof ITextEditor text) {
			return text;
		}
		if (editor instanceof MultiPageEditorPart multi && multi.getSelectedPage() instanceof ITextEditor text) {
			return text;
		}
		return null;
	}

	/** The title of the part a client addresses: the outer editor for a page of a multi-page editor. */
	public static String title(ITextEditor editor) {
		if (editor.getEditorSite() instanceof MultiPageEditorSite site) {
			return site.getMultiPageEditor().getTitle();
		}
		return editor.getTitle();
	}

	/** Why {@link #of} found none: a multi-page editor shows no page yet, or a form page that needs its source page selected. */
	public static String refusal(IEditorPart editor) {
		if (editor instanceof MultiPageEditorPart multi) {
			if (multi.getSelectedPage() == null) {
				return "The editor '%s' shows no page yet, so it is not rendered. Show it first, for example with eclipse_open.".formatted(editor.getTitle()); //$NON-NLS-1$
			}
			return "The editor '%s' shows a page that is not a text editor. Select its source page first with eclipse_select_tab.".formatted(editor.getTitle()); //$NON-NLS-1$
		}
		return "The editor '%s' is not a text editor.".formatted(editor.getTitle()); //$NON-NLS-1$
	}
}
