package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jface.text.BadLocationException;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.ITextSelection;
import org.eclipse.swt.SWT;
import org.eclipse.swt.SWTException;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Text;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IEditorReference;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchPartReference;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.texteditor.ITextEditor;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Puts text and key events into the IDE, so an editor state can be set up.
 */
public final class KeyboardTools {

	private static final long UI_TIMEOUT_SECONDS = 10;

	private KeyboardTools() {
	}

	private static ITextEditor textEditor(String partId) {
		IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
		IWorkbenchPage page = window == null ? null : window.getActivePage();
		if (page == null) {
			throw new IllegalStateException("There is no active workbench page.");
		}
		IEditorPart editor;
		if (partId == null || partId.isBlank()) {
			editor = page.getActiveEditor();
			if (editor == null) {
				throw new IllegalStateException("There is no active editor. Give 'part' to name one.");
			}
		} else {
			editor = null;
			IWorkbenchPartReference found = PartAddress.find(page, partId);
			if (found instanceof IEditorReference reference) {
				editor = reference.getEditor(true);
			}
			if (editor == null && found != null) {
				throw new IllegalStateException("The part '%s' is open but is not an editor.".formatted(partId));
			}
			if (editor == null) {
				throw new IllegalStateException(
						"No open editor has the id '%s'. eclipse_list_ui_targets lists the open parts.".formatted(partId));
			}
		}
		ITextEditor textEditor = TextEditors.of(editor);
		if (textEditor == null) {
			throw new IllegalStateException(TextEditors.refusal(editor));
		}
		return textEditor;
	}

	/** Inserts text at the caret of a text editor through its document. */
	public static final class TypeText implements IMcpTool {

		@Override
		public String getName() {
			return "eclipse_type_text";
		}

		@Override
		public String getDescription() {
			return "Inserts text at the caret of a text editor, replacing the selection. CHANGES THE DOCUMENT; nothing is saved. Runs no key bindings or content assist. Without 'part', a focused text field in a dialog or outside the workbench window receives it instead (intoEditor false).";
		}

		@Override
		public String getInputSchema() {
			return """
					{
					  "type": "object",
					  "properties": {
					    "text": {"type":"string","description":"Text to insert."},
					    "part": {"type":"string","description":"Editor part id, default the active editor; id@editor input path or title if several."}
					  },
					  "required": ["text"],
					  "additionalProperties": false
					}""";
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			String text = args.getText("text");
			if (text == null) {
				return McpToolResult.error("Give the 'text' to insert.");
			}
			String part = args.getString("part");
			if (!Workbenches.ide() && Workbenches.running()) {
				return UiThread.call(UI_TIMEOUT_SECONDS, () -> intoFocusedWidget(text));
			}
			return UiThread.call(UI_TIMEOUT_SECONDS, () -> {
				if (part == null && focusOutsideTheWorkbenchWindow()) {
					return intoFocusedWidget(text);
				}
				ITextEditor editor = textEditor(part);
				IDocument document = editor.getDocumentProvider().getDocument(editor.getEditorInput());
				if (document == null) {
					throw new IllegalStateException("The editor '%s' has no document.".formatted(editor.getTitle()));
				}
				int offset = 0;
				int length = 0;
				if (editor.getSelectionProvider() != null
						&& editor.getSelectionProvider().getSelection() instanceof ITextSelection selection) {
					offset = selection.getOffset();
					length = selection.getLength();
				}
				try {
					document.replace(offset, length, text);
				} catch (BadLocationException e) {
					throw new IllegalStateException("The caret is not a valid place to insert: " + e.getMessage());
				}
				int caret = offset + text.length();
				editor.selectAndReveal(caret, 0);
				int line;
				try {
					line = document.getLineOfOffset(caret) + 1;
				} catch (BadLocationException e) {
					line = -1;
				}
				return new JsonObject().put("editor", TextEditors.title(editor))
						.put("intoEditor", Boolean.TRUE)
						.put("inserted", text.length())
						.put("replacedSelection", Integer.valueOf(length))
						.put("caretOffset", Integer.valueOf(caret))
						.put("caretLine", Integer.valueOf(line))
						.put("dirty", Boolean.valueOf(editor.isDirty()))
						.put("note", "Inserted through the document. The editor is dirty and not saved.");
			});
		}
	}

