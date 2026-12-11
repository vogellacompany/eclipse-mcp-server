package com.vogella.eclipse.mcp.core;

import org.eclipse.core.runtime.ILog;

/** The server's informational log entries, which an application that hosts it can turn off. */
public final class McpLog {

	/** System property that, set to true, drops these entries and quiets the server's libraries on the console. */
	public static final String QUIET = "com.vogella.eclipse.mcp.server.quiet"; //$NON-NLS-1$

	private McpLog() {
	}

	public static boolean quiet() {
		return Boolean.getBoolean(QUIET);
	}

	/** Logs an INFO entry under the bundle of {@code owner}, unless {@link #QUIET} is set. */
	public static void info(Class<?> owner, String message) {
		if (!quiet()) {
			ILog.of(owner).info(message);
		}
	}
}
