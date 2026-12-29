package com.vogella.eclipse.mcp.ui.internal;

import java.lang.reflect.Method;

import org.eclipse.e4.ui.model.application.ui.advanced.MPlaceholder;
import org.eclipse.e4.ui.model.application.ui.basic.MPart;
import org.eclipse.e4.ui.model.application.ui.basic.MPartStack;
import org.eclipse.e4.ui.model.application.ui.menu.MMenu;
import org.eclipse.e4.ui.model.application.ui.menu.MToolItem;
import org.eclipse.e4.ui.workbench.IPresentationEngine;
import org.eclipse.e4.ui.workbench.modeling.EPartService;
import org.eclipse.jface.action.ActionContributionItem;
import org.eclipse.jface.action.IMenuCreator;
import org.eclipse.jface.action.IMenuListener2;
import org.eclipse.jface.action.IMenuManager;
import org.eclipse.jface.action.MenuManager;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Listener;
import org.eclipse.swt.widgets.Menu;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.ToolBar;
import org.eclipse.swt.widgets.ToolItem;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.menus.CommandContributionItem;
import org.eclipse.ui.menus.IMenuService;

import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Builds the menu a tool item drops down without opening it.
 * <p>
 * The listener behind the arrow opens the menu and waits until it is closed, so
 * the menu is taken from the contribution that listener would ask.
 */
public final class DropDownMenu {

	/** The tag of a view menu in the model, which is also the key of its ToolBar in the part stack. */
	private static final String VIEW_MENU = "ViewMenu";

	/** On a part's control, the view menu that is disposed with it. */
	private static final String OWNED_MENU = "com.vogella.eclipse.mcp.viewMenu";

	private DropDownMenu() {
	}

	/** The menu of the tool item with this text or tool tip, or null with the reason in {@code result}. */
	static Menu locate(String partId, String text, String scope, JsonObject result) {
		Control root;
		if (partId == null || partId.isBlank()) {
			root = Workbenches.activeWindowShell();
			if (root == null) {
				root = Workbenches.windowShells().stream().findFirst().orElse(null);
			}
			if (root == null) {
				result.put("reason", "There is no workbench window.");
				return null;
			}
		} else {
			Control part = WidgetTools.rootOf(partId, null, false);
			if (part == null) {
				result.put("reason", "No open part '%s'. eclipse_list_ui_targets lists the open parts.".formatted(partId));
				return null;
			}
			if (!part.isVisible()) {
				// the stack shows the tool items of its front part only
				result.put("reason", "The part '%s' is not visible, so its tool items are not there; bring it to the front first."
						.formatted(partId));
				return null;
			}
			result.put("part", partId);
			activate(part);
			root = ScreenshotTools.Capture.stackOf(part);
			if (scope == null && "View Menu".equalsIgnoreCase(text.strip()) && root.getData(VIEW_MENU) instanceof ToolBar bar) {
				// by its role, since the tool tip is translated and a part can set its own
				if (!bar.isVisible() || bar.getItemCount() == 0) {
					result.put("reason", "The part '%s' has no view menu.".formatted(partId));
					return null;
				}
				return of(bar.getItem(0), result);
			}
		}
		WidgetLocator.Located found = WidgetLocator.locate(root, scope, text, WidgetLocator.Target.TOOL_ITEM);
		if (found.widget() instanceof ToolItem item) {
			activate(item.getParent());
			if (item.isDisposed()) {
				result.put("reason", "Activating the part of the tool item '%s' replaced its tool bar; try again.".formatted(text));
				return null;
			}
			return of(item, result);
		}
		found.describe(result);
		return null;
	}

	/** Activates the part around the control as a click on its tool item does, since entries can depend on the active part. */
	private static void activate(Control control) {
		for (Control current = control; current != null; current = current.getParent()) {
			Object model = current.getData("modelElement");
			if (model instanceof MPartStack stack) {
				// the tool items of a view sit in its stack, beside the part
				model = stack.getSelectedElement() instanceof MPlaceholder shared ? shared.getRef() : stack.getSelectedElement();
			}
			if (model instanceof MPart part) {
				EPartService parts = part.getContext() == null ? null : part.getContext().get(EPartService.class);
				if (parts != null && parts.getActivePart() != part) {
					parts.activate(part, true);
				}
				return;
			}
		}
	}

	private static Menu of(ToolItem item, JsonObject result) {
		String name = item.getText().isEmpty() ? item.getToolTipText() : item.getText();
		result.put("toolItem", name);
		if (!item.isEnabled() || !item.getParent().isEnabled()) {
			result.put("reason", "The tool item '%s' is disabled.".formatted(name));
			return null;
		}
		Menu menu = of(item);
		if (menu == null) {
			result.put("reason", "The tool item '%s' names no drop-down menu; one that its own listener builds can only be opened on screen."
					.formatted(name));
		}
		return menu;
	}

