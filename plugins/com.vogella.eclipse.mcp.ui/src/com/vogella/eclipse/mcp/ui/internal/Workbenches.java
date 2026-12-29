package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.e4.core.contexts.IEclipseContext;
import org.eclipse.e4.ui.model.application.MApplication;
import org.eclipse.e4.ui.model.application.ui.basic.MPart;
import org.eclipse.e4.ui.model.application.ui.basic.MWindow;
import org.eclipse.e4.ui.workbench.IWorkbench;
import org.eclipse.e4.ui.workbench.modeling.EModelService;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PlatformUI;
import org.osgi.framework.BundleContext;
import org.osgi.framework.FrameworkUtil;
import org.osgi.framework.ServiceReference;

/**
 * The running workbench, whether it is the IDE's 3.x workbench or a pure E4 application's.
 * <p>
 * {@link PlatformUI} only knows the 3.x workbench, so an E4 RCP application has a Display, windows and parts while
 * {@code PlatformUI.isWorkbenchRunning()} answers false. The E4 workbench registers itself as an OSGi service, and
 * its application model is what the SWT and model tools need.
 */
public final class Workbenches {

	/** The refusal of a tool that needs the IDE's workbench when only an E4 one is running. */
	static final String NEEDS_IDE = "This tool needs the Eclipse IDE workbench (org.eclipse.ui), and this application runs a pure E4 workbench. The widget, screenshot, keyboard, menu, dialog and part tools work there; the ones built on editors, views, perspectives and the command list do not.";

	/** The refusal of a tool that needs a workbench while the application still shows a dialog before starting it. */
	static final String NOT_STARTED = "This tool needs the workbench, which the application has not started yet: it shows a dialog first. The widget, screenshot, keyboard and dialog tools work there.";

	/** The refusal in an application with the 3.x workbench but without the text editor bundle. */
	private static final String NEEDS_TEXT_EDITOR = "This tool needs the text editor bundle org.eclipse.ui.workbench.texteditor, which this application does not have.";

	private Workbenches() {
	}

	/** Whether the IDE's 3.x workbench is running. */
	static boolean ide() {
		if (withoutWorkbenchBundle) {
			return false;
		}
		try {
			return PlatformUI.isWorkbenchRunning();
		} catch (NoClassDefFoundError e) {
			// another missing class may only fail this once
			withoutWorkbenchBundle = missesClassFrom("org/eclipse/ui/", e);
			return false;
		}
	}

	/** Set once org.eclipse.ui proved to be missing, which a pure E4 application can do without. */
	private static volatile boolean withoutWorkbenchBundle;

	/** Whether there is a Display to work with: a workbench's, or that of a dialog shown before the workbench starts. */
	public static boolean running() {
		return display() != null;
	}

	private static volatile Display knownDisplay;

	/** The Display behind {@link #running()}, or null. */
	public static Display display() {
		if (ide()) {
			return PlatformUI.getWorkbench().getDisplay();
		}
		Display known = knownDisplay;
		if (known != null && !known.isDisposed()) {
			return known;
		}
		for (Shell shell : e4WindowShells()) {
			if (!shell.isDisposed()) {
				knownDisplay = shell.getDisplay();
				return knownDisplay;
			}
		}
		// remembered, so that the tools do not lose it between two dialogs
		knownDisplay = EarlyDisplay.find();
		return knownDisplay;
	}

	/** Why nothing ran: no workbench at all, one that has not started, or only one that is not the IDE's. */
	public static String noIde() {
		if (!running()) {
			return UiThread.NO_WORKBENCH;
		}
		// E4 registers its workbench before it asks about a workspace in use, so only a window means it has started
		return e4WindowShells().isEmpty() ? NOT_STARTED : NEEDS_IDE;
	}

	/** The failure message for an exception, naming the missing IDE workbench rather than printing its exception. */
	public static String describe(Throwable e) {
		if (!ide() && (e instanceof IllegalStateException && fromPlatformUi(e) || missesClassFrom("org/eclipse/ui/", e))) {
			return noIde();
		}
		if (missesClassFrom("org/eclipse/ui/texteditor/", e)) {
			return NEEDS_TEXT_EDITOR;
		}
		return isRefusal(e) ? e.getMessage() : "The request failed: " + e;
	}

	/** Whether a tool threw it to say why it will not act, so its message is the whole answer. */
	private static boolean isRefusal(Throwable e) {
		StackTraceElement[] stack = e.getStackTrace();
		return e.getClass() == IllegalStateException.class && e.getMessage() != null && e.getCause() == null
				&& stack.length > 0 && stack[0].getClassName().startsWith("com.vogella.eclipse.mcp.");
	}

	/** Whether a tool failed because a class below this package path is missing. */
	private static boolean missesClassFrom(String path, Throwable e) {
		return e instanceof NoClassDefFoundError && e.getMessage() != null && e.getMessage().startsWith(path);
	}

	/** Whether PlatformUI threw it, since a tool's own IllegalStateException carries its own explanation. */
	private static boolean fromPlatformUi(Throwable e) {
		for (StackTraceElement frame : e.getStackTrace()) {
			if ("org.eclipse.ui.PlatformUI".equals(frame.getClassName())) {
				return true;
			}
		}
		return false;
	}

