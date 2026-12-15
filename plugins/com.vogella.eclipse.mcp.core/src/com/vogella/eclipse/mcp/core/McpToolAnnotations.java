package com.vogella.eclipse.mcp.core;

import java.util.Locale;
import java.util.Optional;

import org.eclipse.core.runtime.IConfigurationElement;
import org.eclipse.core.runtime.ILog;

/**
 * What a tool does to its environment, declared on its contribution and published as the MCP tool annotations
 * that let a client approve read-only tools without asking.
 */
public record McpToolAnnotations(boolean readOnly, boolean destructive, boolean idempotent, boolean openWorld) {

	static final String ATTRIBUTE_EFFECT = "effect"; //$NON-NLS-1$

	static final String ATTRIBUTE_IDEMPOTENT = "idempotent"; //$NON-NLS-1$

	static final String ATTRIBUTE_OPEN_WORLD = "openWorld"; //$NON-NLS-1$

	/** The annotations a contribution declares, empty when it names no effect or one that is not known. */
	static Optional<McpToolAnnotations> of(IConfigurationElement element) {
		String effect = element.getAttribute(ATTRIBUTE_EFFECT);
		if (effect == null || effect.isBlank()) {
			return Optional.empty();
		}
		boolean openWorld = flag(element, ATTRIBUTE_OPEN_WORLD);
		boolean idempotent = flag(element, ATTRIBUTE_IDEMPOTENT);
		return switch (effect.strip().toLowerCase(Locale.ROOT)) {
			case "read" -> Optional.of(new McpToolAnnotations(true, false, true, openWorld)); //$NON-NLS-1$
			case "write" -> Optional.of(new McpToolAnnotations(false, false, idempotent, openWorld)); //$NON-NLS-1$
			case "destructive" -> Optional.of(new McpToolAnnotations(false, true, idempotent, openWorld)); //$NON-NLS-1$
			default -> {
				ILog.get().warn("Tool contributed by %s has an unknown effect: %s" //$NON-NLS-1$
						.formatted(element.getContributor().getName(), effect));
				yield Optional.empty();
			}
		};
	}

	private static boolean flag(IConfigurationElement element, String attribute) {
		String value = element.getAttribute(attribute);
		if (value != null && !"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) { //$NON-NLS-1$ //$NON-NLS-2$
			ILog.get().warn("Tool contributed by %s has a malformed %s: %s" //$NON-NLS-1$
					.formatted(element.getContributor().getName(), attribute, value));
		}
		return Boolean.parseBoolean(value);
	}
}
