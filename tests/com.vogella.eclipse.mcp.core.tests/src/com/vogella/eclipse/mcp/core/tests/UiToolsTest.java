package com.vogella.eclipse.mcp.core.tests;

import static com.vogella.eclipse.mcp.core.tests.TestFixture.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.eclipse.compare.ISharedDocumentAdapter;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.swt.SWT;
import org.eclipse.swt.SWTError;
import org.eclipse.swt.SWTException;
import org.eclipse.swt.custom.CCombo;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.events.FocusListener;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Listener;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;
import org.eclipse.ui.IFileEditorInput;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.ide.internal.CompareTool;
import com.vogella.eclipse.mcp.ui.internal.SetWidgetTextTool;
import com.vogella.eclipse.mcp.ui.internal.WidgetTools;
import com.vogella.eclipse.mcp.ui.internal.Shells;

/**
 * The UI tools, as far as they can be reached without a workbench.
 * <p>
 * This run is headless, so anything that touches the workbench can only be
 * checked for refusing cleanly. What is worth testing here is the argument
 * handling that happens before the UI thread is involved, because that is where
 * a caller learns it asked for something impossible.
 */
class UiToolsTest {

	private static final String COMPARE = "eclipse_open_compare";

	private static final String PROJECT = "mcp-ui-tools-test";

	private final TestFixture fixture = new TestFixture();

	@AfterEach
	void deleteTestProjects() throws Exception {
		fixture.dispose();
	}

	@Test
	void compareNeedsExactlyOneRightHandSide() throws Exception {
		IProject project = fixture.createProject(PROJECT);
		IFile file = write(project, "a.txt", "one");

		assertRefused(TestFixture.call(COMPARE, Map.of("left", file.getFullPath().toString())),
				"exactly one");
		assertRefused(TestFixture.call(COMPARE, Map.of("left", file.getFullPath().toString(), //
				"content", "other", "revision", "HEAD")), "exactly one");
	}

	@Test
	void compareReportsAPathThatIsNotThere() throws Exception {
		fixture.createProject(PROJECT);
		assertRefused(TestFixture.call(COMPARE, Map.of("left", "/" + PROJECT + "/missing.txt", "content", "x")),
				"No file at the workspace path");
	}

	@Test
	void compareReportsAMissingRightHandFile() throws Exception {
		IProject project = fixture.createProject(PROJECT);
		IFile file = write(project, "a.txt", "one");
		assertRefused(
				TestFixture.call(COMPARE,
						Map.of("left", file.getFullPath().toString(), "right", "/" + PROJECT + "/missing.txt")),
				"No file at the workspace path");
	}

	@Test
	void theFileSideSharesItsEditorDocument() throws Exception {
		IProject project = fixture.createProject(PROJECT);
		IFile file = write(project, "a.txt", "one");

		// the unified diff overlays the file's own editor and needs a document key
		// for the file; a plain ResourceNode has none and falls back silently
		ISharedDocumentAdapter adapter = new CompareTool.FileNode(file).getAdapter(ISharedDocumentAdapter.class);
		assertNotNull(adapter);
		assertTrue(adapter.getDocumentKey(new CompareTool.FileNode(file)) instanceof IFileEditorInput input
				&& file.equals(input.getFile()));
	}

	@Test
	void theViewToolsRefuseWithoutAWorkbench() throws Exception {
		assertRefused(TestFixture.call("eclipse_show_view", Map.of("view", "org.eclipse.ui.views.ProblemView")),
				"no running workbench");
		assertRefused(TestFixture.call("eclipse_hide_view", Map.of("view", "org.eclipse.ui.views.ProblemView")),
				"no running workbench");
	}

	@Test
	void theViewToolsNameTheirRequiredArgument() throws Exception {
		assertRefused(TestFixture.call("eclipse_show_view", Map.of()), "'view' is required");
		assertRefused(TestFixture.call("eclipse_hide_view", Map.of()), "'view' is required");
	}

	@Test
	void visibilityNeedsItsArgumentAndAWorkbench() throws Exception {
		assertRefused(TestFixture.call("eclipse_set_ide_visibility", Map.of()), "'visible' is required");
		assertRefused(TestFixture.call("eclipse_set_ide_visibility", Map.of("visible", Boolean.FALSE, "mode", "gone")),
				"Unknown mode");
		assertRefused(TestFixture.call("eclipse_set_ide_visibility", Map.of("visible", Boolean.FALSE)),
				"no running workbench");
	}

