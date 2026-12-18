package com.vogella.eclipse.mcp.server.internal;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.eclipse.core.runtime.ILog;

/**
 * The address the server listens on, and the host names a client may then send in its
 * {@code Host} header.
 */
public record BindAddress(String address) {

	public static final String LOOPBACK = "127.0.0.1"; //$NON-NLS-1$

	/** Whether this is the wildcard address, which listens on every interface. */
	public boolean isWildcard() {
		InetAddress resolved = resolve();
		return resolved != null && resolved.isAnyLocalAddress();
	}

	/** Whether only this machine can reach the address. */
	public boolean isLoopback() {
		InetAddress resolved = resolve();
		return resolved != null && resolved.isLoopbackAddress();
	}

	/**
	 * Whether the address can be listened on here: a loopback or wildcard address, or one
	 * assigned to an interface of this machine.
	 */
	public boolean isLocal() {
		InetAddress resolved = resolve();
		if (resolved == null) {
			return false;
		}
		if (resolved.isAnyLocalAddress() || resolved.isLoopbackAddress()) {
			return true;
		}
		try {
			return NetworkInterface.getByInetAddress(resolved) != null;
		} catch (SocketException e) {
			return false;
		}
	}

	/**
	 * The host part of the endpoint URL: the loopback address for the wildcard, the canonical
	 * form of an IP literal (compressed IPv6 in brackets, its zone escaped), a host name as given.
	 */
	public String urlHost() {
		InetAddress resolved = resolve();
		if (resolved == null) {
			return address;
		}
		if (resolved.isAnyLocalAddress()) {
			return resolved instanceof Inet6Address ? "[::1]" : LOOPBACK; //$NON-NLS-1$
		}
		// an IPv4-mapped IPv6 literal resolves to IPv4, and a host name stays a name
		return isLiteral() ? spellings(resolved).getFirst() : address;
	}

	private boolean isLiteral() {
		return address.indexOf(':') >= 0 || address.matches("\\d+(\\.\\d+){3}"); //$NON-NLS-1$
	}

	/**
	 * The {@code Host} header patterns the transports accept: loopback always, and the
	 * configured address, or every local interface address for the wildcard.
	 */
	public List<String> allowedHosts() {
		Set<String> hosts = new LinkedHashSet<>(List.of(LOOPBACK, "localhost", "[::1]", urlHost())); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
		if (!isLiteral()) {
			hosts.add(address.toLowerCase(Locale.ROOT));
		}
		InetAddress resolved = resolve();
		if (resolved != null && resolved.isAnyLocalAddress()) {
			try {
				for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
					network.inetAddresses().forEach(local -> hosts.addAll(spellings(local)));
				}
			} catch (SocketException e) {
				ILog.get().warn("Could not list the network interfaces, so only loopback clients pass the Host check", e); //$NON-NLS-1$
			}
		} else if (resolved != null) {
			hosts.addAll(spellings(resolved));
		}
		return hosts.stream().map(host -> host + ":*").toList(); //$NON-NLS-1$
	}

	private InetAddress resolve() {
		try {
			return InetAddress.getByName(address);
		} catch (UnknownHostException e) {
			return null;
		}
	}

	/** The spelling a {@code Host} header is compared in: an IPv6 address compressed, in brackets, its zone escaped. */
	static String canonical(InetAddress address) {
		return spellings(address).getFirst();
	}

	/**
	 * How a client may write the address in its {@code Host} header, the canonical URL form first: Java
	 * prints IPv6 uncompressed, a client usually compressed, and a zone, if any, either left out or escaped.
	 */
	private static List<String> spellings(InetAddress address) {
		String host = address.getHostAddress();
		if (!(address instanceof Inet6Address)) {
			return List.of(host);
		}
		int percent = host.indexOf('%');
		String plain = percent < 0 ? host : host.substring(0, percent);
		Set<String> literals = new LinkedHashSet<>(List.of(compress(plain), plain));
		Set<String> spellings = new LinkedHashSet<>();
		for (String literal : literals) {
			if (percent >= 0) {
				spellings.add("[" + literal + "%25" + host.substring(percent + 1) + "]"); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			}
			spellings.add("[" + literal + "]"); //$NON-NLS-1$ //$NON-NLS-2$
		}
		return List.copyOf(spellings);
	}

	/** The RFC 5952 form of an uncompressed IPv6 address: the longest run of two or more zero groups becomes {@code ::}. */
	private static String compress(String full) {
		String[] groups = full.split(":"); //$NON-NLS-1$
		int bestStart = -1;
		int bestLength = 1;
		for (int i = 0; i < groups.length; i++) {
			int length = 0;
			while (i + length < groups.length && "0".equals(groups[i + length])) { //$NON-NLS-1$
				length++;
			}
			if (length > bestLength) {
				bestStart = i;
				bestLength = length;
			}
		}
		if (bestStart < 0) {
			return full;
		}
		String head = String.join(":", Arrays.copyOfRange(groups, 0, bestStart)); //$NON-NLS-1$
		String tail = String.join(":", Arrays.copyOfRange(groups, bestStart + bestLength, groups.length)); //$NON-NLS-1$
		return head + "::" + tail; //$NON-NLS-1$
	}
}
