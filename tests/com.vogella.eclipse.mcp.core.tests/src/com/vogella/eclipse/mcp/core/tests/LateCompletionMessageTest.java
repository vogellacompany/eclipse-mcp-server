package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.json.Json;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;
import com.vogella.eclipse.mcp.ui.internal.CommandTools;
import com.vogella.eclipse.mcp.ui.internal.DialogWatch;

class LateCompletionMessageTest {

	@Test
	void aCommandThatAnsweredDialogOpenIsNotReportedAsALostResult() {
		String message = CommandTools.Run.lateCompletionMessage("org.eclipse.ui.newWizard", "New Feature", "{}", null);
		assertTrue(message.contains("ended after the call had answered dialogOpen for 'New Feature'"), message);
		assertTrue(message.contains("its answer was: {}"), message);
		assertFalse(message.contains("never saw"), message);
	}

	@Test
	void aFailureAfterDialogOpenNamesTheDialogAndTheError() {
		String message = CommandTools.Run.lateCompletionMessage("org.eclipse.ui.newWizard", "New Feature", null,
				new IllegalStateException("broken"));
		assertTrue(message.contains("answered dialogOpen for 'New Feature'. it failed with: java.lang.IllegalStateException: broken"),
				message);
		assertFalse(message.contains("never saw"), message);
	}

	@Test
	void aNullAnswerAfterDialogOpenSaysNoResult() {
		String message = CommandTools.Run.lateCompletionMessage("org.eclipse.ui.newWizard", "New Feature", null, null);
		assertTrue(message.endsWith("no result"), message);
	}

	@Test
	void aTimedOutCommandStillSaysTheCallerNeverSawTheResult() {
		String message = CommandTools.Run.lateCompletionMessage("org.eclipse.ui.newWizard", null, null, null);
		assertTrue(message.contains("the caller never saw this result"), message);
	}

	@Test
	void aLateDialogIsAddedToTheCommandsAnswer() {
		JsonObject answer = new JsonObject().put("executed", Boolean.TRUE).put("outcome", "success")
				.put("parameters", new JsonArray().add(new JsonObject().put("id", "p"))).put("note", "Kept.");
		CommandTools.Run.withLateDialog(answer, new DialogWatch.Seen("key", "Organize Imports", false));
		@SuppressWarnings("unchecked")
		Map<String, Object> parsed = (Map<String, Object>) Json.parse(answer.toString());
		assertEquals(Boolean.TRUE, parsed.get("executed"));
		assertEquals("success", parsed.get("outcome"));
		assertEquals(Boolean.TRUE, parsed.get("dialogOpen"));
		assertEquals("Organize Imports", parsed.get("dialog"));
		assertTrue(String.valueOf(parsed.get("note")).startsWith("Kept. The dialog 'Organize Imports'"), answer.toString());
		assertEquals(List.of(Map.of("id", "p")), parsed.get("parameters"));
	}
}
