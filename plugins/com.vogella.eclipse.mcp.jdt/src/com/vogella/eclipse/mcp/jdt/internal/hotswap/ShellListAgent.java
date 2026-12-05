package com.vogella.eclipse.mcp.jdt.internal.hotswap;

import java.io.IOException;
import java.io.Writer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The Java agent that eclipse_list_launched_shells loads into a launched JVM to
 * write down its SWT shells.
 * <p>
 * It must stay free of any dependency, nested class and API newer than Java 17,
 * since this one class file is packed alone and runs on the launched JVM.
 */
public final class ShellListAgent {

	private static final int MAX_FRAMES = 20;

	private ShellListAgent() {
	}

	/** The options are the milliseconds to wait for the UI threads, a comma and the result file. */
	public static void agentmain(String options, Instrumentation inst) throws IOException {
		int comma = options.indexOf(',');
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Long.parseLong(options.substring(0, comma)));
		Properties result = new Properties();
		try {
			int count = 0;
			boolean swt = false;
			for (Class<?> type : inst.getAllLoadedClasses()) {
				if (type.getName().equals("org.eclipse.swt.widgets.Display")) { //$NON-NLS-1$
					swt = true;
					for (Object display : displays(type)) {
						describe(display, "d" + count++ + '.', deadline, result); //$NON-NLS-1$
					}
				}
			}
			result.setProperty("swt", Boolean.toString(swt)); //$NON-NLS-1$
			result.setProperty("displays", Integer.toString(count)); //$NON-NLS-1$
		} catch (Exception e) {
			result.setProperty("error", e.toString()); //$NON-NLS-1$
		}
		try (Writer out = Files.newBufferedWriter(Path.of(options.substring(comma + 1)), StandardCharsets.UTF_8)) {
			result.store(out, null);
		}
	}

	private static Set<Object> displays(Class<?> type) throws ReflectiveOperationException {
		Set<Object> displays = new LinkedHashSet<>();
		for (Thread thread : Thread.getAllStackTraces().keySet()) {
			Object display = type.getMethod("findDisplay", Thread.class).invoke(null, thread); //$NON-NLS-1$
			if (display != null && !Boolean.TRUE.equals(call(display, "isDisposed"))) { //$NON-NLS-1$
				displays.add(display);
			}
		}
		return displays;
	}

	private static void describe(Object display, String prefix, long deadline, Properties result) {
		try {
			Thread thread = (Thread) call(display, "getThread"); //$NON-NLS-1$
			result.setProperty(prefix + "thread", thread.getName()); //$NON-NLS-1$
			Properties shells = new Properties();
			CountDownLatch done = new CountDownLatch(1);
			Runnable read = () -> {
				try {
					readShells(display, prefix, shells);
				} catch (Exception e) {
					shells.setProperty(prefix + "error", e.toString()); //$NON-NLS-1$
				} finally {
					done.countDown();
				}
			};
			display.getClass().getMethod("asyncExec", Runnable.class).invoke(display, read); //$NON-NLS-1$
			boolean responding = done.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
			result.setProperty(prefix + "responding", Boolean.toString(responding)); //$NON-NLS-1$
			if (responding) {
				for (Map.Entry<Object, Object> entry : shells.entrySet()) {
					result.put(entry.getKey(), entry.getValue());
				}
				return;
			}
			result.setProperty(prefix + "threadState", thread.getState().name()); //$NON-NLS-1$
			StringBuilder stack = new StringBuilder();
			StackTraceElement[] frames = thread.getStackTrace();
			for (int i = 0; i < Math.min(MAX_FRAMES, frames.length); i++) {
				stack.append(frames[i]).append('\n');
			}
			result.setProperty(prefix + "stack", stack.toString()); //$NON-NLS-1$
		} catch (Exception e) {
			result.setProperty(prefix + "error", e.toString()); //$NON-NLS-1$
		}
	}

	private static void readShells(Object display, String prefix, Properties result) throws ReflectiveOperationException {
		Object active = call(display, "getActiveShell"); //$NON-NLS-1$
		Object shells = call(display, "getShells"); //$NON-NLS-1$
		int count = Array.getLength(shells);
		result.setProperty(prefix + "shells", Integer.toString(count)); //$NON-NLS-1$
		for (int i = 0; i < count; i++) {
			Object shell = Array.get(shells, i);
			Class<?> type = shells.getClass().getComponentType();
			String key = prefix + 's' + i + '.';
			result.setProperty(key + "title", String.valueOf(type.getMethod("getText").invoke(shell))); //$NON-NLS-1$ //$NON-NLS-2$
			result.setProperty(key + "visible", String.valueOf(type.getMethod("isVisible").invoke(shell))); //$NON-NLS-1$ //$NON-NLS-2$
			result.setProperty(key + "active", Boolean.toString(shell == active)); //$NON-NLS-1$
			result.setProperty(key + "style", String.valueOf(type.getMethod("getStyle").invoke(shell))); //$NON-NLS-1$ //$NON-NLS-2$
			Object bounds = type.getMethod("getBounds").invoke(shell); //$NON-NLS-1$
			for (String field : new String[] { "x", "y", "width", "height" }) { //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$
				result.setProperty(key + field, String.valueOf(bounds.getClass().getField(field).get(bounds)));
			}
		}
	}

	private static Object call(Object target, String method) throws ReflectiveOperationException {
		return target.getClass().getMethod(method).invoke(target);
	}
}
