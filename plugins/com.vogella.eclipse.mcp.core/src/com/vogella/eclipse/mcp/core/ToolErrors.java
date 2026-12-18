package com.vogella.eclipse.mcp.core;

/**
 * The answers to the argument and workspace mistakes many tools share, worded once.
 */
public final class ToolErrors {

	private ToolErrors() {
	}

	/** A required argument the client left out or sent blank. */
	public static McpToolResult missingArgument(String name) {
		return McpToolResult.error(missingArgumentMessage(name));
	}

	/** The text of {@link #missingArgument}, for a tool that throws it. */
	public static String missingArgumentMessage(String name) {
		return "The argument '%s' is required.".formatted(name); //$NON-NLS-1$
	}

	/** A project that does not exist or is closed. */
	public static McpToolResult noOpenProject(String name) {
		return McpToolResult.error(noOpenProjectMessage(name));
	}

	/** The text of {@link #noOpenProject}, for a tool that throws it. */
	public static String noOpenProjectMessage(String name) {
		return "No open project named '%s' in this workspace.".formatted(name); //$NON-NLS-1$
	}

	/** A workspace path that names no file. */
	public static McpToolResult noFile(String path) {
		return McpToolResult.error("No file at the workspace path '%s'.".formatted(path)); //$NON-NLS-1$
	}
}
