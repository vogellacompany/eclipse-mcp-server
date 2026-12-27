package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.eclipse.swt.SWTError;
import org.eclipse.swt.SWTException;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.ui.internal.EarlyDisplay;

/** Finding the Display of a dialog that is shown before the workbench. */
class EarlyDisplayTest {

	@Test
	void withoutADisplayNoneIsFoundOrCreated() {
		assertNull(EarlyDisplay.find());
		assertNull(Display.getCurrent());
	}

	@Test
	void onlyADisplayWithAVisibleShellCounts() {
		Display display = null;
		try {
			display = new Display();
		} catch (SWTError | SWTException | LinkageError e) {
			assumeTrue(false, "no display: " + e.getMessage());
		}
		try {
			assertNull(EarlyDisplay.find());
			Shell login = new Shell(display);
			login.open();
			assertSame(display, EarlyDisplay.find());
			display.setData("org.eclipse.ui.workbench.splashShell", login);
			assertNull(EarlyDisplay.find(), "a splash screen is no dialog");
		} finally {
			display.dispose();
		}
	}
}
