package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.ui.internal.SelectMenuItemTool;

class SelectMenuItemPathTest {

	@Test
	void aSlashSeparatesLabels() {
		assertArrayEquals(new String[] { "File", "New", "Project..." }, SelectMenuItemTool.segments("File/New/Project..."));
		assertArrayEquals(new String[0], SelectMenuItemTool.segments(" "));
	}

	@Test
	void slashesAtTheEndNameNoFurtherEntry() {
		assertArrayEquals(new String[] { "File", "New" }, SelectMenuItemTool.segments("File/New//"));
		assertArrayEquals(new String[0], SelectMenuItemTool.segments("/"));
	}

	@Test
	void anEscapedSlashBelongsToTheLabel() {
		String label = "Expand/Collapse (CTRL + Mouse)";
		assertEquals("Expand\\/Collapse (CTRL + Mouse)", SelectMenuItemTool.escaped(label));
		assertArrayEquals(new String[] { "View", label, "All" },
				SelectMenuItemTool.segments("View/" + SelectMenuItemTool.escaped(label) + "/All"));
	}

	@Test
	void aLabelEndingInABackslashStaysApartFromTheNext() {
		String path = SelectMenuItemTool.escaped("C:\\") + "/" + SelectMenuItemTool.escaped("a\\/b");
		assertArrayEquals(new String[] { "C:\\", "a\\/b" }, SelectMenuItemTool.segments(path));
	}

	@Test
	void anyOtherBackslashStaysAsItIs() {
		assertArrayEquals(new String[] { "a\\b", "c" }, SelectMenuItemTool.segments("a\\b/c"));
	}
}