	/** Whether the focus is in a dialog or wizard rather than in the workbench window, whose editors this edits. */
	private static boolean focusOutsideTheWorkbenchWindow() {
		Control focus = Workbenches.display().getFocusControl();
		return (focus instanceof Text || focus instanceof StyledText) && focus.getShell() != Workbenches.activeWindowShell();
	}

	/** The text goes in at the caret of the focused text widget: without the IDE, or in a dialog or wizard. */
	private static JsonObject intoFocusedWidget(String text) {
		Control focus = Workbenches.display().getFocusControl();
		int caret;
		switch (focus) {
		case StyledText styled -> {
			caret = styled.getSelectionRange().x + text.length();
			styled.insert(text);
			styled.setCaretOffset(caret);
		}
		case Text field -> {
			field.insert(text);
			caret = field.getCaretPosition();
		}
		case null, default -> throw new IllegalStateException(
				"Without the IDE workbench this inserts into the focused text widget, and the focus is on %s. Use eclipse_set_widget_text to address a widget by its path."
						.formatted(focus == null ? "nothing" : focus.getClass().getSimpleName()));
		}
		return new JsonObject().put("widget", focus.getClass().getName())
				.put("intoEditor", Boolean.FALSE)
				.put("shell", focus.getShell().getText())
				.put("inserted", Integer.valueOf(text.length()))
				.put("caretOffset", Integer.valueOf(caret))
				.put("note", "Inserted at the caret of the focused text widget, not into an editor's document.");
	}

	/** Posts real key events to the focused control. */
	public static final class PressKey implements IMcpTool {

		private static final String CANCELLED = "The call was cancelled, so no key was sent.";

		private static final int ACTIVATION_WAIT_MILLIS = 1000;

		@Override
		public String getName() {
			return "eclipse_press_key";
		}

		@Override
		public String getDescription() {
			return "Sends a key to the focus control, e.g. for Ctrl+Space, Escape, Enter or arrows. CHANGES WHAT THE IDE DOES, whatever that key does there. Refuses if the IDE is not the active window, after waiting up to waitForForegroundMillis, naming the application in front; activate true raises the IDE first, as it does by itself where no window manager runs (focusTaken); reports foregroundWaitMillis, foregroundWaitState (foreground, timedOut, uiBusy or probeFailed) and foregroundWaitClamped. Wayland may ignore posted keys; eclipse_type_text is reliable for characters. delivery synthetic (or auto fallback) sends at SWT level to the focus control or path. No Menu key: use Shift+F10. A synthetic key that opens a dialog answers with dialogOpen.";
		}

		@Override
		public String getInputSchema() {
			return """
					{
					  "type": "object",
					  "properties": {
					    "key":       {"type":"string","description":"E.g. 'Ctrl+Space', 'M1+S' (Cmd on macOS, Ctrl elsewhere; M2 Shift, M3 Alt, M4 Ctrl on macOS), 'Escape', 'Down', 'Enter', 'F3', a single character, or a modifier alone such as 'Shift' or 'Ctrl'."},
					    "count":     {"type":"integer","default":1,"minimum":1,"maximum":100},
					    "part":      {"type":"string","description":"Synthetic only: part the path is rooted in."},
					    "shellTitle": {"type":"string","description":"Synthetic only: shell title substring."},
					    "shell":     {"type":"string","description":"Synthetic only: shell as eclipse_get_widget_tree takes it."},
					    "path":      {"type":"string","description":"Synthetic only: target control; defaults to the focus control."},
					    "waitForForegroundMillis": {"type":"integer","default":%d,"minimum":0,"maximum":%d,"description":"Wait for the IDE to become active; 0 disables."},
					    "activate":  {"type":"boolean","default":false,"description":"Bring the IDE to the front first (os and auto delivery), taking the focus from the application the user has in front."},
					    %s
					  },
					  "required": ["key"],
					  "additionalProperties": false
					}""".formatted(Integer.valueOf(ForegroundWait.DEFAULT_MILLIS), Integer.valueOf(ForegroundWait.MAX_MILLIS),
					SyntheticInput.SCHEMA);
		}

