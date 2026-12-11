package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.eclipse.core.commands.Command;
import org.eclipse.core.commands.CommandManager;
import org.eclipse.core.commands.ParameterizedCommand;
import org.eclipse.core.commands.common.NotDefinedException;
import org.eclipse.e4.core.commands.EHandlerService;
import org.eclipse.e4.core.contexts.EclipseContextFactory;
import org.eclipse.e4.core.contexts.IEclipseContext;
import org.eclipse.e4.ui.model.application.ui.basic.MWindow;

import com.vogella.eclipse.mcp.core.json.JsonObject;

/** Runs a command in a pure E4 application, through the services its key bindings and menus use. */
final class E4Commands {

	/** Where {@code HandlerServiceImpl} leaves the exception of a handler it ran. */
	private static final String HANDLER_EXCEPTION = "HandlerServiceImpl.exception"; //$NON-NLS-1$

	private static final int EXIT_DELAY_MILLIS = 1000;

	private E4Commands() {
	}

	static JsonObject execute(String wanted, Map<String, String> parameters, boolean dryRun, boolean allowExit,
			ExecutionRecorder recorder) {
		long started = System.nanoTime();
		IEclipseContext context = Workbenches.applicationContext();
		CommandManager manager = context == null ? null : context.get(CommandManager.class);
		// the handler service of the active window's leaf, as a key binding uses: a handler that injects the Shell finds it there
		IEclipseContext leaf = context == null ? null : executionContext(context);
		if (leaf == null) {
			leaf = context;
		}
		EHandlerService handlers = leaf == null ? null : leaf.get(EHandlerService.class);
		JsonObject answer = new JsonObject().put("executed", Boolean.FALSE).put("id", wanted) //$NON-NLS-1$ //$NON-NLS-2$
				.put("workbench", "e4"); //$NON-NLS-1$ //$NON-NLS-2$
		if (manager == null || handlers == null) {
			return recorder.reportInto(answer.put("reason", "The application has no command manager or handler service.")); //$NON-NLS-1$ //$NON-NLS-2$
		}
		List<Command> matches = match(manager, wanted);
		if (matches.size() != 1) {
			List<String> ids = matches.stream().map(Command::getId).limit(20).toList();
			return recorder.reportInto(answer.put("reason", matches.isEmpty() //$NON-NLS-1$
					? "No command of this application matches '%s'.".formatted(wanted) //$NON-NLS-1$
					: "'%s' matches %d commands (%s); name one by id.".formatted(wanted, //$NON-NLS-1$
							Integer.valueOf(matches.size()), String.join(", ", ids)))); //$NON-NLS-1$
		}
		Command command = matches.get(0);
		answer.put("id", command.getId()).put("name", CommandTools.nameOf(command)); //$NON-NLS-1$ //$NON-NLS-2$
		String refusal = CommandTools.refusalFor(command.getId(), allowExit, false);
		if (refusal != null) {
			return recorder.reportInto(answer.put("reason", refusal)); //$NON-NLS-1$
		}
		ParameterizedCommand parameterized;
		try {
			parameterized = ParameterizedCommand.generateCommand(command, parameters);
		} catch (RuntimeException e) {
			parameterized = null;
		}
		if (parameterized == null) {
			return recorder.reportInto(answer.put("reason", "The command could not be built with these parameters.")); //$NON-NLS-1$ //$NON-NLS-2$
		}
		boolean enabled = handlers.canExecute(parameterized);
		answer.put("handled", Boolean.valueOf(command.isHandled())).put("enabled", Boolean.valueOf(enabled)); //$NON-NLS-1$ //$NON-NLS-2$
		if (dryRun) {
			return recorder.reportInto(answer.put("dryRun", Boolean.TRUE).put("note", "Nothing was executed.") //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
					.put("elapsedMillis", CommandTools.elapsed(started))); //$NON-NLS-1$
		}
		if (!enabled) {
			return recorder.reportInto(answer.put("reason", //$NON-NLS-1$
					"No enabled handler is active for this command in the active part's context; activate the part it needs and try again.")); //$NON-NLS-1$
		}
		if (CommandTools.EXIT.equals(command.getId())) {
			// the handler ends the application and this server, so the answer goes out first
			ParameterizedCommand exit = parameterized;
			UiThread.later(Workbenches.display(), EXIT_DELAY_MILLIS, () -> handlers.executeHandler(exit));
			return answer.put("executed", Boolean.FALSE).put("exitRequested", Boolean.TRUE) //$NON-NLS-1$ //$NON-NLS-2$
					.put("inMillis", Integer.valueOf(EXIT_DELAY_MILLIS)) //$NON-NLS-1$
					.put("note", "The answer reports what was requested, not the outcome. A confirmation the application asks opens after this answer; read it with eclipse_list_ui_targets and answer it with eclipse_dismiss_dialog."); //$NON-NLS-1$ //$NON-NLS-2$
		}
		command.addExecutionListener(recorder);
		IEclipseContext staticContext = EclipseContextFactory.create();
		try {
			Object returnValue = handlers.executeHandler(parameterized, staticContext);
			if (staticContext.get(HANDLER_EXCEPTION) instanceof Exception failure) {
				Throwable cause = failure.getCause() == null ? failure : failure.getCause();
				answer.put("reason", "The command did not run: " //$NON-NLS-1$ //$NON-NLS-2$
						+ (cause.getMessage() == null ? cause.toString() : cause.getMessage()));
			} else {
				answer.put("executed", Boolean.TRUE); //$NON-NLS-1$
				if (returnValue != null) {
					answer.put("returnValue", CommandTools.cap(String.valueOf(returnValue))); //$NON-NLS-1$
				}
			}
		} finally {
			staticContext.dispose();
			command.removeExecutionListener(recorder);
		}
		return recorder.reportInto(answer.put("elapsedMillis", CommandTools.elapsed(started))); //$NON-NLS-1$
	}

	/** The active leaf of the window the menus act on; the application's own context has no Shell. */
	private static IEclipseContext executionContext(IEclipseContext application) {
		MWindow window = Workbenches.e4ActiveWindow();
		IEclipseContext windowContext = window == null ? null : window.getContext();
		return windowContext == null ? application.getActiveLeaf() : windowContext.getActiveLeaf();
	}

	/** By id, then by name, then by a part of either, as the IDE's lookup does. */
	private static List<Command> match(CommandManager manager, String wanted) {
		if (manager.getDefinedCommandIds().contains(wanted)) {
			return List.of(manager.getCommand(wanted));
		}
		String label = wanted.strip().toLowerCase(Locale.ROOT);
		List<Command> exact = new ArrayList<>();
		List<Command> partial = new ArrayList<>();
		for (Command command : manager.getDefinedCommands()) {
			try {
				String name = command.getName().toLowerCase(Locale.ROOT);
				if (name.equals(label)) {
					exact.add(command);
				} else if (name.contains(label) || command.getId().toLowerCase(Locale.ROOT).contains(label)) {
					partial.add(command);
				}
			} catch (NotDefinedException _) {
				// undefined meanwhile, so not a match
			}
		}
		return exact.isEmpty() ? partial : exact;
	}
}