	@Test
	void closingEditorsRefusesToCloseEveryEditorByOmission() throws Exception {
		assertRefused(TestFixture.call("eclipse_close_editor", Map.of()), "refusing to close every editor");
	}

	@Test
	void applyingCssNeedsExactlyOneOfItsTwoArguments() throws Exception {
		assertRefused(TestFixture.call("eclipse_apply_css", Map.of()), "'css' or 'reset' is required");
		assertRefused(TestFixture.call("eclipse_apply_css", Map.of("css", "Label {color: #ff0000;}", "reset",
				Boolean.TRUE)), "not both");
	}

	@Test
	void applyingCssRefusesWithoutAWorkbench() throws Exception {
		assertRefused(TestFixture.call("eclipse_apply_css", Map.of("css", "Label {color: #ff0000;}")),
				"no running workbench");
		assertRefused(TestFixture.call("eclipse_apply_css", Map.of("reset", Boolean.TRUE)), "no running workbench");
	}

	@Test
	void thePerspectiveToolsRefuseWithoutAWorkbench() throws Exception {
		assertRefused(TestFixture.call("eclipse_list_perspectives", Map.of()), "no running workbench");
		assertRefused(TestFixture.call("eclipse_switch_perspective", Map.of("perspective", "Java")),
				"no running workbench");
		assertRefused(TestFixture.call("eclipse_reset_perspective", Map.of("confirm", Boolean.TRUE)),
				"no running workbench");
	}

	@Test
	void switchingAPerspectiveNamesItsRequiredArgument() throws Exception {
		assertRefused(TestFixture.call("eclipse_switch_perspective", Map.of()), "'perspective' is required");
	}

	@Test
	void resettingAPerspectiveNeedsToBeConfirmed() throws Exception {
		// it discards a layout the user may have spent time on and nothing can undo it
		assertRefused(TestFixture.call("eclipse_reset_perspective", Map.of()), "confirm");
	}

	@Test
	void movingAPartChecksItsArgumentsBeforeTheUiThread() throws Exception {
		assertRefused(TestFixture.call("eclipse_move_part", Map.of()), "'part' is required");
		assertRefused(TestFixture.call("eclipse_move_part", Map.of("part", "org.eclipse.ui.views.ProblemView")),
				"'target' is required");
		assertRefused(
				TestFixture.call("eclipse_move_part", Map.of("part", "org.eclipse.ui.views.ProblemView", //
						"target", "org.eclipse.ui.console.ConsoleView", "position", "sideways")),
				"Unknown position");
	}

	@Test
	void movingAPartRefusesWithoutAWorkbench() throws Exception {
		assertRefused(TestFixture.call("eclipse_move_part", Map.of("part", "org.eclipse.ui.views.ProblemView", //
				"target", "org.eclipse.ui.console.ConsoleView")), "no running workbench");
		// detaching is the one position that needs no target
		assertRefused(TestFixture.call("eclipse_move_part", Map.of("part", "org.eclipse.ui.views.ProblemView", //
				"position", "detached")), "no running workbench");
	}

	@Test
	void clickingChecksItsArgumentsBeforeTheUiThread() throws Exception {
		assertRefused(TestFixture.call("eclipse_click", Map.of("button", "fourth")), "Unknown button");
		assertRefused(TestFixture.call("eclipse_click", Map.of("displayX", Integer.valueOf(10))),
				"both 'displayX' and 'displayY'");
		assertRefused(TestFixture.call("eclipse_click", Map.of("displayX", Integer.valueOf(10), "displayY",
				Integer.valueOf(10), "path", "0/1")), "not both");
	}

	@Test
	void clickingRefusesWithoutAWorkbench() throws Exception {
		assertRefused(TestFixture.call("eclipse_click", Map.of("path", "0", "button", "right")),
				"no running workbench");
		// none is a known button, so it gets as far as the workbench
		assertRefused(TestFixture.call("eclipse_click", Map.of("path", "0", "button", "none")),
				"no running workbench");
	}

