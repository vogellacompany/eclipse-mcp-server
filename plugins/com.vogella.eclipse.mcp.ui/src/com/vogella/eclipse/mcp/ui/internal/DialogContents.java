package com.vogella.eclipse.mcp.ui.internal;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.eclipse.jface.viewers.ILabelProvider;
import org.eclipse.jface.viewers.ITreeContentProvider;
import org.eclipse.jface.viewers.TreeViewer;
import org.eclipse.swt.SWT;
import org.eclipse.swt.SWTException;
import org.eclipse.swt.custom.CLabel;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Link;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;

import com.vogella.eclipse.mcp.core.LaunchDialogs;

/**
 * Reads the open dialogs with what they say, collapsed tree rows included.
 */
public final class DialogContents {

	private static final long ANSWER_MILLIS = 1_000;

	private static final int MAX_DEPTH = 5;

	private static final int MAX_ROWS = 1_000;

	private DialogContents() {
	}

	static final LaunchDialogs.Probe PROBE = maxDetails -> {
		if (!Workbenches.running()) {
			return null;
		}
		CompletableFuture<List<LaunchDialogs.Dialog>> pending = new CompletableFuture<>();
		try {
			Display display = Workbenches.display();
			UiThread.exec(() -> {
				if (pending.isDone()) {
					return;
				}
				try {
					pending.complete(read(display, maxDetails));
				} catch (Throwable e) {
					pending.completeExceptionally(e);
				}
			});
			return pending.get(ANSWER_MILLIS, TimeUnit.MILLISECONDS);
		} catch (TimeoutException e) {
			pending.cancel(false);
			return null;
		} catch (InterruptedException e) {
			pending.cancel(false);
			Thread.currentThread().interrupt();
			return null;
		} catch (ExecutionException | SWTException e) {
			throw new IllegalStateException(e);
		}
	};

	/** The visible dialogs of the display, progress dialogs aside; call on the UI thread. */
	public static List<LaunchDialogs.Dialog> read(Display display, int maxDetails) {
		List<LaunchDialogs.Dialog> dialogs = new ArrayList<>();
		for (Shell shell : display.getShells()) {
			if (shell.isDisposed() || !shell.isVisible() || Shells.isWorkbench(shell) || !Shells.isDialog(shell)
					|| shell.getData() instanceof org.eclipse.jface.dialogs.ProgressMonitorDialog) {
				continue;
			}
			Lines rows = new Lines(maxDetails);
			Lines messages = new Lines(maxDetails);
			List<String> buttons = new ArrayList<>();
			if (maxDetails > 0) {
				collect(shell, shell, rows, messages, buttons);
				messages.kept.forEach(rows::add);
				rows.total += messages.total - messages.kept.size();
			}
			dialogs.add(new LaunchDialogs.Dialog(shell, shell.getText(), Shells.isModal(shell), buttons, rows.kept,
					rows.total));
		}
		for (NativeDialogs.Dialog dialog : NativeDialogs.list(display)) {
			dialogs.add(new LaunchDialogs.Dialog(Long.valueOf(dialog.handle()), dialog.title(), true,
					List.copyOf(dialog.buttons().keySet()), List.of(), 0));
		}
		return dialogs;
	}

	private static final class Lines {
		private final int max;
		private final List<String> kept = new ArrayList<>();
		private int total;

		Lines(int max) {
			this.max = max;
		}

		void add(String line) {
			total++;
			if (kept.size() < max) {
				kept.add(line);
			}
		}
	}

	private static void collect(Shell shell, Composite parent, Lines rows, Lines messages, List<String> buttons) {
		for (Control child : parent.getChildren()) {
			if (!child.getVisible()) {
				continue;
			}
			if (child instanceof Tree tree) {
				TreeViewer viewer = viewerOf(shell.getData(), tree);
				if (viewer != null && viewer.getContentProvider() instanceof ITreeContentProvider content
						&& viewer.getLabelProvider() instanceof ILabelProvider labels) {
					for (Object element : content.getElements(viewer.getInput())) {
						walk(content, labels, element, "", 1, rows); //$NON-NLS-1$
					}
				} else {
					walk(tree.getItems(), "", rows); //$NON-NLS-1$
				}
			} else if (child instanceof Table table) {
				for (TableItem item : table.getItems()) {
					add(rows, item.getText());
				}
			} else if (child instanceof Button button) {
				if ((button.getStyle() & SWT.PUSH) != 0 && !button.getText().isBlank()) {
					buttons.add(DismissDialogTool.label(button));
				}
			} else if (child instanceof Label label) {
				add(messages, label.getText());
			} else if (child instanceof CLabel label) {
				add(messages, label.getText());
			} else if (child instanceof Link link) {
				add(messages, link.getText());
			} else if (child instanceof Composite composite) {
				collect(shell, composite, rows, messages, buttons);
			}
		}
	}

	/** The viewer of the tree, taken from the fields of the JFace window, since SWT only holds expanded rows. */
	private static TreeViewer viewerOf(Object window, Tree tree) {
		for (Class<?> type = window == null ? null : window.getClass(); type != null; type = type.getSuperclass()) {
			for (Field field : type.getDeclaredFields()) {
				if (TreeViewer.class.isAssignableFrom(field.getType())) {
					try {
						field.setAccessible(true);
						if (field.get(window) instanceof TreeViewer viewer && viewer.getTree() == tree) {
							return viewer;
						}
					} catch (ReflectiveOperationException | RuntimeException e) {
						// the populated rows are read instead
					}
				}
			}
		}
		return null;
	}

	/** One line per leaf, carrying the path to it. */
	private static void walk(ITreeContentProvider content, ILabelProvider labels, Object element, String path,
			int depth, Lines rows) {
		if (rows.total >= MAX_ROWS) {
			return;
		}
		String line = join(path, labels.getText(element));
		Object[] children = depth < MAX_DEPTH && content.hasChildren(element) ? content.getChildren(element) : null;
		if (children == null || children.length == 0) {
			add(rows, line);
			return;
		}
		for (Object child : children) {
			walk(content, labels, child, line, depth + 1, rows);
		}
	}

	private static void walk(TreeItem[] items, String path, Lines rows) {
		for (TreeItem item : items) {
			String line = join(path, item.getText());
			if (item.getItemCount() == 0 || !item.getExpanded()) {
				add(rows, line);
			} else {
				walk(item.getItems(), line, rows);
			}
		}
	}

	private static String join(String path, String text) {
		return path.isEmpty() ? String.valueOf(text) : path + " > " + text; //$NON-NLS-1$
	}

	private static void add(Lines lines, String text) {
		if (text != null && !text.isBlank()) {
			lines.add(text.strip());
		}
	}
}