	/** The shells of the workbench windows, the IDE's or the E4 application's. */
	static List<Shell> windowShells() {
		if (ide()) {
			List<Shell> shells = new ArrayList<>();
			for (IWorkbenchWindow window : PlatformUI.getWorkbench().getWorkbenchWindows()) {
				shells.add(window.getShell());
			}
			return shells;
		}
		return e4WindowShells();
	}

	/** The active workbench window's shell, or null. */
	static Shell activeWindowShell() {
		if (ide()) {
			IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
			return window == null ? null : window.getShell();
		}
		if (e4ActiveWindow() instanceof MWindow window && window.getWidget() instanceof Shell shell) {
			return shell;
		}
		List<Shell> shells = e4WindowShells();
		return shells.isEmpty() ? null : shells.get(0);
	}

	/** The selected window of an E4 application, or else the first with a live shell; null if there is none. */
	static MWindow e4ActiveWindow() {
		MApplication application = e4Application();
		if (application == null) {
			return null;
		}
		MWindow selected = application.getSelectedElement();
		if (selected != null && selected.getWidget() instanceof Shell shell && !shell.isDisposed()) {
			return selected;
		}
		for (MWindow window : application.getChildren()) {
			if (window.getWidget() instanceof Shell shell && !shell.isDisposed()) {
				return window;
			}
		}
		return null;
	}

	/** The application context, which the IDE's workbench and an E4 application both have, or null. */
	static IEclipseContext applicationContext() {
		MApplication application = e4Application();
		return application == null ? null : application.getContext();
	}

	/** The rendered parts of an E4 application model, empty under the IDE's workbench. */
	static List<MPart> e4Parts() {
		MApplication application = ide() ? null : e4Application();
		if (application == null) {
			return List.of();
		}
		EModelService models = application.getContext().get(EModelService.class);
		if (models == null) {
			return List.of();
		}
		List<MPart> parts = new ArrayList<>();
		for (MPart part : models.findElements(application, null, MPart.class)) {
			if (part.getWidget() instanceof Control) {
				parts.add(part);
			}
		}
		return parts;
	}

	/** The control of the rendered E4 part the argument names, or null, also for a blank argument. */
	static Control e4Part(String argument) {
		var chosen = argument == null || argument.isBlank() ? null : e4PartOrActive(argument);
		return chosen == null ? null : chosen.ref();
	}

	/** The rendered E4 part the argument names, the active one for null or blank; null if there is none, and refused when a qualified argument matches nothing. */
	static PartAddress.Candidate<Control> e4PartOrActive(String argument) {
		var candidates = e4Candidates();
		if (argument == null || argument.isBlank()) {
			return candidates.stream().filter(PartAddress.Candidate::active).findFirst().orElse(null);
		}
		var chosen = PartAddress.choose(candidates, argument);
		if (chosen == null && PartAddress.parse(argument).qualifier() != null) {
			throw new IllegalStateException(PartAddress.refusal(argument, candidates));
		}
		return chosen;
	}

	/** The rendered E4 parts as address candidates; E4 parts have no editor input, so no path. */
	static List<PartAddress.Candidate<Control>> e4Candidates() {
		List<PartAddress.Candidate<Control>> candidates = new ArrayList<>();
		MPart active = activeE4Part();
		for (MPart part : e4Parts()) {
			if (part.getWidget() instanceof Control control && !control.isDisposed()) {
				// a part created in code can lack an element id, and is then addressed by its label
				String label = part.getLocalizedLabel();
				String id = hasText(part.getElementId()) ? part.getElementId() : hasText(label) ? label : "unnamed part";
				candidates.add(new PartAddress.Candidate<>(control, id, label, null,
						part == active, control.isVisible()));
			}
		}
		return candidates;
	}

	private static boolean hasText(String text) {
		return text != null && !text.isBlank();
	}

	private static MPart activeE4Part() {
		MApplication application = ide() ? null : e4Application();
		var leaf = application == null ? null : application.getContext().getActiveLeaf();
		return leaf != null && leaf.get(MPart.class) instanceof MPart part ? part : null;
	}

	private static List<Shell> e4WindowShells() {
		MApplication application = e4Application();
		List<Shell> shells = new ArrayList<>();
		if (application != null) {
			for (MWindow window : application.getChildren()) {
				collect(window, shells);
			}
		}
		return shells;
	}

	private static void collect(MWindow window, List<Shell> shells) {
		if (window.getWidget() instanceof Shell shell && !shell.isDisposed()) {
			shells.add(shell);
		}
		for (MWindow child : window.getWindows()) {
			collect(child, shells);
		}
	}

	private static MApplication e4Application() {
		BundleContext context = FrameworkUtil.getBundle(Workbenches.class).getBundleContext();
		if (context == null) {
			return null;
		}
		ServiceReference<IWorkbench> reference = context.getServiceReference(IWorkbench.class);
		if (reference == null) {
			return null;
		}
		IWorkbench workbench = context.getService(reference);
		try {
			return workbench == null ? null : workbench.getApplication();
		} finally {
			context.ungetService(reference);
		}
	}
}
