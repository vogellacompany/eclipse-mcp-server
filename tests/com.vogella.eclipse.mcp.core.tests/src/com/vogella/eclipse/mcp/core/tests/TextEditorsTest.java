package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;

import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.part.MultiPageEditorPart;
import org.eclipse.ui.texteditor.ITextEditor;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.ui.internal.TextEditors;

class TextEditorsTest {

	private static final class Pages extends MultiPageEditorPart {

		private final Object selected;

		Pages(Object selected) {
			this.selected = selected;
		}

		@Override
		protected void createPages() {
			// no widgets needed
		}

		@Override
		public Object getSelectedPage() {
			return selected;
		}

		@Override
		public void doSave(org.eclipse.core.runtime.IProgressMonitor monitor) {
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

		@Override
		public String getTitle() {
			return "MANIFEST.MF"; //$NON-NLS-1$
		}
	}

	private static ITextEditor textEditor() {
		return (ITextEditor) Proxy.newProxyInstance(TextEditorsTest.class.getClassLoader(),
				new Class<?>[] { ITextEditor.class }, (proxy, method, args) -> null);
	}

	@Test
	void aMultiPageEditorYieldsItsSelectedTextPage() {
		ITextEditor source = textEditor();
		assertSame(source, TextEditors.of(new Pages(source)));
	}

	@Test
	void aMultiPageEditorOnAFormPageYieldsNoneAndSaysWhatToDo() {
		IEditorPart editor = new Pages(new Object());
		assertNull(TextEditors.of(editor));
		assertTrue(TextEditors.refusal(editor).contains("eclipse_select_tab"));
	}

	@Test
	void aMultiPageEditorWithoutAPageIsToldApartFromOneOnAFormPage() {
		IEditorPart editor = new Pages(null);
		assertNull(TextEditors.of(editor));
		assertTrue(TextEditors.refusal(editor).contains("no page"));
	}
}
