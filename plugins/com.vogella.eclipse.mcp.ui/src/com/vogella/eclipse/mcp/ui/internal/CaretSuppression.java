package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;

/**
 * Hides the carets of styled texts for a capture and shows them again.
 */
final class CaretSuppression {

	private CaretSuppression() {
	}

	/** A StyledText and the caret taken off it, so it can be put back. */
	record SuppressedCaret(org.eclipse.swt.custom.StyledText text, org.eclipse.swt.widgets.Caret caret) {
	}

	/**
	 * Takes the caret off every StyledText under {@code root}.
	 * <p>
	 * {@code setCaret(null)} rather than {@code Caret.setVisible(false)}: StyledText
	 * manages caret visibility from setCaretLocations as the offset changes, so a
	 * hidden caret comes back the moment anything moves it, while a null caret
	 * clears the Canvas caret and StyledText's own carets array together and stays
	 * gone until it is put back.
	 */
	static List<SuppressedCaret> suppressCarets(Control root) {
		if (root == null) {
			return List.of();
		}
		List<SuppressedCaret> taken = new ArrayList<>();
		collectCarets(root, taken);
		return taken;
	}

	static void collectCarets(Control control, List<SuppressedCaret> into) {
		if (control instanceof org.eclipse.swt.custom.StyledText text && !text.isDisposed()) {
			org.eclipse.swt.widgets.Caret caret = text.getCaret();
			if (caret != null) {
				into.add(new SuppressedCaret(text, caret));
				text.setCaret(null);
			}
		}
		if (control instanceof Composite composite && !composite.isDisposed()) {
			for (Control child : composite.getChildren()) {
				collectCarets(child, into);
			}
		}
	}

	/** Puts every caret back, whatever the capture did. */
	static void restoreCarets(List<SuppressedCaret> taken) {
		for (SuppressedCaret entry : taken) {
			try {
				if (!entry.text().isDisposed() && !entry.caret().isDisposed()) {
					entry.text().setCaret(entry.caret());
				}
			} catch (RuntimeException e) {
				// an editor closed mid capture is not a reason to fail the answer,
				// and a disposed StyledText has no caret to lose
			}
		}
	}
}
