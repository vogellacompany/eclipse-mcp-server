package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.List;

import org.eclipse.jface.dialogs.Dialog;
import org.eclipse.jface.viewers.ITreeContentProvider;
import org.eclipse.jface.viewers.LabelProvider;
import org.eclipse.jface.viewers.TreeViewer;
import org.eclipse.swt.SWTError;
import org.eclipse.swt.SWTException;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.LaunchDialogs;
import com.vogella.eclipse.mcp.ui.internal.DialogContents;

/** Reading a dialog's rows, on real widgets. */
class DialogContentsTest {

	// a private Display, disposed again, so no other test sees this thread as the UI thread
	private Display display;

	@BeforeEach
	void open() {
		try {
			display = new Display();
		} catch (SWTError | SWTException | LinkageError e) {
			assumeTrue(false, "no display: " + e.getMessage());
		}
	}

	@AfterEach
	void close() {
		if (display != null) {
			display.dispose();
		}
	}

	/** Two bundles with one problem each, shaped like PDE's validation dialog. */
	private static final class Problems extends Dialog {
		private TreeViewer viewer;

		Problems(Shell parent) {
			super(parent);
			setBlockOnOpen(false);
		}

		@Override
		protected Control createDialogArea(Composite parent) {
			Composite area = (Composite) super.createDialogArea(parent);
			viewer = new TreeViewer(area);
			viewer.setContentProvider(new ITreeContentProvider() {
				@Override
				public Object[] getElements(Object input) {
					return new Object[] { "a", "b" };
				}

				@Override
				public Object[] getChildren(Object element) {
					return hasChildren(element) ? new Object[] { element + " misses c" } : new Object[0];
				}

				@Override
				public Object getParent(Object element) {
					return null;
				}

				@Override
				public boolean hasChildren(Object element) {
					return element.toString().length() == 1;
				}
			});
			viewer.setLabelProvider(new LabelProvider());
			viewer.setInput(this);
			return area;
		}

		@Override
		protected void configureShell(Shell shell) {
			super.configureShell(shell);
			shell.setText("Problems");
		}
	}

	@Test
	void collapsedRowsAreReadAndCapped() {
		Problems dialog = new Problems(new Shell(display));
		dialog.open();
		LaunchDialogs.Dialog read = DialogContents.read(display, 10).get(0);
		assertEquals("Problems", read.title());
		assertEquals(List.of("a > a misses c", "b > b misses c"), read.details());
		LaunchDialogs.Dialog capped = DialogContents.read(display, 1).get(0);
		assertEquals(1, capped.details().size());
		assertEquals(2, capped.detailsTotal());
		dialog.close();
	}
}