		@Override
		public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
			ToolArguments args = ToolArguments.of(arguments);
			String key = args.getString("key");
			if (key == null || key.isBlank()) {
				return McpToolResult.error("Give the 'key' to press, e.g. 'Ctrl+Space' or 'Escape'.");
			}
			int count = args.getInt("count", 1, 1, 100);
			Stroke stroke;
			try {
				stroke = parse(key);
			} catch (IllegalArgumentException e) {
				return McpToolResult.error(e.getMessage());
			}
			SyntheticInput.Delivery delivery;
			try {
				delivery = SyntheticInput.Delivery.of(args.getString("delivery"));
			} catch (IllegalArgumentException e) {
				return McpToolResult.error(e.getMessage());
			}
			String partId = args.getString("part");
			String shellSpec = Shells.spec(args);
			String path = args.getString("path");
			int waitMillis = args.getInt("waitForForegroundMillis", ForegroundWait.DEFAULT_MILLIS, 0,
					ForegroundWait.MAX_MILLIS);
			boolean activate = args.getBoolean("activate", false);
			AtomicBoolean focusTaken = new AtomicBoolean();
			AtomicReference<String> activateRefusal = new AtomicReference<>();
			if (delivery != SyntheticInput.Delivery.SYNTHETIC && Workbenches.running()) {
				UiThread.run(UI_TIMEOUT_SECONDS, () -> {
					focusTaken.set(claimFocus() || (activate && activate(activateRefusal)));
					return new JsonObject();
				});
			}
			// a macOS raise is only queued, so it needs a wait even when the caller asked for none
			int foregroundWait = activate && focusTaken.get() ? Math.max(waitMillis, ACTIVATION_WAIT_MILLIS) : waitMillis;
			Long budget = ForegroundWait.budgetMillis(delivery == SyntheticInput.Delivery.SYNTHETIC, UiThread.onUiThread(),
					foregroundWait, CallBudget.leftMillis());
			BooleanSupplier cancelled = () -> (monitor != null && monitor.isCanceled())
					|| Thread.currentThread().isInterrupted();
			ForegroundWait.Result wait = budget == null ? null
					: ForegroundWait.await(PressKey::probeForeground, budget.longValue(), cancelled);
			// await can return after the cancel arrived
			if (cancelled.getAsBoolean() || (wait != null && wait.state() == ForegroundWait.State.CANCELLED)) {
				return McpToolResult.error(CANCELLED);
			}
			Long waited = wait == null ? null : Long.valueOf(wait.waitedMillis());
			String waitState = wait == null ? null : wait.state().label();
			Boolean clamped = budget == null ? null : Boolean.valueOf(budget.longValue() < foregroundWait);
			AtomicBoolean cancelledOnUi = new AtomicBoolean();
			AtomicBoolean dialogAnswered = new AtomicBoolean();
			DialogWatch watch = new DialogWatch();
			AtomicReference<String> fellBackFrom = new AtomicReference<>();
			AtomicReference<CompletableFuture<Void>> delivered = new AtomicReference<>();
			UiThread.Outcome outcome = UiThread.run(UI_TIMEOUT_SECONDS, () -> {
				if (monitor != null && monitor.isCanceled()) {
					cancelledOnUi.set(true);
					return new JsonObject();
				}
				Display display = Workbenches.display();
				String osFailure = null;
				if (delivery != SyntheticInput.Delivery.SYNTHETIC) {
					if (!NativeForeground.isForeground(display)) {
						String front = NativeForeground.frontApplication();
						osFailure = "The IDE is not the active window%s%s, so a posted key would go to another application. %s, or use eclipse_type_text for plain text."
								.formatted(front == null ? "" : " ('%s' is in front)".formatted(front),
										waited == null ? ""
												: " after waiting %d ms%s".formatted(waited,
														Boolean.TRUE.equals(clamped) ? ", all the call had left" : ""),
										!activate ? "Pass activate true to bring the IDE to the front"
												: activateRefusal.get() != null
														? "activate could not raise the IDE (%s); bring it to the front"
																.formatted(activateRefusal.get())
														: "The window system refused activate's raise; bring the IDE to the front");
						if (delivery == SyntheticInput.Delivery.OS) {
							throw new IllegalStateException(osFailure);
						}
					} else {
						JsonObject posted = postKey(display, key, stroke, count).put("foregroundWaitMillis", waited)
								.put("foregroundWaitState", waitState).put("foregroundWaitClamped", clamped)
								.put("focusTaken", focusTaken.get() ? Boolean.TRUE : null);
						Object accepted = posted.remove("posted");
						posted.put("posted", accepted);
						if (delivery == SyntheticInput.Delivery.OS || Boolean.TRUE.equals(accepted)) {
							CompletableFuture<Void> arrived = new CompletableFuture<>();
							if (HeadlessInput.afterPostedInput(display, () -> arrived.complete(null))) {
								delivered.set(arrived);
							}
							return posted;
						}
						osFailure = "Display.post returned false.";
					}
				}
				Control target;
				if (partId != null || shellSpec != null || path != null) {
					Control root = WidgetTools.rootOf(partId, shellSpec, false);
					Object resolved = root == null ? null : WidgetTools.resolve(root, path);
					if (!(resolved instanceof Control control)) {
						throw new IllegalStateException("No control at path '%s' under that part or shell.".formatted(path));
					}
					target = control;
				} else {
					target = SyntheticInput.keyTarget(display, null);
				}
				if (target == null) {
					throw new IllegalStateException("There is no focus control and no shell to send the key to; pass a path.");
				}
				JsonObject result = new JsonObject().put("key", key).put("count", Integer.valueOf(count));
				fellBackFrom.set(osFailure);
				watch.mark(display);
				for (int i = 0; i < count && !target.isDisposed() && !dialogAnswered.get(); i++) {
					SyntheticInput.key(target, stroke.modifiers(), stroke.keyCode(), stroke.character(), result);
				}
				return result.put("delivery", "synthetic")
						.put("synthetic", Boolean.TRUE)
						.put("target", target.isDisposed() ? null : target.getClass().getSimpleName())
						.put("targetPath", target.isDisposed() ? null : WidgetTools.pathOf(target.getShell(), target))
						.put("targetDisposed", Boolean.valueOf(target.isDisposed()))
						.put("osFailure", osFailure)
						.put("foregroundWaitMillis", waited)
						.put("foregroundWaitState", waitState)
						.put("foregroundWaitClamped", clamped)
						.put("note", SyntheticInput.NOTE);
			}, watch, dialog -> {
				dialogAnswered.set(true);
				return dialogOpen(key, count, dialog, fellBackFrom.get()).put("foregroundWaitMillis", waited)
						.put("foregroundWaitState", waitState).put("foregroundWaitClamped", clamped);
			});
			if (cancelledOnUi.get()) {
				return McpToolResult.error(CANCELLED);
			}
			if (delivered.get() != null && outcome.value() != null && !UiThread.onUiThread() && !arrived(delivered.get())) {
				outcome.value().put("delivered", Boolean.FALSE)
						.put("deliveryNote", "The keys are queued but were not all dispatched in time; they still arrive once the UI is free.");
			}
			return outcome.error() == null ? McpToolResult.of(outcome.value().toString()) : outcome.errorResult();
		}

