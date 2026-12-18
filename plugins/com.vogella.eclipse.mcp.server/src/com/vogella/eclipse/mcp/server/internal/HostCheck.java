package com.vogella.eclipse.mcp.server.internal;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.modelcontextprotocol.server.transport.HeaderAccessor;
import io.modelcontextprotocol.server.transport.ServerHttpHeaderValidator;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityException;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityValidator;

/**
 * The SDK's Host and Origin check, accepting any spelling of an allowed address, and for the wildcard
 * listing the interfaces again when a request names an address it does not know yet.
 */
public final class HostCheck implements ServerTransportSecurityValidator, ServerHttpHeaderValidator {

	// a client sending foreign Host headers must not make every request list the interfaces
	private static final long RELIST_NANOS = TimeUnit.SECONDS.toNanos(5);

	private final BindAddress bindAddress;
	private final boolean wildcard;
	private final AtomicLong listedAt = new AtomicLong(System.nanoTime());
	private volatile DefaultServerTransportSecurityValidator delegate;

	public HostCheck(BindAddress bindAddress) {
		this.bindAddress = bindAddress;
		this.wildcard = bindAddress.isWildcard();
		this.delegate = build();
	}

	private DefaultServerTransportSecurityValidator build() {
		return DefaultServerTransportSecurityValidator.builder().allowedHosts(bindAddress.allowedHosts()).build();
	}

	@Override
	public void validateHeaders(Map<String, List<String>> headers) throws ServerTransportSecurityException {
		validate(new HeaderAccessor() {
			@Override
			public List<String> getHeader(String name) {
				return headers.entrySet().stream().filter(entry -> entry.getKey().equalsIgnoreCase(name))
						.map(Map.Entry::getValue).findFirst().orElse(List.of());
			}

			@Override
			public List<String> getHeaderNames() {
				return List.copyOf(headers.keySet());
			}
		});
	}

	@Override
	public void validate(HeaderAccessor headers) throws ServerTransportSecurityException {
		HeaderAccessor normalized = new HeaderAccessor() {
			@Override
			public List<String> getHeader(String name) {
				List<String> values = headers.getHeader(name);
				return "Host".equalsIgnoreCase(name) && values != null //$NON-NLS-1$
						? values.stream().map(HostCheck::normalize).toList() : values;
			}

			@Override
			public List<String> getHeaderNames() {
				return headers.getHeaderNames();
			}
		};
		try {
			delegate.validate(normalized);
		} catch (ServerTransportSecurityException e) {
			if (!wildcard || !relist()) {
				throw e;
			}
			delegate.validate(normalized);
		}
	}

	private boolean relist() {
		long last = listedAt.get();
		long now = System.nanoTime();
		if (now - last < RELIST_NANOS || !listedAt.compareAndSet(last, now)) {
			return false;
		}
		delegate = build();
		return true;
	}

	/**
	 * The spelling {@link BindAddress#allowedHosts()} lists for a {@code Host} value: lower case, and an
	 * IPv6 literal in its canonical form. Only bracketed literals are parsed, which never asks a resolver.
	 */
	static String normalize(String host) {
		String lower = host.toLowerCase(Locale.ROOT);
		int close = lower.indexOf(']');
		if (!lower.startsWith("[") || close < 0) { //$NON-NLS-1$
			return lower;
		}
		String literal = lower.substring(0, close + 1).replace("%25", "%"); //$NON-NLS-1$ //$NON-NLS-2$
		try {
			return BindAddress.canonical(InetAddress.getByName(literal)) + lower.substring(close + 1);
		} catch (UnknownHostException e) {
			return lower;
		}
	}
}
