package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.List;
import java.util.Map;

import org.eclipse.swt.SWT;
import org.eclipse.swt.SWTError;
import org.eclipse.swt.SWTException;
import org.eclipse.swt.custom.CTabFolder;
import org.eclipse.swt.custom.CTabItem;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.ToolBar;
import org.eclipse.swt.widgets.ToolItem;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.json.Json;
import com.vogella.eclipse.mcp.core.json.JsonObject;
import com.vogella.eclipse.mcp.ui.internal.WidgetLocator;
import com.vogella.eclipse.mcp.ui.internal.WidgetLocator.Located;
import com.vogella.eclipse.mcp.ui.internal.WidgetLocator.Target;

/**
 * Locating widgets by text for eclipse_press_widget, eclipse_expand_row and eclipse_select_tab, on a real shell.
 */
class WidgetLocatorTest {

	// a private Display, disposed again, so no other test sees this thread as the UI thread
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
	void aTreeRowIsFoundByLabelPathThroughALazyNode() {
		Tree tree = new Tree(shell, SWT.SINGLE);
		TreeItem connections = new TreeItem(tree, SWT.NONE);
		connections.setText("Connections");
		new TreeItem(connections, SWT.NONE);
		tree.addListener(SWT.Expand, e -> {
			TreeItem child = ((TreeItem) e.item).getItem(0);
			child.setText("db/main");
		});
		shell.open();

		Located found = WidgetLocator.locate(shell, null, "connections/db\\/main", Target.TREE_ROW);

		assertSame(connections.getItem(0), found.widget(), found.reason());
		assertEquals("0/r0/r0", found.path());
		assertEquals(List.of("0/r0"), found.expanded());
		assertTrue(connections.getExpanded());
	}

	@Test
	void anExactMatchWinsAndSeveralMatchesAreRefusedWithCandidates() {
		Button apply = new Button(shell, SWT.PUSH);
		apply.setText("&Apply");
		new Button(shell, SWT.PUSH).setText("Apply and Close");
		shell.open();

		assertSame(apply, WidgetLocator.locate(shell, null, "apply", Target.PRESSABLE).widget());

		Located ambiguous = WidgetLocator.locate(shell, null, "appl", Target.PRESSABLE);

		assertNull(ambiguous.widget());
		Map<?, ?> answer = (Map<?, ?>) Json.parse(ambiguous.describe(new JsonObject()).toString());
		List<?> candidates = (List<?>) answer.get("candidates");
		assertEquals(2, candidates.size());
		assertEquals("1", ((Map<?, ?>) candidates.get(1)).get("path"));
	}

	@Test
	void anAmbiguousNodeOnTheWayIsNotExpanded() {
		Tree tree = new Tree(shell, SWT.SINGLE);
		for (int i = 0; i < 2; i++) {
			TreeItem node = new TreeItem(tree, SWT.NONE);
			node.setText("node");
			new TreeItem(node, SWT.NONE).setText("leaf");
		}
		shell.open();

		Located found = WidgetLocator.locate(shell, null, "node/leaf", Target.TREE_ROW);

		assertNull(found.widget());
		assertEquals(2, found.total());
		assertTrue(found.expanded().isEmpty());

		assertSame(tree.getItem(1).getItem(0), WidgetLocator.locate(shell, "0/r1", "leaf", Target.TREE_ROW).widget());
	}

	@Test
	void aToolItemIsFoundByTooltipAndATabByTextBelowAPath() {
		ToolBar bar = new ToolBar(shell, SWT.FLAT);
		ToolItem refresh = new ToolItem(bar, SWT.PUSH);
		refresh.setToolTipText("Refresh (F5)");
		CTabFolder folder = new CTabFolder(shell, SWT.NONE);
		CTabItem source = new CTabItem(folder, SWT.NONE);
		source.setText("Source");
		shell.open();

		Located item = WidgetLocator.locate(shell, null, "refresh", Target.PRESSABLE);
		Located tab = WidgetLocator.locate(shell, "1", "source", Target.TAB);

		assertSame(refresh, item.widget(), item.reason());
		assertEquals("0/i0", item.path());
		assertSame(source, tab.widget(), tab.reason());
		assertEquals("1/i0", tab.path());
		assertNull(WidgetLocator.locate(shell, "0", "source", Target.TAB).widget());
	}
}
