package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.part.MultiPageEditorPart;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.ui.internal.Reconcilers;
import com.vogella.eclipse.mcp.ui.internal.Reconcilers.Verdict;

/**
 * The parts of the reconciler probe that need no real source viewer.
 */
class ReconcilersTest {

	static class NotATextEditor {
	}

	static class EditorWithoutViewer {
		Object getSourceViewer() {
			return null;
		}
	}

	static class EditorWithForeignViewer {
		Object getSourceViewer() {
			return new Object();
		}
	}

	@Test
	void anEditorWithoutASourceViewerIsNotACandidate() {
		assertEquals(Verdict.NONE, Reconcilers.verdict(new NotATextEditor()));
		assertEquals(Verdict.NONE, Reconcilers.verdict(new EditorWithoutViewer()));
	}

	@Test
	void aViewerThatIsNotASourceViewerIsNotACandidate() {
		assertEquals(Verdict.NONE, Reconcilers.verdict(new EditorWithForeignViewer()));
	}

	@Test
	void everyPageOfAMultiPageEditorIsAsked() throws ReflectiveOperationException {
		Pages inner = new Pages();
		Pages source = new Pages();
		// a form page that is no editor answers null
		Pages editor = new Pages(null, source, new Pages(inner));

		List<Object> asked = Reconcilers.withPages(editor);

		assertEquals(4, asked.size());
		assertEquals(List.of(editor, source), asked.subList(0, 2));
		assertEquals(inner, asked.get(3));
	}

	private static final class Pages extends MultiPageEditorPart {

		private final IEditorPart[] pages;

		Pages(IEditorPart... pages) {
			this.pages = pages;
		}

		@Override
		protected int getPageCount() {
			return pages.length;
		}

		@Override
		protected IEditorPart getEditor(int pageIndex) {
			return pages[pageIndex];
		}

		@Override
		protected void createPages() {
			// no widgets needed
		}

		@Override
		public void doSave(IProgressMonitor monitor) {
			// not used
		}

		@Override
		public void doSaveAs() {
			// not used
		}

		@Override
		public boolean isSaveAsAllowed() {
			return false;
		}
	}
}