		/** Waits until the UI has dispatched the posted keys; a dialog one of them opens dispatches the rest itself. */
		private static boolean arrived(CompletableFuture<Void> delivered) {
			try {
				delivered.get(Math.min(CallBudget.leftMillis(), TimeUnit.SECONDS.toMillis(UI_TIMEOUT_SECONDS)),
						TimeUnit.MILLISECONDS);
				return true;
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			} catch (ExecutionException | TimeoutException e) {
				return false;
			}
		}

		/** The answer for a synthetic key whose listener opened a dialog and is waiting inside it. */
		private static JsonObject dialogOpen(String key, int count, DialogWatch.Seen dialog, String osFailure) {
			return new JsonObject().put("key", key).put("count", Integer.valueOf(count))
					.put("delivery", "synthetic")
					.put("synthetic", Boolean.TRUE)
					.put("dialogOpen", Boolean.TRUE)
					.put("dialog", dialog.title())
					.put("nativeDialog", Boolean.valueOf(dialog.nativeDialog()))
					.put("osFailure", osFailure)
					.put("note", "The dialog '%s' opened while the key's listener was running and the listener has not returned, so it is most likely waiting inside that dialog, and the remaining repeats of count are skipped once it returns; a failure after the dialog closes goes to the Error Log. %s"
							.formatted(dialog.title(), dialog.nativeDialog()
									? "It is a native dialog: eclipse_list_ui_targets reports its buttons under nativeDialogs, and eclipse_dismiss_dialog closes it or presses one."
									: "Read it with eclipse_get_widget_tree and shellTitle, answer it with eclipse_dismiss_dialog or by pressing its buttons."));
		}

