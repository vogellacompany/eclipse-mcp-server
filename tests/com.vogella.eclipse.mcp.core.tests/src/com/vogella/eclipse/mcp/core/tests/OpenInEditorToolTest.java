package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.ide.internal.OpenInEditorTool;

class OpenInEditorToolTest {

	@Test
	void offersAnEditorIdToOverrideTheDefault() {
		assertTrue(new OpenInEditorTool().getInputSchema().contains("\"editorId\""));
	}
}
