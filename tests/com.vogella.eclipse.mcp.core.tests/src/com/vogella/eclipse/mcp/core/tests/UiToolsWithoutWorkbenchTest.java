package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import org.eclipse.core.runtime.NullProgressMonitor;
import org.junit.jupiter.api.Test;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleReference;
import org.osgi.framework.FrameworkUtil;
import org.osgi.framework.wiring.BundleWiring;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolRegistry;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.ui.internal.McpUiComponent;

/** Loads the UI bundle's classes with org.eclipse.ui hidden, the way a pure E4 application without the 3.x workbench does. */
class UiToolsWithoutWorkbenchTest {

	private static final String UI_PACKAGE = "com.vogella.eclipse.mcp.ui.internal.";

	/** Extends a 3.x type, and only the preference dialog of the 3.x workbench creates it. */
	private static final String PREFERENCE_PAGE = UI_PACKAGE + "McpPreferencePage";

	private final ClassLoader loader = new WithoutWorkbench(McpUiComponent.class.getClassLoader());

	@Test
	void everyClassLinks() {
		Bundle bundle = FrameworkUtil.getBundle(McpUiComponent.class);
		Collection<String> resources = bundle.adapt(BundleWiring.class).listResources("/" + UI_PACKAGE.replace('.', '/'),
				"*.class", BundleWiring.LISTRESOURCES_LOCAL);
		assertFalse(resources.isEmpty(), "No class of the UI bundle was found");
		List<String> failures = new ArrayList<>();
		for (String resource : resources) {
			String name = resource.substring(0, resource.length() - ".class".length()).replace('/', '.');
			if (name.startsWith(PREFERENCE_PAGE)) {
				continue;
			}
			try {
				Class.forName(name, true, loader);
			} catch (ClassNotFoundException | LinkageError e) {
				failures.add(name + ": " + e);
			}
		}
		assertEquals(List.of(), failures);
	}

	@Test
	void everyToolIsCreated() throws Exception {
		List<IMcpTool> tools = McpToolRegistry.getInstance().getTools().stream()
				.filter(tool -> tool.getClass().getName().startsWith(UI_PACKAGE)).toList();
		assertFalse(tools.isEmpty(), "No UI tools are registered");
		for (IMcpTool tool : tools) {
			assertEquals(tool.getName(), create(tool.getName()).getName());
		}
	}

	@Test
	void aToolForTheIdeRefusesInsteadOfFailing() throws Exception {
		for (String name : List.of("eclipse_exit", "eclipse_restart", "eclipse_list_editors", "eclipse_list_perspectives")) {
			McpToolResult answer = create(name).call(Map.of(), new NullProgressMonitor());
			assertTrue(answer.isError() && answer.text().contains("no running workbench"), name + " answered " + answer.text());
		}
	}

	@Test
	void aMissingWorkbenchClassIsARefusal() throws Exception {
		Class<?> workbenches = Class.forName(UI_PACKAGE + "Workbenches", true, loader);
		Object answer = workbenches.getMethod("describe", Throwable.class).invoke(null,
				new NoClassDefFoundError("org/eclipse/ui/IWorkbenchPage"));
		assertEquals(workbenches.getMethod("noIde").invoke(null), answer);
	}

	@Test
	void aMenuEntryNamesItsCommand() throws Exception {
		Class<?> tool = Class.forName(UI_PACKAGE + "ContextMenuTool", true, loader);
		assertEquals("app.save", tool.getMethod("commandOf", Object.class).invoke(null, new Contribution()));
	}

	/** Has the shape of the contribution behind an E4 menu entry. */
	public static final class Contribution {

		public Contribution getModel() {
			return this;
		}

		public Contribution getCommand() {
			return this;
		}

		public String getElementId() {
			return "app.save";
		}
	}

	private IMcpTool create(String name) throws ReflectiveOperationException {
		String type = McpToolRegistry.getInstance().findTool(name).orElseThrow().getClass().getName();
		return (IMcpTool) Class.forName(type, true, loader).getDeclaredConstructor().newInstance();
	}

	/** Defines the UI bundle's classes itself, so that they cannot reach org.eclipse.ui through the bundle's wiring. */
	private static final class WithoutWorkbench extends ClassLoader implements BundleReference {

		private final ClassLoader bundle;

		WithoutWorkbench(ClassLoader bundle) {
			super(bundle);
			this.bundle = bundle;
		}

		@Override
		public Bundle getBundle() {
			return FrameworkUtil.getBundle(McpUiComponent.class);
		}

		@Override
		protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
			if (name.startsWith("org.eclipse.ui.")) {
				throw new ClassNotFoundException(name);
			}
			if (!name.startsWith(UI_PACKAGE)) {
				return super.loadClass(name, resolve);
			}
			synchronized (getClassLoadingLock(name)) {
				Class<?> loaded = findLoadedClass(name);
				if (loaded != null) {
					return loaded;
				}
				try (InputStream in = bundle.getResourceAsStream(name.replace('.', '/') + ".class")) {
					if (in == null) {
						throw new ClassNotFoundException(name);
					}
					byte[] bytes = in.readAllBytes();
					return defineClass(name, bytes, 0, bytes.length);
				} catch (IOException e) {
					throw new ClassNotFoundException(name, e);
				}
			}
		}
	}
}
