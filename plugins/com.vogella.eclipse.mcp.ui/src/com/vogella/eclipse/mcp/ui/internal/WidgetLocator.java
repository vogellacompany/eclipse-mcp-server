package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.CTabItem;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Item;
import org.eclipse.swt.widgets.TabItem;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.ToolItem;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeColumn;
import org.eclipse.swt.widgets.TreeItem;
import org.eclipse.swt.widgets.Widget;

import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Finds the one visible widget a text names and the path that addresses it, expanding tree nodes along a row's label path.
 */
public final class WidgetLocator {

	/** What the calling tool can act on. */
	public enum Target {
		PRESSABLE("button, tool item, column header or row"), TAB("tab item"), TREE_ROW("tree row"); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$

		private final String description;

		Target(String description) {
			this.description = description;
		}
	}

	/** The widget found, or with a {@code null} widget the reason and the candidates. */
	public record Located(Widget widget, String path, String reason, List<String> expanded, JsonArray candidates,
			int total) {

		/** Adds the resolved path, or the candidates, and the rows expanded on the way. */
		public JsonObject describe(JsonObject answer) {
			if (widget != null) {
				answer.put("path", path); //$NON-NLS-1$
			} else {
				answer.put("reason", reason).put("candidates", candidates).put("total", Integer.valueOf(total)) //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
						.put("truncated", Boolean.valueOf(total > candidates.size())); //$NON-NLS-1$
			}
			if (!expanded.isEmpty()) {
				JsonArray rows = new JsonArray();
				expanded.forEach(rows::add);
				answer.put("expandedOnTheWay", rows); //$NON-NLS-1$
			}
			return answer;
		}
	}

	/** A match, or where a label path forked into several rows. */
	private record Hit(Widget widget, String path, boolean exact, List<Hit> forks) {
	}

	private static final int MAX_CANDIDATES = 20;

	private static final Pattern SEPARATOR = Pattern.compile("(?<!\\\\)/"); //$NON-NLS-1$

	private final Target target;
	private final String text;
	private final List<String> labels = new ArrayList<>();
	private final List<Hit> hits = new ArrayList<>();
	private final List<String> expanded = new ArrayList<>();

	private WidgetLocator(Target target, String find) {
		this.target = target;
		this.text = unescape(find.strip());
		for (String label : SEPARATOR.split(find.strip())) {
			if (!label.isBlank()) {
				labels.add(unescape(label.strip()));
			}
		}
	}

	/** Searches below {@code scope}, a widget path under {@code root}, or the whole root when it is {@code null}. */
	public static Located locate(Control root, String scope, String find, Target target) {
		Widget start = WidgetTools.resolve(root, scope);
		if (start == null) {
			return new Located(null, null, "The path '%s' does not resolve under this part or shell.".formatted(scope), //$NON-NLS-1$
					List.of(), new JsonArray(), 0);
		}
		WidgetLocator locator = new WidgetLocator(target, find);
		String base = scope == null || "/".equals(scope.strip()) ? "" : scope.strip(); //$NON-NLS-1$ //$NON-NLS-2$
		if (start instanceof TreeItem row) {
			if (target != Target.TAB && !locator.labels.isEmpty() && row.getParent().isVisible()
					&& locator.expand(row, base)) {
				locator.rows(row.getItems(), base, 0, true);
			}
		} else {
			locator.walk(start, base);
		}
		return locator.result(find);
	}

	private Located result(String find) {
		boolean exact = hits.stream().anyMatch(Hit::exact);
		List<Hit> best = hits.stream().filter(hit -> hit.exact() == exact).toList();
		if (best.size() == 1 && best.get(0).forks() == null && !best.get(0).widget().isDisposed()) {
			return new Located(best.get(0).widget(), best.get(0).path(), null, expanded, new JsonArray(), 1);
		}
		List<Hit> candidates = new ArrayList<>();
		for (Hit hit : best) {
			candidates.addAll(hit.forks() == null ? List.of(hit) : hit.forks());
		}
		candidates.removeIf(hit -> hit.widget().isDisposed());
		JsonArray listed = new JsonArray();
		for (Hit hit : candidates.subList(0, Math.min(candidates.size(), MAX_CANDIDATES))) {
			listed.add(new JsonObject().put("path", hit.path()) //$NON-NLS-1$
					.put("widget", hit.widget().getClass().getSimpleName()) //$NON-NLS-1$
					.put("text", name(hit.widget()))); //$NON-NLS-1$
		}
		String reason = candidates.isEmpty()
				? "No visible %s matches '%s'. A tree row is named by its label path from the top level; rows a viewer loads in the background may only be there on a second call." //$NON-NLS-1$
						.formatted(target.description, find)
				: "'%s' is ambiguous; pass one candidate's path, or a path to search below.".formatted(find); //$NON-NLS-1$
		return new Located(null, null, reason, expanded, listed, candidates.size());
	}