	/** The menu this tool item would drop down, or null when it has none that can be built without opening it. */
	public static Menu of(ToolItem item) {
		if (VIEW_MENU.equals(item.getParent().getData()) && item.getData("thePart") instanceof MPart part) {
			return viewMenu(part);
		}
		Object contribution = item.getData();
		if (contribution instanceof ActionContributionItem action) {
			IMenuCreator creator = action.getAction().getMenuCreator();
			if (creator == null && action.getAction() instanceof IMenuCreator own) {
				// such as Open Console, which shows its menu from its run method
				creator = own;
			} else if (creator != null) {
				markCreatorUsed(action);
			}
			return creator == null ? null : creator.getMenu(item.getParent());
		}
		if (item.getData("modelElement") instanceof MToolItem model && model.getMenu() != null) {
			return modelMenu(contribution, model.getMenu(), item);
		}
		if (Workbenches.ide() && contribution instanceof CommandContributionItem command
				&& (item.getStyle() & SWT.DROP_DOWN) != 0) {
			return commandMenu(command, item);
		}
		return null;
	}

	/** JFace disposes a creator with its item only once the item itself has asked it for a menu. */
	private static void markCreatorUsed(ActionContributionItem action) {
		try {
			var called = ActionContributionItem.class.getDeclaredField("menuCreatorCalled");
			called.setAccessible(true);
			called.setBoolean(action, true);
		} catch (ReflectiveOperationException | RuntimeException e) {
			// the menu then lives as long as its window
		}
	}

	/** Renders the view menu as the stack renderer does. */
	private static Menu viewMenu(MPart part) {
		MMenu model = part.getMenus().stream().filter(menu -> menu.getTags().contains(VIEW_MENU)).findFirst().orElse(null);
		if (model == null || !model.isToBeRendered() || !(part.getWidget() instanceof Control control)) {
			return null;
		}
		Shell shell = control.getShell();
		IPresentationEngine engine = part.getContext().get(IPresentationEngine.class);
		if (engine == null || !(engine.createGui(model, shell, part.getContext()) instanceof Menu menu)) {
			return null;
		}
		if (!(menu.getData() instanceof MenuManager)) {
			disposeAfterHide(menu);
		} else if (control.getData(OWNED_MENU) != menu) {
			control.setData(OWNED_MENU, menu);
			control.addDisposeListener(event -> menu.dispose());
		}
		return menu;
	}

	/** The contribution's own way to its menu, which also covers the drop-downs of 3.x actions. */
	private static Menu modelMenu(Object contribution, MMenu model, ToolItem item) {
		for (Class<?> type = contribution == null ? null : contribution.getClass(); type != null; type = type.getSuperclass()) {
			try {
				Method getMenu = type.getDeclaredMethod("getMenu", MMenu.class, ToolItem.class);
				getMenu.setAccessible(true);
				return (Menu) getMenu.invoke(contribution, model, item);
			} catch (NoSuchMethodException e) {
				// declared further up
			} catch (ReflectiveOperationException | RuntimeException e) {
				throw new IllegalStateException("The menu of the tool item could not be built: "
						+ (e.getCause() == null ? e : e.getCause()));
			}
		}
		throw new IllegalStateException(
				"The tool item has a menu, but its contribution in this Eclipse version offers no way to build it without opening it.");
	}

	/** Fills a menu from the menu contributions to the item's id, as the item does. */
	private static Menu commandMenu(CommandContributionItem item, ToolItem toolItem) {
		IMenuService menus = PlatformUI.getWorkbench().getService(IMenuService.class);
		if (menus == null) {
			return null;
		}
		String override = null;
		try {
			var field = CommandContributionItem.class.getDeclaredField("dropDownMenuOverride");
			field.setAccessible(true);
			override = (String) field.get(item);
		} catch (ReflectiveOperationException | RuntimeException e) {
			// only a radio-like drop-down that remembers another item sets it
		}
		String id = override == null ? item.getId() : override;
		// the chosen entry can dispose the tool item before the menu hides
		Display display = toolItem.getDisplay();
		MenuManager manager = new MenuManager();
		Menu menu = manager.createContextMenu(toolItem.getParent());
		manager.addMenuListener(new IMenuListener2() {
			@Override
			public void menuAboutToShow(IMenuManager shown) {
				menus.populateContributionManager(manager, "menu:" + id);
			}

			@Override
			public void menuAboutToHide(IMenuManager hidden) {
				display.asyncExec(() -> {
					menus.releaseContributions(manager);
					manager.dispose();
				});
			}
		});
		return menu;
	}

	private static void disposeAfterHide(Menu menu) {
		Listener listener = event -> event.display.asyncExec(() -> {
			if (!menu.isDisposed()) {
				menu.dispose();
			}
		});
		menu.addListener(SWT.Hide, listener);
	}
}
