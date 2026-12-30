package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.List;
import java.util.Map;

import org.eclipse.swt.SWT;
import org.eclipse.swt.SWTError;
import org.eclipse.swt.SWTException;
import org.eclipse.swt.accessibility.ACC;
import org.eclipse.swt.accessibility.Accessible;
import org.eclipse.swt.accessibility.AccessibleAdapter;
import org.eclipse.swt.accessibility.AccessibleControlAdapter;
import org.eclipse.swt.accessibility.AccessibleControlEvent;
import org.eclipse.swt.accessibility.AccessibleEvent;
import org.eclipse.swt.widgets.Canvas;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.json.Json;
import com.vogella.eclipse.mcp.ui.internal.OpenMenusTool;

/**
 * Reading an open menu from what it tells a screen reader, on a canvas that describes itself as one.
 */
class OpenMenusToolTest {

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

	@Test
	void withoutAnOpenMenuTheAnswerSaysNativeOnesCannotBeRead() {
		Map<String, Object> answer = read(new Shell(display));
		assertEquals(List.of(), answer.get("menus"));
		assertNotNull(answer.get("note"));
		assertNotNull(answer.get("menuBarNote"));
	}

	@Test
	@SuppressWarnings("unchecked")
	void theEntriesOfADrawnMenuAreRead() {
		Shell popup = new Shell(display, SWT.NO_TRIM | SWT.ON_TOP);
		describeAsMenu(new Canvas(popup, SWT.NONE).getAccessible(), ACC.ROLE_MENU);
		popup.open();

		List<Object> menus = (List<Object>) read(null).get("menus");
		assertEquals(1, menus.size());
		List<Map<String, Object>> items = (List<Map<String, Object>>) ((Map<String, Object>) menus.get(0)).get("items");
		assertEquals("Merge", items.get(0).get("label"));
		assertEquals(Boolean.TRUE, items.get(0).get("enabled"));
		assertEquals(Boolean.TRUE, items.get(0).get("selected"));
		assertEquals(Boolean.TRUE, items.get(0).get("hasSubmenu"));
		assertNotNull(items.get(0).get("boundsInDisplay"));
		assertEquals(Boolean.TRUE, items.get(1).get("separator"));
		assertEquals(Boolean.FALSE, items.get(2).get("enabled"));
		assertNull(items.get(2).get("boundsInDisplay"), "scrolled out of view");
		assertTrue(popup.isVisible());
	}

	@Test
	@SuppressWarnings("unchecked")
	void aMenuBarTheShellDoesNotListIsRead() {
		assumeTrue(!"cocoa".equals(SWT.getPlatform()), "SWT on Cocoa does not record the children of an accessible");
		Shell shell = new Shell(display);
		describeAsMenu(new Accessible(shell.getAccessible()), ACC.ROLE_MENUBAR);

		Map<String, Object> bar = (Map<String, Object>) read(shell).get("menuBar");
		assertNotNull(bar);
		List<Map<String, Object>> items = (List<Map<String, Object>>) bar.get("items");
		assertEquals("Merge", items.get(0).get("label"));
		assertNotNull(items.get(0).get("boundsInDisplay"));
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> read(Shell barOwner) {
		return (Map<String, Object>) Json.parse(OpenMenusTool.read(display, barOwner, 100).toString());
	}

	/** Three entries: a selected submenu, a separator and a disabled entry out of view. */
	private static void describeAsMenu(Accessible menu, int role) {
		menu.addAccessibleListener(new AccessibleAdapter() {
			@Override
			public void getName(AccessibleEvent e) {
				e.result = e.childID == 0 ? "Merge" : e.childID == 2 ? "Rebase" : null;
			}
		});
		menu.addAccessibleControlListener(new AccessibleControlAdapter() {
			@Override
			public void getRole(AccessibleControlEvent e) {
				e.detail = e.childID == ACC.CHILDID_SELF ? role
						: e.childID == 1 ? ACC.ROLE_SEPARATOR : ACC.ROLE_MENUITEM;
			}

			@Override
			public void getChildren(AccessibleControlEvent e) {
				e.children = new Object[] { Integer.valueOf(0), Integer.valueOf(1), Integer.valueOf(2) };
			}

			@Override
			public void getState(AccessibleControlEvent e) {
				e.detail = e.childID == 0 ? ACC.STATE_SELECTED | ACC.STATE_COLLAPSED : ACC.STATE_DISABLED;
			}

			@Override
			public void getLocation(AccessibleControlEvent e) {
				if (e.childID != 2) {
					e.width = 100;
					e.height = 20;
				}
			}
		});
	}
}