	private void walk(Widget widget, String path) {
		if (widget.isDisposed() || widget instanceof Control control && !control.isVisible()) {
			return;
		}
		offer(widget, path);
		if (widget instanceof Tree tree) {
			if (target != Target.TAB && !labels.isEmpty()) {
				rows(tree.getItems(), path, 0, true);
			}
		} else if (widget instanceof Table table && target == Target.PRESSABLE) {
			TableItem[] rows = table.getItems();
			for (int i = 0; i < rows.length; i++) {
				if (!WaitCondition.WidgetCondition.unmaterialized(rows[i])) {
					Boolean match = match(text, rows[i].getText());
					if (match != null) {
						hits.add(new Hit(rows[i], join(path, "r" + i), match.booleanValue(), null)); //$NON-NLS-1$
					}
				}
			}
		}
		if (widget.isDisposed()) {
			return;
		}
		boolean headerless = widget instanceof Tree tree && !tree.getHeaderVisible()
				|| widget instanceof Table table && !table.getHeaderVisible();
		if (!headerless) {
			Widget[] items = WidgetTools.itemsOf(widget);
			for (int i = 0; i < items.length; i++) {
				offer(items[i], join(path, "i" + i)); //$NON-NLS-1$
			}
		}
		if (widget instanceof Composite composite && !composite.isDisposed()) {
			Control[] children = composite.getChildren();
			for (int i = 0; i < children.length; i++) {
				walk(children[i], join(path, String.valueOf(i)));
			}
		}
	}

	private void offer(Widget widget, String path) {
		boolean wanted = switch (target) {
		case PRESSABLE -> widget instanceof Button || widget instanceof ToolItem || widget instanceof TableColumn
				|| widget instanceof TreeColumn;
		case TAB -> widget instanceof CTabItem || widget instanceof TabItem;
		case TREE_ROW -> false;
		};
		if (!wanted || widget.isDisposed()) {
			return;
		}
		String label = widget instanceof Button button ? button.getText() : ((Item) widget).getText();
		String tip = widget instanceof ToolItem item ? item.getToolTipText() : null;
		Boolean match = match(text, label, strip(label), tip, strip(tip));
		if (match != null) {
			hits.add(new Hit(widget, path, match.booleanValue(), null));
		}
	}

	private void rows(TreeItem[] rows, String path, int depth, boolean exactSoFar) {
		List<Hit> exact = new ArrayList<>();
		List<Hit> partial = new ArrayList<>();
		for (int i = 0; i < rows.length; i++) {
			if (rows[i].isDisposed() || WaitCondition.WidgetCondition.unmaterialized(rows[i])) {
				continue;
			}
			Boolean match = match(labels.get(depth), rows[i].getText());
			if (match != null) {
				(match.booleanValue() ? exact : partial)
						.add(new Hit(rows[i], join(path, "r" + i), exactSoFar && match.booleanValue(), null)); //$NON-NLS-1$
			}
		}
		List<Hit> best = exact.isEmpty() ? partial : exact;
		if (depth == labels.size() - 1) {
			hits.addAll(best);
		} else if (best.size() > 1) {
			hits.add(new Hit(null, null, best.get(0).exact(), best));
		} else if (best.size() == 1 && expand((TreeItem) best.get(0).widget(), best.get(0).path())) {
			rows(((TreeItem) best.get(0).widget()).getItems(), best.get(0).path(), depth + 1, best.get(0).exact());
		}
	}

	/** Opens a collapsed row as eclipse_expand_row does; false when its children cannot be reached. */
	private boolean expand(TreeItem row, String path) {
		Tree tree = row.getParent();
		if (row.getExpanded() || row.getItemCount() == 0) {
			return true;
		}
		if (!tree.isEnabled()) {
			return false;
		}
		Event event = new Event();
		event.item = row;
		// before the flag: a lazy viewer creates the children in this listener
		tree.notifyListeners(SWT.Expand, event);
		if (row.isDisposed()) {
			return false;
		}
		row.setExpanded(true);
		expanded.add(path);
		return true;
	}

	/** TRUE for an exact match, FALSE for a partial one, both ignoring case, and null for none. */
	private static Boolean match(String wanted, String... texts) {
		String needle = wanted.toLowerCase(Locale.ROOT);
		Boolean found = null;
		for (String candidate : texts) {
			if (candidate == null || needle.isEmpty()) {
				continue;
			}
			String value = candidate.strip().toLowerCase(Locale.ROOT);
			if (value.equals(needle)) {
				return Boolean.TRUE;
			}
			if (value.contains(needle)) {
				found = Boolean.FALSE;
			}
		}
		return found;
	}

	private static String name(Widget widget) {
		String text = widget instanceof Button button ? button.getText() : ((Item) widget).getText();
		return text.isEmpty() && widget instanceof ToolItem item ? item.getToolTipText() : text;
	}

	private static String strip(String text) {
		return text == null ? null : WaitCondition.WidgetCondition.MNEMONIC.matcher(text).replaceAll("$1"); //$NON-NLS-1$
	}

	private static String unescape(String text) {
		return text.replace("\\/", "/"); //$NON-NLS-1$ //$NON-NLS-2$
	}

	private static String join(String path, String segment) {
		return path.isEmpty() ? segment : path + "/" + segment; //$NON-NLS-1$
	}
}