		/** One short hop to the UI thread; a probe the UI does not answer in time is withdrawn and reads as unknown. */
		private static Boolean probeForeground(long timeoutMillis) {
			Display display = Workbenches.running() ? Workbenches.display() : null;
			if (display == null || display.isDisposed()) {
				throw new IllegalStateException("no display");
			}
			CompletableFuture<JsonObject> pending = new CompletableFuture<>();
			try {
				display.asyncExec(() -> UiThread.completeFrom(pending,
						() -> NativeForeground.isForeground(display) ? new JsonObject() : null));
			} catch (SWTException | NullPointerException e) {
				throw new IllegalStateException(e);
			}
			try {
				return Boolean.valueOf(pending.get(timeoutMillis, TimeUnit.MILLISECONDS) != null);
			} catch (TimeoutException e) {
				pending.cancel(false);
				return null;
			} catch (ExecutionException e) {
				throw new IllegalStateException(e.getCause());
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				pending.cancel(false);
				return null;
			}
		}

		/** Raises the IDE for activate, unless it is already in front; records why a native raise could not run. */
		private static boolean activate(AtomicReference<String> refusal) {
			Display display = Workbenches.display();
			if (HeadlessInput.applies() || NativeForeground.isForeground(display)) {
				return false;
			}
			Shell target = focusTarget(display);
			if (target == null) {
				return false;
			}
			target.forceActive();
			if (NativeForeground.isSupported() && !NativeForeground.isForeground(display)) {
				refusal.set(NativeForeground.raise(target));
			}
			return true;
		}

		/**
		 * Gives an IDE shell the input focus when no X11 window holds it, or no window manager runs to move it
		 * to the window that was clicked, which no wait would change.
		 */
		private static boolean claimFocus() {
			if (HeadlessInput.applies() || MonitorPlacement.isWayland() || XTestInput.unavailableReason() != null) {
				return false;
			}
			Display display = Workbenches.display();
			if (!XTestInput.focusUnclaimed() && !(XTestInput.noWindowManager() && !NativeForeground.isForeground(display))) {
				return false;
			}
			Shell target = focusTarget(display);
			if (target == null) {
				return false;
			}
			// without a window manager GDK sets the X input focus itself
			target.forceActive();
			return true;
		}

		/** The active shell, otherwise the newest visible one, a modal one before any other. */
		private static Shell focusTarget(Display display) {
			Shell target = display.getActiveShell();
			if (target == null) {
				for (Shell shell : display.getShells()) {
					if (shell.isVisible() && (target == null || (shell.getStyle() & MODAL) != 0
							|| (target.getStyle() & MODAL) == 0)) {
						target = shell;
					}
				}
			}
			return target;
		}

		private static final int MODAL = SWT.PRIMARY_MODAL | SWT.APPLICATION_MODAL | SWT.SYSTEM_MODAL;

