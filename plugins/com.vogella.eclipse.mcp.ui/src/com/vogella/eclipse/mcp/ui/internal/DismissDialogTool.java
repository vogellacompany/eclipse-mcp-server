package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Table;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Closes a dialog that is blocking the IDE.
 */
public final class DismissDialogTool implements IMcpTool {

	private static final long UI_TIMEOUT_SECONDS = 10;

	@Override
	public String getName() {
		return "eclipse_dismiss_dialog"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Closes a dialog or presses one of its buttons, including native Windows file pickers and message boxes (match those by shellTitle). PRESSING A BUTTON DOES WHATEVER THAT BUTTON DOES; dry run by default. Without a button it closes (cancels) the dialog. Without shell or shellTitle it targets the active modal dialog, else a popup or non-modal dialog. Refuses workbench windows."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "shell":      {"type":"string","description":"'popup', an index from eclipse_list_ui_targets, or bounds. Wins over shellTitle."},
				    "shellTitle": {"type":"string","description":"Dialog title or substring."},
				    "button":     {"type":"string","description":"Button label, case insensitive, mnemonics ignored. Omit to cancel."},
				    "dryRun":     {"type":"boolean","default":true}
				  },
				  "additionalProperties": false
				}"""; //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		if (!Workbenches.running()) {
			return McpToolResult.error("There is no running workbench."); //$NON-NLS-1$
		}
		ToolArguments args = ToolArguments.of(arguments);
		String shellSpec = args.getString("shell"); //$NON-NLS-1$
		String shellTitle = args.getString("shellTitle"); //$NON-NLS-1$
		String button = args.getString("button"); //$NON-NLS-1$
		boolean dryRun = args.getBoolean("dryRun", true); //$NON-NLS-1$

		// a modal runs a nested event loop, so queued runnables still execute
		return UiThread.call(UI_TIMEOUT_SECONDS,
				() -> dismiss(Workbenches.display(), shellSpec, shellTitle, button, dryRun));
	}

	/** Reports or closes the dialog that {@code shellSpec}, else {@code shellTitle}, else the state of the IDE names. */
	public static JsonObject dismiss(Display display, String shellSpec, String shellTitle, String button, boolean dryRun) {
		if (shellSpec == null) {
			JsonObject answered = dismissNative(display, shellTitle, button, dryRun);
			if (answered != null) {
				return answered;
			}
		}
		Shell shell = shellSpec != null ? Shells.select(display, shellSpec) : find(display, shellTitle);
		String named = shellSpec != null ? shellSpec : shellTitle;
		if (shell != null && !shell.isVisible()) {
			return new JsonObject().put("dismissed", Boolean.FALSE) //$NON-NLS-1$
					.put("reason", "'%s' is a hidden shell, not an open dialog. Indices can shift between calls, so read them again with eclipse_list_ui_targets.".formatted(named)); //$NON-NLS-1$ //$NON-NLS-2$
		}
		if (shell == null) {
			return new JsonObject().put("dismissed", Boolean.FALSE) //$NON-NLS-1$
					.put("reason", named == null ? "No modal dialog is open." //$NON-NLS-1$ //$NON-NLS-2$
							: "No dialog matching '%s' is open.".formatted(named)); //$NON-NLS-1$
		}
		if (Shells.isWorkbench(shell)) {
			return new JsonObject().put("dismissed", Boolean.FALSE) //$NON-NLS-1$
					.put("reason", "'%s' is a workbench window, not a dialog; use eclipse_manage_window or eclipse_exit for those.".formatted(named)); //$NON-NLS-1$ //$NON-NLS-2$
		}
		JsonArray buttons = new JsonArray();
		collectButtons(shell, buttons);
		JsonObject result = new JsonObject().put("title", shell.getText()) //$NON-NLS-1$
				.put("modal", Shells.isModal(shell)) //$NON-NLS-1$
				.put("kind", Shells.kind(shell)) //$NON-NLS-1$
				.put("buttons", buttons); //$NON-NLS-1$
		if (dryRun) {
			return result.put("dismissed", Boolean.FALSE) //$NON-NLS-1$
					.put("note", //$NON-NLS-1$
							"Nothing was touched. Pass dryRun false, with a button to press it or without one to close the dialog."); //$NON-NLS-1$
		}
		if (button == null) {
			shell.close();
			return result.put("dismissed", Boolean.TRUE).put("action", "closed") //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
					.put("shellClosed", Boolean.valueOf(shell.isDisposed())); //$NON-NLS-1$
		}
		Button target = findButton(shell, button);
		if (target == null) {
			return result.put("dismissed", Boolean.FALSE) //$NON-NLS-1$
					.put("reason", "No button labelled '%s' on this dialog.".formatted(button)); //$NON-NLS-1$ //$NON-NLS-2$
		}
		if (!target.isEnabled() || !target.isVisible()) {
			return result.put("dismissed", Boolean.FALSE) //$NON-NLS-1$
					.put("reason", "The button '%s' is disabled or hidden, so a click would not reach it.".formatted(button)); //$NON-NLS-1$ //$NON-NLS-2$
		}
		// read the label before pressing: the press may dispose the button along with the shell
		String pressed = label(target);
		press(target);
		return result.put("dismissed", Boolean.TRUE).put("action", "pressed " + pressed) //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				.put("shellClosed", Boolean.valueOf(shell.isDisposed())); //$NON-NLS-1$
	}

	/** Answers for a native dialog, which is modal and so comes first, or {@code null} when none matches. */
	private static JsonObject dismissNative(Display display, String title, String button, boolean dryRun) {
		for (NativeDialogs.Dialog dialog : NativeDialogs.list(display)) {
			if (title != null && !dialog.title().toLowerCase(Locale.ROOT).contains(title.toLowerCase(Locale.ROOT))) {
				continue;
			}
			JsonObject result = dialog.describe();
			if (dryRun) {
				return result.put("dismissed", Boolean.FALSE).put("note", //$NON-NLS-1$ //$NON-NLS-2$
						"Nothing was touched. Pass dryRun false, with a button to press it or without one to ask the dialog to close, which cancels it."); //$NON-NLS-1$
			}
			if (button == null) {
				return result.put("dismissed", Boolean.valueOf(NativeDialogs.close(dialog))) //$NON-NLS-1$
						.put("action", "asked to close") //$NON-NLS-1$ //$NON-NLS-2$
						.put("note", "The request is posted and the dialog reacts after this answer, and a message box without a Cancel button ignores it, so check nativeDialogs in eclipse_list_ui_targets."); //$NON-NLS-1$ //$NON-NLS-2$
			}
			String wanted = button.replace("&", "").strip(); //$NON-NLS-1$ //$NON-NLS-2$
			for (var entry : dialog.buttons().entrySet()) {
				if (entry.getKey().equalsIgnoreCase(wanted)) {
					return result.put("dismissed", Boolean.valueOf(NativeDialogs.press(dialog, entry.getValue().longValue()))) //$NON-NLS-1$
							.put("action", "pressed " + entry.getKey()); //$NON-NLS-1$ //$NON-NLS-2$
				}
			}
			return result.put("dismissed", Boolean.FALSE) //$NON-NLS-1$
					.put("reason", "No button labelled '%s' on this dialog.".formatted(button)); //$NON-NLS-1$ //$NON-NLS-2$
		}
		return null;
	}

	/** Sends the selection event a real click sends to the dialog's listeners. */
	static void press(Button target) {
		int style = target.getStyle();
		if ((style & (SWT.CHECK | SWT.TOGGLE)) != 0) {
			target.setSelection(!target.getSelection());
		} else if ((style & SWT.RADIO) != 0) {
			// setSelection does not touch the group, which a real click does
			if ((target.getParent().getStyle() & SWT.NO_RADIO_GROUP) != 0) {
				target.setSelection(!target.getSelection());
			} else {
				// the whole group changes before any listener runs, since listeners read the group
				List<Button> cleared = new ArrayList<>();
				for (Control sibling : target.getParent().getChildren()) {
					if (sibling != target && sibling instanceof Button other && (other.getStyle() & SWT.RADIO) != 0
							&& other.getSelection()) {
						other.setSelection(false);
						cleared.add(other);
					}
				}
				target.setSelection(true);
				for (Button other : cleared) {
					if (!other.isDisposed()) {
						other.notifyListeners(SWT.Selection, new Event());
					}
				}
				if (target.isDisposed()) {
					return;
				}
			}
		}
		target.notifyListeners(SWT.Selection, new Event());
	}

	private static Shell find(Display display, String title) {
		if (title == null) {
			// a modal shell is what blocks the IDE, so it wins; the active shell is not guaranteed to be getShells()[0]
			for (Shell shell : display.getShells()) {
				if (shell.isVisible() && Shells.isModal(shell)) {
					return shell;
				}
			}
			// otherwise a transient popup such as content assist; its Table tells it from a tooltip
			for (Shell shell : display.getShells()) {
				if (shell.isVisible() && !Shells.isDialog(shell) && !Shells.isWorkbench(shell) && hasTable(shell)) {
					return shell;
				}
			}
			for (Shell shell : display.getShells()) {
				if (shell.isVisible() && Shells.isDialog(shell) && !Shells.isWorkbench(shell)) {
					return shell;
				}
			}
			return null;
		}
		for (Shell shell : display.getShells()) {
			if (shell.isVisible() && !Workbenches.windowShells().contains(shell) && shell.getText() != null
					&& shell.getText().contains(title)) {
				return shell;
			}
		}
		return null;
	}

	private static boolean hasTable(Composite parent) {
		for (Control child : parent.getChildren()) {
			if (child instanceof Table) {
				return true;
			}
			if (child instanceof Composite composite && hasTable(composite)) {
				return true;
			}
		}
		return false;
	}

	/** The visible labelled buttons; a hidden wizard page keeps its buttons enabled, so they are skipped. */
	static void collectButtons(Composite parent, JsonArray into) {
		for (Control child : parent.getChildren()) {
			if (!child.getVisible()) {
				continue;
			}
			if (child instanceof Button candidate && !label(candidate).isEmpty()) {
				JsonObject entry = new JsonObject().put("label", label(candidate)) //$NON-NLS-1$
						.put("enabled", candidate.isEnabled()) //$NON-NLS-1$
						.put("kind", kind(candidate)); //$NON-NLS-1$
				if ((candidate.getStyle() & (SWT.CHECK | SWT.RADIO | SWT.TOGGLE)) != 0) {
					entry.put("selected", candidate.getSelection()); //$NON-NLS-1$
				}
				into.add(entry);
			}
			if (child instanceof Composite composite) {
				collectButtons(composite, into);
			}
		}
	}

	static String kind(Button button) {
		int style = button.getStyle();
		if ((style & SWT.RADIO) != 0) {
			return "radio"; //$NON-NLS-1$
		}
		if ((style & SWT.CHECK) != 0) {
			return "checkbox"; //$NON-NLS-1$
		}
		if ((style & SWT.TOGGLE) != 0) {
			return "toggle"; //$NON-NLS-1$
		}
		return (style & SWT.ARROW) != 0 ? "arrow" : "push"; //$NON-NLS-1$ //$NON-NLS-2$
	}

	/** The button with that label, preferring a visible one over one on a hidden page. */
	static Button findButton(Composite parent, String label) {
		Button visible = findButton(parent, label, true);
		return visible != null ? visible : findButton(parent, label, false);
	}

	private static Button findButton(Composite parent, String label, boolean visibleOnly) {
		for (Control child : parent.getChildren()) {
			if (visibleOnly && !child.getVisible()) {
				continue;
			}
			if (child instanceof Button candidate && label(candidate).equalsIgnoreCase(label.trim())) {
				return candidate;
			}
			if (child instanceof Composite composite) {
				Button found = findButton(composite, label, visibleOnly);
				if (found != null) {
					return found;
				}
			}
		}
		return null;
	}

	/** The visible label, with the mnemonic ampersand removed. */
	static String label(Button button) {
		String text = button.getText();
		return text == null ? "" : text.replace("&", "").trim(); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
	}
}