	@Test
	void settingWidgetTextChecksItsArgumentsBeforeTheUiThread() throws Exception {
		assertRefused(TestFixture.call("eclipse_set_widget_text", Map.of("text", "x")), "'path' is required");
		assertRefused(TestFixture.call("eclipse_set_widget_text", Map.of("path", "0")), "'text' is required");
		assertRefused(TestFixture.call("eclipse_set_widget_text", Map.of("path", "0", "text", "x", "mode", "append")),
				"Unknown mode");
		assertRefused(TestFixture.call("eclipse_set_widget_text", Map.of("path", "0", "text", "x", "item", "a")),
				"not both");
		assertRefused(TestFixture.call("eclipse_set_widget_text",
				Map.of("path", "0", "item", "a", "itemIndex", Integer.valueOf(1))), "not both");
	}

	@Test
	void settingWidgetTextRefusesWithoutAWorkbench() throws Exception {
		assertRefused(TestFixture.call("eclipse_set_widget_text", Map.of("path", "0/0/1", "text", "44")),
				"no running workbench");
	}

	@Test
	void aStyledTextTakesEmojiAndAPasswordIsNotReported() {
		Display display;
		try {
			display = new Display();
		} catch (SWTError | SWTException | LinkageError e) {
			assumeTrue(false, "no display: " + e.getMessage());
			return;
		}
		try {
			Shell shell = new Shell(display);
			StyledText styled = new StyledText(shell, SWT.MULTI);
			String emoji = "a" + Character.toString(0x1F600) + "b";
			SetWidgetTextTool.typeText(styled, emoji, true);
			assertEquals(emoji, styled.getText());

			Text password = new Text(shell, SWT.SINGLE | SWT.PASSWORD);
			password.setText("secret");
			assertEquals(null, WidgetTools.contentOf(password));
			CCombo combo = new CCombo(shell, SWT.NONE);
			combo.setText("entry");
			assertEquals("entry", WidgetTools.contentOf(combo));
		} finally {
			display.dispose();
		}
	}

	@Test
	void typedCharactersReachVerifyListenersWithTheirKey() throws Exception {
		Display display;
		try {
			display = new Display();
		} catch (SWTError | SWTException | LinkageError e) {
			assumeTrue(false, "no display: " + e.getMessage());
			return;
		}
		try {
			Shell shell = new Shell(display);
			Text text = new Text(shell, SWT.SINGLE);
			text.setText("0");
			// like Riena's numeric ridget: only a verify event that carries a digit or a delete key passes
			text.addVerifyListener(e -> e.doit = Character.isDigit(e.character) || e.character == '\b'
					|| e.keyCode == SWT.BS);
			SetWidgetTextTool.typeText(text, "42", true);
			assertEquals("42", text.getText());
			SetWidgetTextTool.typeText(text, "", true);
			assertEquals("", text.getText());
			List<Integer> characters = new ArrayList<>();
			text.addVerifyListener(e -> {
				characters.add(Integer.valueOf(e.character));
				e.doit = true;
			});
			SetWidgetTextTool.typeText(text, "\uD83D\uDE00", true);
			assertEquals("\uD83D\uDE00", text.getText());
			assertEquals(Integer.valueOf(0), characters.get(characters.size() - 1));

			Combo combo = new Combo(shell, SWT.DROP_DOWN);
			CCombo ccombo = new CCombo(shell, SWT.NONE);
			for (Control control : new Control[] { combo, ccombo }) {
				List<Integer> keys = new ArrayList<>();
				Listener recorder = e -> keys.add(Integer.valueOf(e.character));
				control.addListener(SWT.Verify, recorder);
				SetWidgetTextTool.typeText(control, "7", true);
				SetWidgetTextTool.typeText(control, "", true);
				assertEquals(List.of(Integer.valueOf('7'), Integer.valueOf('\b')), keys, control.getClass().getSimpleName());
			}
		} finally {
			display.dispose();
		}
	}

	@Test
	void leavingAWidgetReachesItsFocusListeners() throws Exception {
		Display display;
		try {
			display = new Display();
		} catch (SWTError | SWTException | LinkageError e) {
			assumeTrue(false, "no display: " + e.getMessage());
			return;
		}
		try {
			Text text = new Text(new Shell(display), SWT.SINGLE);
			List<String> seen = new ArrayList<>();
			text.addFocusListener(FocusListener.focusLostAdapter(e -> seen.add(text.getText())));
			SetWidgetTextTool.typeText(text, "selection-color", true);
			assertEquals(List.of(), seen);
			SetWidgetTextTool.leave(text);
			assertEquals(List.of("selection-color"), seen);
		} finally {
			display.dispose();
		}
	}