		/** Posts the key through the window system; the answer keeps "posted" so the caller can decide on a fallback. */
		private static JsonObject postKey(Display display, String key, Stroke given, int count) {
			Control focus = display.getFocusControl();
			boolean[] layoutUnread = new boolean[1];
			Stroke stroke = withCocoaShift(given, layoutUnread);
			boolean posted = true;
			for (int i = 0; i < count && posted; i++) {
				posted = post(display, stroke);
			}
			JsonObject result = new JsonObject().put("key", key)
					.put("count", Integer.valueOf(count))
					.put("posted", Boolean.valueOf(posted))
					.put("focusControl", focus == null ? null : focus.getClass().getSimpleName())
					.put("focusInsideIde", Boolean.valueOf(focus != null))
					.put("shiftAdded", stroke == given ? null : Boolean.TRUE)
					.put("keyboardLayoutUnread", layoutUnread[0] ? Boolean.TRUE : null)
					.put("delivery", "os")
					.put("synthetic", Boolean.FALSE);
			String wayland = System.getenv("WAYLAND_DISPLAY");
			if (!posted) {
				result.put("note",
						"Display.post returned false, so the key was not delivered. On Wayland posting synthetic events is commonly blocked; use eclipse_type_text for characters and eclipse_run_workbench_command for a command bound to a key.");
			} else if (wayland != null && !wayland.isBlank()) {
				result.put("waylandWarning",
						"The session is Wayland, where a posted event may be silently ignored by the compositor even though the post was accepted. Verify the effect with a screenshot; if nothing happened, use eclipse_type_text or a command.");
			}
			return result;
		}

		/**
		 * The stroke with Shift added where Cocoa's Display.post would otherwise type the unshifted character;
		 * {@code layoutUnread[0]} turns true when the keyboard layout could not be read and the Shift was guessed.
		 */
		private static Stroke withCocoaShift(Stroke stroke, boolean[] layoutUnread) {
			Integer shift = Integer.valueOf(SWT.SHIFT);
			if (!CocoaKeys.COCOA || stroke.character() == 0 || stroke.modifiers().contains(shift)) {
				return stroke;
			}
			Boolean needed = CocoaKeys.needsShift(stroke.character());
			if (needed == null) {
				layoutUnread[0] = true;
				needed = Boolean.valueOf(CocoaKeys.fallback(stroke.character()));
			}
			if (!needed.booleanValue()) {
				return stroke;
			}
			List<Integer> modifiers = new ArrayList<>(stroke.modifiers());
			modifiers.add(shift);
			return new Stroke(modifiers, stroke.keyCode(), stroke.character());
		}

		private static boolean post(Display display, Stroke stroke) {
			boolean ok = true;
			for (int modifier : stroke.modifiers()) {
				ok &= postEvent(display, SWT.KeyDown, modifier, (char) 0);
			}
			ok &= postEvent(display, SWT.KeyDown, stroke.keyCode(), stroke.character());
			ok &= postEvent(display, SWT.KeyUp, stroke.keyCode(), stroke.character());
			List<Integer> mods = stroke.modifiers();
			for (int i = mods.size() - 1; i >= 0; i--) {
				ok &= postEvent(display, SWT.KeyUp, mods.get(i).intValue(), (char) 0);
			}
			return ok;
		}

