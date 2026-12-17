package com.vogella.eclipse.mcp.server;

import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.SortedSet;
import java.util.TreeSet;

import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.Platform;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.server.internal.BindAddress;
import com.vogella.eclipse.mcp.server.internal.ViewSelection;

/**
 * The preferences that control the embedded MCP server.
 */
public final class McpPreferences {

	/** Preference node of the server bundle. */
	public static final String QUALIFIER = "com.vogella.eclipse.mcp.server"; //$NON-NLS-1$

	public static final String KEY_ENABLED = "enabled"; //$NON-NLS-1$

	public static final String KEY_PORT = "port"; //$NON-NLS-1$

	/** The address the server listens on; anything but loopback exposes it to whoever can reach that interface. */
	public static final String KEY_BIND_ADDRESS = "bindAddress"; //$NON-NLS-1$

	/** The system property that overrides {@link #KEY_BIND_ADDRESS}. */
	public static final String BIND_ADDRESS_PROPERTY = "com.vogella.eclipse.mcp.server.bindAddress"; //$NON-NLS-1$

	public static final String DEFAULT_BIND_ADDRESS = "127.0.0.1"; //$NON-NLS-1$

	public static final String KEY_CALL_TIMEOUT_SECONDS = "callTimeoutSeconds"; //$NON-NLS-1$

	/** How long a tool waits for a busy UI thread before withdrawing its request; read by {@code CallBudget.uiWaitSeconds}. */
	public static final String KEY_UI_WAIT_SECONDS = CallBudget.UI_WAIT_KEY;

	/** The tool sets to publish, comma separated; empty or {@value #ALL_TOOL_SETS} publishes every tool. */
	public static final String KEY_TOOL_SETS = "toolSets"; //$NON-NLS-1$

	/** The system property that overrides {@link #KEY_TOOL_SETS}. */
	public static final String TOOL_SETS_PROPERTY = "com.vogella.eclipse.mcp.server.toolSets"; //$NON-NLS-1$

	/** Tool names to leave out of every set, comma separated, such as a tool a client cannot handle. */
	public static final String KEY_EXCLUDED_TOOLS = "excludedTools"; //$NON-NLS-1$

	/** The system property that overrides {@link #KEY_EXCLUDED_TOOLS}. */
	public static final String EXCLUDED_TOOLS_PROPERTY = "com.vogella.eclipse.mcp.server.excludedTools"; //$NON-NLS-1$

	/** How far tools/list shortens descriptions, for a client that pays for every token of it: 1 or true, 2 or minimal. */
	public static final String KEY_COMPACT_TOOLS = "compactTools"; //$NON-NLS-1$

	/** The system property that overrides {@link #KEY_COMPACT_TOOLS}. */
	public static final String COMPACT_TOOLS_PROPERTY = "com.vogella.eclipse.mcp.server.compactTools"; //$NON-NLS-1$

	/** How many tool calls may run at once, abandoned ones included; a call beyond it is refused as busy. */
	public static final String KEY_MAX_CONCURRENT_CALLS = "maxConcurrentCalls"; //$NON-NLS-1$

	/** The system property that overrides {@link #KEY_MAX_CONCURRENT_CALLS}. */
	public static final String MAX_CONCURRENT_CALLS_PROPERTY = "com.vogella.eclipse.mcp.server.maxConcurrentCalls"; //$NON-NLS-1$

	public static final int DEFAULT_MAX_CONCURRENT_CALLS = 32;

	public static final String ALL_TOOL_SETS = "all"; //$NON-NLS-1$

	/** Names no set of its own: selecting only this publishes just the tools that are in no set. */
	public static final String CORE_TOOL_SET = "core"; //$NON-NLS-1$

	/** A process that listens on a socket and answers questions about the user's code must be opt-in. */
	public static final boolean DEFAULT_ENABLED = false;

	public static final int DEFAULT_PORT = 8642;

	/** Enough for a search over a large workspace, short enough that a wedged tool does not hang a client. */
	public static final int DEFAULT_CALL_TIMEOUT_SECONDS = 30;

	public static final int MIN_CALL_TIMEOUT_SECONDS = 5;

	public static final int MAX_CALL_TIMEOUT_SECONDS = 3600;

	public static final int DEFAULT_UI_WAIT_SECONDS = CallBudget.DEFAULT_UI_WAIT_SECONDS;

	public static final int MIN_UI_WAIT_SECONDS = 1;

	private McpPreferences() {
	}

	public static boolean isEnabled() {
		return Platform.getPreferencesService().getBoolean(QUALIFIER, KEY_ENABLED, DEFAULT_ENABLED, null);
	}

