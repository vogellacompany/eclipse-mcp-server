package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.List;
import java.util.Map;

import org.eclipse.swt.SWT;
import org.eclipse.swt.SWTError;
import org.eclipse.swt.SWTException;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.json.Json;
import com.vogella.eclipse.mcp.ui.internal.DismissDialogTool;

/** The buttons {@code eclipse_dismiss_dialog} lists and presses, on real widgets. */
class DismissDialogButtonsTest {

	private Display display;
	private Shell shell;
	private Button accept;
	private Button decline;

	@BeforeEach
	void open() {
		try {
			display = new Display();
		} catch (SWTError | SWTException | LinkageError e) {
			assumeTrue(false, "no display: " + e.getMessage());
		}
		// a wizard whose first page is hidden behind the licence page
		shell = new Shell(display, SWT.DIALOG_TRIM | SWT.APPLICATION_MODAL);
		shell.setText("Wizard");
		shell.setLayout(new FillLayout());
		Composite hiddenPage = new Composite(shell, SWT.NONE);
		hiddenPage.setLayout(new FillLayout());
		new Button(hiddenPage, SWT.PUSH).setText("Go");
		hiddenPage.setVisible(false);
		Composite licences = new Composite(shell, SWT.NONE);
		licences.setLayout(new FillLayout());
		accept = new Button(licences, SWT.RADIO);
		accept.setText("I &accept");
		decline = new Button(licences, SWT.RADIO);
		decline.setText("I do not accept");
		decline.setSelection(true);
		new Button(licences, SWT.CHECK).setText("Remember");
		new Button(licences, SWT.TOGGLE).setText("Details");
		new Button(licences, SWT.PUSH).setText("Finish");
		shell.open();
	}

	@AfterEach
	void close() {
		if (display != null) {
			display.dispose();
		}
	}

	@Test
	void buttonsReportTheirStyleAndHiddenPagesAreLeftOut() {
		String answer = DismissDialogTool.dismiss(display, null, "Wizard", null, true).toString();
		@SuppressWarnings("unchecked")
		List<Object> buttons = (List<Object>) ((Map<String, Object>) Json.parse(answer)).get("buttons");
		assertEquals(5, buttons.size(), answer);
		assertFalse(answer.contains("\"Go\""), answer);
		assertTrue(answer.contains("\"kind\":\"radio\""), answer);
		assertTrue(answer.contains("\"kind\":\"checkbox\""), answer);
		assertTrue(answer.contains("\"kind\":\"toggle\""), answer);
		assertTrue(answer.contains("\"kind\":\"push\""), answer);
	}

	@Test
	void aRadioWithoutAGroupTogglesLikeACheckbox() {
		Composite free = new Composite(shell, SWT.NO_RADIO_GROUP);
		Button loose = new Button(free, SWT.RADIO);
		loose.setText("Loose");
		loose.setSelection(true);
		DismissDialogTool.dismiss(display, null, "Wizard", "Loose", false);
		assertFalse(loose.getSelection());
	}

	@Test
	void pressingARadioSelectsItAndClearsItsGroup() {
		DismissDialogTool.dismiss(display, null, "Wizard", "I accept", false);
		assertTrue(accept.getSelection());
		assertFalse(decline.getSelection());
	}
}