		private static boolean postEvent(Display display, int type, int keyCode, char character) {
			Event event = new Event();
			event.type = type;
			event.keyCode = keyCode;
			if (character != 0) {
				event.character = character;
			}
			return display.post(event);
		}
	}

	/** A resolved keystroke: its modifiers, key code and character. */
	private record Stroke(List<Integer> modifiers, int keyCode, char character) {
	}

	static Stroke parse(String key) {
		List<Integer> modifiers = new ArrayList<>();
		// a trailing '+' is the plus key itself, as in Ctrl++
		boolean plusKey = key.endsWith("+");
		int split = plusKey ? key.length() - 1 : key.lastIndexOf('+');
		String main = plusKey ? "+" : key.substring(split + 1).strip();
		String prefix = split <= 0 ? "" : key.substring(0, split);
		for (String token : prefix.split("\\+")) {
			if (token.isBlank()) {
				continue;
			}
			Integer modifier = modifier(token.strip());
			if (modifier == null) {
				throw new IllegalArgumentException("'%s' is not a known modifier in '%s'.".formatted(token.strip(), key));
			}
			refuseMissing(token.strip(), modifier);
			if (!modifiers.contains(modifier)) {
				modifiers.add(modifier);
			}
		}
		int keyCode = named(main);
		Integer lone = keyCode == 0 && !plusKey ? modifier(main) : null;
		if (lone != null) {
			refuseMissing(main, lone);
			if (lone.intValue() == SWT.COMMAND && !"cocoa".equals(SWT.getPlatform())) {
				throw new IllegalArgumentException(
						"'%s' alone is a key on macOS only; press Ctrl or M1 instead.".formatted(main));
			}
			// the modifier is the key itself, pressed and released while the other modifiers are held
			modifiers.remove(lone);
			return new Stroke(modifiers, lone.intValue(), (char) 0);
		}
		// Display.post finds a key that has no SWT constant by its character, so Space needs one
		char character = keyCode == ' ' ? ' ' : 0;
		if (keyCode == 0) {
			if (List.of("menu", "contextmenu", "apps", "application").contains(main.toLowerCase(Locale.ROOT))) {
				throw new IllegalArgumentException(
						"SWT cannot post the Menu key. Send Shift+F10, which opens the focused control's context menu; on GTK it opens at the pointer, so move the pointer onto the row first with eclipse_click and button none.");
			}
			if (main.length() != 1) {
				throw new IllegalArgumentException(
						"'%s' is not a known key. Use a name like Ctrl+Space, Escape, Down or Enter, or a single character."
								.formatted(key));
			}
			character = main.charAt(0);
			keyCode = Character.toLowerCase(character);
			// with a modifier a letter names the key, as in M1+S, so Cocoa must not add Shift for its case
			if (!prefix.isBlank() && Character.isLetter(character)) {
				character = (char) keyCode;
			}
		}
		return new Stroke(modifiers, keyCode, character);
	}

	private static void refuseMissing(String name, Integer modifier) {
		if (modifier.intValue() == 0) {
			throw new IllegalArgumentException(
					"'%s' is the Control key on macOS only and no key on this platform.".formatted(name));
		}
	}

	private static Integer modifier(String token) {
		return switch (token.toLowerCase(Locale.ROOT)) {
		case "ctrl", "control" -> Integer.valueOf(SWT.CTRL);
		case "shift" -> Integer.valueOf(SWT.SHIFT);
		case "alt" -> Integer.valueOf(SWT.ALT);
		case "cmd", "command", "meta" -> Integer.valueOf(SWT.COMMAND);
		case "m1", "mod1" -> Integer.valueOf(SWT.MOD1);
		case "m2", "mod2" -> Integer.valueOf(SWT.MOD2);
		case "m3", "mod3" -> Integer.valueOf(SWT.MOD3);
		case "m4", "mod4" -> Integer.valueOf(SWT.MOD4);
		default -> null;
		};
	}

	private static int named(String name) {
		return switch (name.toLowerCase(Locale.ROOT)) {
		case "space" -> ' ';
		case "enter", "return", "cr" -> SWT.CR;
		case "tab" -> SWT.TAB;
		case "escape", "esc" -> SWT.ESC;
		case "backspace", "bs" -> SWT.BS;
		case "delete", "del" -> SWT.DEL;
		case "up", "arrowup" -> SWT.ARROW_UP;
		case "down", "arrowdown" -> SWT.ARROW_DOWN;
		case "left", "arrowleft" -> SWT.ARROW_LEFT;
		case "right", "arrowright" -> SWT.ARROW_RIGHT;
		case "home" -> SWT.HOME;
		case "end" -> SWT.END;
		case "pageup", "pgup" -> SWT.PAGE_UP;
		case "pagedown", "pgdn" -> SWT.PAGE_DOWN;
		case "f1" -> SWT.F1;
		case "f2" -> SWT.F2;
		case "f3" -> SWT.F3;
		case "f4" -> SWT.F4;
		case "f5" -> SWT.F5;
		case "f6" -> SWT.F6;
		case "f7" -> SWT.F7;
		case "f8" -> SWT.F8;
		case "f9" -> SWT.F9;
		case "f10" -> SWT.F10;
		case "f11" -> SWT.F11;
		case "f12" -> SWT.F12;
		default -> 0;
		};
	}

	/** Exposed for the test, which cannot post real events. */
	public static JsonObject describe(String key) {
		Stroke stroke = parse(key);
		JsonArray mods = new JsonArray();
		stroke.modifiers().forEach(m -> mods.add(Integer.valueOf(m.intValue())));
		return new JsonObject().put("keyCode", Integer.valueOf(stroke.keyCode()))
				.put("character", stroke.character() == 0 ? null : String.valueOf(stroke.character()))
				.put("modifiers", mods);
	}
}