	@Test
	void aShellTitlePrefersTheVisibleShell() throws Exception {
		Display display;
		try {
			display = new Display();
		} catch (SWTError | SWTException | LinkageError e) {
			assumeTrue(false, "no display: " + e.getMessage());
			return;
		}
		try {
			Shell hidden = new Shell(display);
			hidden.setText("CSS Probe");
			Shell visible = new Shell(display);
			visible.setText("CSS Probe");
			visible.open();
			assertEquals(visible, Shells.select(display, "CSS Probe"));
			visible.setVisible(false);
			// both are hidden now, and Display.getShells has no stable order on win32
			Shell chosen = Shells.select(display, "CSS Probe");
			assertTrue(chosen == hidden || chosen == visible, String.valueOf(chosen));
		} finally {
			display.dispose();
		}
	}

	@Test
	void pressingAWidgetNeedsAPathAndAWorkbench() throws Exception {
		assertRefused(TestFixture.call("eclipse_press_widget", Map.of()), "'path' or 'find' is required");
		assertRefused(TestFixture.call("eclipse_press_widget", Map.of("path", "1")), "no running workbench");
		assertRefused(TestFixture.call("eclipse_press_widget", Map.of("find", "OK")), "no running workbench");
		assertTrue(TestFixture.tool("eclipse_press_widget").getDescription().contains("CHANGES WHAT THE IDE DOES"));
	}

	@Test
	void selectingAMenuItemNeedsAPathUnlessItOnlyLists() throws Exception {
		assertRefused(TestFixture.call("eclipse_select_menu_item", Map.of()), "'path'");
		assertRefused(TestFixture.call("eclipse_select_menu_item", Map.of("path", "  ")), "'path'");
	}

	@Test
	void selectingAMenuItemRefusesWithoutAWorkbench() throws Exception {
		assertRefused(TestFixture.call("eclipse_select_menu_item", Map.of("path", "Help/About Eclipse IDE", "dryRun", Boolean.TRUE)),
				"no running workbench");
		assertRefused(TestFixture.call("eclipse_select_menu_item", Map.of("dryRun", Boolean.TRUE)),
				"no running workbench");
	}

	@Test
	void selectingAMenuItemSaysThatItActs() throws Exception {
		// the description is the only place a model learns that this tool writes
		assertTrue(TestFixture.tool("eclipse_select_menu_item").getDescription().contains("CHANGES WHAT THE IDE DOES"));
	}

	@Test
	void launchShortcutIsSafeByDefaultAndValidatesItsArguments() throws Exception {
		IMcpTool tool = TestFixture.tool("eclipse_run_launch_shortcut");
		Map<String, Object> schema = TestFixture.parse(tool.getInputSchema());
		@SuppressWarnings("unchecked")
		Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
		@SuppressWarnings("unchecked")
		Map<String, Object> dryRun = (Map<String, Object>) properties.get("dryRun");
		assertTrue(Boolean.TRUE.equals(dryRun.get("default")), "launch shortcuts must not run by default");
		assertTrue(properties.containsKey("maxResults"), "candidate lists must have a result limit");
		assertRefused(TestFixture.call("eclipse_run_launch_shortcut", Map.of()), "elements");
		fixture.createProject(PROJECT);
		assertRefused(TestFixture.call("eclipse_run_launch_shortcut", Map.of("elements", List.of(PROJECT))),
				"exactly one");
		assertRefused(TestFixture.call("eclipse_run_launch_shortcut",
				Map.of("elements", List.of(PROJECT), "shortcutId", "a", "mode", "profile")), "mode must be");
	}

	private static IFile write(IProject project, String name, String content) throws Exception {
		IFile file = project.getFile(name);
		file.create(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)), true,
				new NullProgressMonitor());
		return file;
	}

	@SuppressWarnings("unchecked")
	@Test
	void aScreenshotCanBeTakenWithoutReadingTheScreen() {
		Map<String, Object> schema = (Map<String, Object>) com.vogella.eclipse.mcp.core.json.Json
				.parse(TestFixture.tool("eclipse_screenshot").getInputSchema());
		Map<String, Object> method = (Map<String, Object>) ((Map<String, Object>) schema.get("properties")).get("method");
		assertEquals(List.of("auto", "print", "window"), method.get("enum"));
	}
}
