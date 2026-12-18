package com.vogella.eclipse.mcp.basic.internal;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.runtime.ILog;

import com.vogella.eclipse.mcp.core.FileLocations;

/**
 * The environment a terminal of the user has, read once from their shell's startup files, so a command
 * finds tools that are set up there, such as SDKMAN's, which an IDE started from the desktop does not see.
 */
public final class ShellEnvironment {

	/** What the commands run with, and where it came from. */
	public record Snapshot(Map<String, String> variables, String source) {
	}

	/** How long a failed probe is kept before the next command tries the shell again. */
	private static final long RETRY_MILLIS = 5 * 60 * 1000;

	private static final long TIMEOUT_MILLIS = 5000;

	/** Variables that describe the probing shell rather than the user's setup. */
	private static final Set<String> TRANSIENT = Set.of("_", "PWD", "OLDPWD", "SHLVL"); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$

	private static Snapshot cached;

	private static long failedAt;

	private ShellEnvironment() {
	}

	/** The environment for commands, read on first use and kept for the life of the IDE; a failed read is retried later. */
	public static synchronized Snapshot get() {
		boolean failed = cached != null && cached.source().startsWith("ide, since"); //$NON-NLS-1$
		if (cached == null || failed && System.nanoTime() - failedAt > TimeUnit.MILLISECONDS.toNanos(RETRY_MILLIS)) {
			cached = FileLocations.isWindows() ? new Snapshot(System.getenv(), "ide") //$NON-NLS-1$
					: read(System.getenv().getOrDefault("SHELL", "/bin/sh"), TIMEOUT_MILLIS); //$NON-NLS-1$ //$NON-NLS-2$
			failedAt = System.nanoTime();
		}
		return cached;
	}

	/**
	 * Runs {@code shell} as an interactive shell and reads its environment, or falls back to the IDE's own
	 * when that fails or takes longer than {@code timeoutMillis}.
	 */
	public static Snapshot read(String shell, long timeoutMillis) {
		// bash reads ~/.bashrc only when interactive and not a login shell; zsh and fish read theirs either way
		String flags = shell.endsWith("bash") ? "-ic" : "-ilc"; //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
		// a marker no startup file can print by chance; BSD env has no -0, so its newline form is the fallback
		String marker = "__MCP_ENV_" + UUID.randomUUID() + "__"; //$NON-NLS-1$ //$NON-NLS-2$
		ProcessBuilder builder = new ProcessBuilder(shell, flags,
				"printf '\\n%s\\n' " + marker + "; env -0 2>/dev/null || env") //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				.redirectInput(new File("/dev/null")) //$NON-NLS-1$
				.redirectError(ProcessBuilder.Redirect.DISCARD);
		Process process = null;
		try {
			process = builder.start();
			Process started = process;
			CompletableFuture<byte[]> output = CompletableFuture.supplyAsync(() -> {
				try {
					return started.getInputStream().readAllBytes();
				} catch (IOException e) {
					throw new IllegalStateException(e);
				}
			});
			byte[] bytes = output.get(timeoutMillis, TimeUnit.MILLISECONDS);
			Map<String, String> variables = parse(new String(bytes, StandardCharsets.UTF_8), marker);
			if (variables.isEmpty() || !variables.containsKey("PATH")) { //$NON-NLS-1$
				return fallBack(shell, "it printed no environment"); //$NON-NLS-1$
			}
			return new Snapshot(Map.copyOf(variables), shell + " " + flags); //$NON-NLS-1$
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return fallBack(shell, "interrupted"); //$NON-NLS-1$
		} catch (Exception e) {
			return fallBack(shell, e.getClass().getSimpleName());
		} finally {
			if (process != null) {
				process.descendants().forEach(ProcessHandle::destroyForcibly);
				process.destroyForcibly();
			}
		}
	}

	/** The variables after the marker; whatever a startup file printed before it is ignored. */
	private static Map<String, String> parse(String output, String marker) {
		int start = output.lastIndexOf("\n" + marker + "\n"); //$NON-NLS-1$ //$NON-NLS-2$
		Map<String, String> variables = new HashMap<>();
		if (start < 0) {
			return variables;
		}
		String text = output.substring(start + marker.length() + 2);
		for (String entry : text.split(text.indexOf('\0') >= 0 ? "\0" : "\n")) { //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			int equals = entry.indexOf('=');
			if (equals > 0 && !TRANSIENT.contains(entry.substring(0, equals))) {
				variables.put(entry.substring(0, equals), entry.substring(equals + 1));
			}
		}
		return variables;
	}

	private static Snapshot fallBack(String shell, String reason) {
		ILog.get().warn("Commands run with the IDE's environment, because reading it from %s failed: %s" //$NON-NLS-1$
				.formatted(shell, reason));
		return new Snapshot(System.getenv(), "ide, since %s failed: %s".formatted(shell, reason)); //$NON-NLS-1$
	}

	/**
	 * The command with its program looked up on the snapshot's PATH, since the JDK searches the IDE's own.
	 */
	public static List<String> resolve(List<String> command, Map<String, String> variables) {
		String program = command.get(0);
		String path = variables.get("PATH"); //$NON-NLS-1$
		if (program.indexOf('/') >= 0 || path == null || FileLocations.isWindows()) {
			return command;
		}
		for (String directory : path.split(File.pathSeparator)) {
			if (directory.startsWith("/")) { //$NON-NLS-1$
				File candidate = new File(directory, program);
				if (candidate.isFile() && candidate.canExecute()) {
					List<String> resolved = new java.util.ArrayList<>(command);
					resolved.set(0, candidate.toString());
					return resolved;
				}
			}
		}
		return command;
	}
}
