package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.eclipse.jface.action.Action;
import org.eclipse.jface.action.IAction;
import org.eclipse.jface.action.IMenuCreator;
import org.eclipse.jface.action.ToolBarManager;
import org.eclipse.swt.SWT;
import org.eclipse.swt.SWTError;
import org.eclipse.swt.SWTException;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Menu;
import org.eclipse.swt.widgets.MenuItem;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.ToolBar;
import org.eclipse.swt.widgets.ToolItem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.ui.internal.DropDownMenu;
import com.vogella.eclipse.mcp.ui.internal.WidgetLocator;
import com.vogella.eclipse.mcp.ui.internal.WidgetLocator.Target;

/**
 * Reaching the menu of a tool item without opening it.
 */
class DropDownMenuTest {

	private Display display;
	private Shell shell;

	@BeforeEach
	void open() {
		try {
			display = new Display();
		} catch (SWTError | SWTException | LinkageError e) {
			assumeTrue(false, "no display: " + e.getMessage());
			return;
		}
		shell = new Shell(display);
	}

	@AfterEach
	void close() {
		if (display != null) {
			display.dispose();
		}
	}

	@Test
	void anActionAnswersTheMenuOfItsCreator() {
		ToolBarManager manager = new ToolBarManager(SWT.FLAT);
		manager.add(new DropDownAction());
		ToolBar bar = manager.createControl(shell);

		Menu menu = DropDownMenu.of(bar.getItem(0));

		assertEquals("Filters...", menu.getItem(0).getText());
	}

	@Test
	void anItemWithAListenerOfItsOwnHasNoMenuToAnswer() {
		ToolItem item = new ToolItem(new ToolBar(shell, SWT.FLAT), SWT.DROP_DOWN);
		item.addListener(SWT.Selection, event -> new Menu(item.getParent()).setVisible(true));

		assertNull(DropDownMenu.of(item));
	}

	@Test
	void theCreatorIsDisposedWithItsItem() {
		ToolBarManager manager = new ToolBarManager(SWT.FLAT);
		manager.add(new DropDownAction());
		ToolBar bar = manager.createControl(shell);
		Menu menu = DropDownMenu.of(bar.getItem(0));

		bar.dispose();

		assertTrue(menu.isDisposed());
	}

	@Test
	void onlyToolItemsAreLocated() {
		ToolItem item = new ToolItem(new ToolBar(shell, SWT.FLAT), SWT.DROP_DOWN);
		item.setToolTipText("Display Selected Console");
		new org.eclipse.swt.widgets.Button(shell, SWT.PUSH).setText("Display Selected Console");
		shell.open();

		assertSame(item, WidgetLocator.locate(shell, null, "display selected console", Target.TOOL_ITEM).widget());
	}

	private static final class DropDownAction extends Action implements IMenuCreator {

		private Menu menu;

		DropDownAction() {
			super("Layout", IAction.AS_DROP_DOWN_MENU);
			setMenuCreator(this);
		}

		@Override
		public Menu getMenu(Control parent) {
			menu = new Menu(parent);
			new MenuItem(menu, SWT.PUSH).setText("Filters...");
			return menu;
		}

		@Override
		public Menu getMenu(Menu parent) {
			return null;
		}

		@Override
		public void dispose() {
			if (menu != null) {
				menu.dispose();
			}
		}
	}
}