	public static int getPort() {
		return Platform.getPreferencesService().getInt(QUALIFIER, KEY_PORT, DEFAULT_PORT, null);
	}

	/** The address to listen on, {@value #DEFAULT_BIND_ADDRESS} unless configured. */
	public static String getBindAddress() {
		String value = System.getProperty(BIND_ADDRESS_PROPERTY);
		if (value == null || value.isBlank()) {
			value = Platform.getPreferencesService().getString(QUALIFIER, KEY_BIND_ADDRESS, "", null); //$NON-NLS-1$
		}
		return value.isBlank() ? DEFAULT_BIND_ADDRESS : value.strip();
	}

	/**
	 * Why the server could not listen on {@code address}, or {@code null} when it is a loopback,
	 * wildcard or interface address of this machine; checked before a value is stored, since the
	 * server stops before it finds out at the next start.
	 */
	public static String checkBindAddress(String address) {
		if (address.isBlank()) {
			// InetAddress resolves an empty name to loopback, which is not what an empty field means
			return "The listen address must not be empty; 127.0.0.1 keeps the server on this machine"; //$NON-NLS-1$
		}
		if (new BindAddress(address.strip()).isLocal()) {
			return null;
		}
		return "%s is not an address of this machine: give an IP address or host name without scheme or port".formatted(address.strip()); //$NON-NLS-1$
	}

	/** The enabled tool sets, empty when every tool is published. */
	public static SortedSet<String> getToolSets() {
		String value = System.getProperty(TOOL_SETS_PROPERTY);
		if (value == null || value.isBlank()) {
			value = Platform.getPreferencesService().getString(QUALIFIER, KEY_TOOL_SETS, "", null); //$NON-NLS-1$
		}
		SortedSet<String> sets = names(value);
		if (sets.contains(ALL_TOOL_SETS)) {
			sets.clear();
		}
		return sets;
	}

	/** 0 sends full descriptions, 1 shortens them, 2 also drops the property descriptions. */
	public static int getCompactLevel() {
		String value = System.getProperty(COMPACT_TOOLS_PROPERTY);
		if (value == null) {
			value = Platform.getPreferencesService().getString(QUALIFIER, KEY_COMPACT_TOOLS, "", null); //$NON-NLS-1$
		}
		return value.isBlank() ? 0 : ViewSelection.level(value, 0);
	}

	/** The names of the tools that are never published, empty when none is left out. */
	public static SortedSet<String> getExcludedTools() {
		String value = System.getProperty(EXCLUDED_TOOLS_PROPERTY);
		if (value == null || value.isBlank()) {
			value = Platform.getPreferencesService().getString(QUALIFIER, KEY_EXCLUDED_TOOLS, "", null); //$NON-NLS-1$
		}
		return names(value);
	}

	/** The comparison form of a tool or tool set name. */
	public static String normalize(String name) {
		return name.strip().toLowerCase(Locale.ROOT);
	}

	private static SortedSet<String> names(String commaSeparated) {
		return new TreeSet<>(Arrays.stream(commaSeparated.split(",")) //$NON-NLS-1$
				.map(McpPreferences::normalize).filter(name -> !name.isEmpty()).toList());
	}

	/** How many tool calls may run at once, read when the server starts; at least one. */
	public static int getMaxConcurrentCalls() {
		String property = System.getProperty(MAX_CONCURRENT_CALLS_PROPERTY);
		if (property != null && !property.isBlank()) {
			try {
				return Math.max(1, Integer.parseInt(property.strip()));
			} catch (NumberFormatException e) {
				warnOnce(property);
			}
		}
		return Math.max(1, Platform.getPreferencesService().getInt(QUALIFIER, KEY_MAX_CONCURRENT_CALLS,
				DEFAULT_MAX_CONCURRENT_CALLS, null));
	}

	private static String warnedMaxConcurrentCalls;

	/** Reconciliation reads the limit on every preference change, so the same bad value is logged only once. */
	private static synchronized void warnOnce(String property) {
		if (!property.equals(warnedMaxConcurrentCalls)) {
			warnedMaxConcurrentCalls = property;
			ILog.get().warn("Ignoring -D%s=%s, which is not a number".formatted(MAX_CONCURRENT_CALLS_PROPERTY, property)); //$NON-NLS-1$
		}
	}

	/** How long a single tool call may run before the server abandons it. */
	public static Duration getCallTimeout() {
		int seconds = Platform.getPreferencesService().getInt(QUALIFIER, KEY_CALL_TIMEOUT_SECONDS,
				DEFAULT_CALL_TIMEOUT_SECONDS, null);
		return Duration.ofSeconds(Math.clamp(seconds, MIN_CALL_TIMEOUT_SECONDS, MAX_CALL_TIMEOUT_SECONDS));
	}
}
