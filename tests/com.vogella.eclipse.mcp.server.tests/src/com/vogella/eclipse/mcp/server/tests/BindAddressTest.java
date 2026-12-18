package com.vogella.eclipse.mcp.server.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.server.McpPreferences;
import com.vogella.eclipse.mcp.server.internal.BindAddress;
import com.vogella.eclipse.mcp.server.internal.HostCheck;

import io.modelcontextprotocol.server.transport.ServerTransportSecurityException;

class BindAddressTest {

	@Test
	void thePreferencePageRefusesWhatTheServerCouldNotListenOn() {
		assertNull(McpPreferences.checkBindAddress("127.0.0.1"));
		assertNull(McpPreferences.checkBindAddress("0.0.0.0"));
		assertNotNull(McpPreferences.checkBindAddress("http://127.0.0.1"));
		assertNotNull(McpPreferences.checkBindAddress(" "));
		assertNotNull(McpPreferences.checkBindAddress("127.0.0.1:8642"));
		// TEST-NET-3, never assigned to an interface
		assertNotNull(McpPreferences.checkBindAddress("203.0.113.7"));
	}

	@Test
	void loopbackAcceptsOnlyLocalHostNames() {
		BindAddress loopback = new BindAddress("127.0.0.1");

		assertTrue(loopback.isLoopback());
		assertEquals("127.0.0.1", loopback.urlHost());
		assertEquals(List.of("127.0.0.1:*", "localhost:*", "[::1]:*"), loopback.allowedHosts());
	}

	@Test
	void anInterfaceAddressIsAlsoAnAllowedHost() {
		BindAddress bridge = new BindAddress("172.17.0.1");

		assertFalse(bridge.isLoopback());
		assertFalse(bridge.isWildcard());
		assertEquals("172.17.0.1", bridge.urlHost());
		assertTrue(bridge.allowedHosts().contains("172.17.0.1:*"), bridge.allowedHosts().toString());
		assertTrue(bridge.allowedHosts().contains("localhost:*"), "a forwarded client still names localhost");
	}

	@Test
	void theWildcardPublishesALoopbackUrl() {
		BindAddress any = new BindAddress("0.0.0.0");

		assertTrue(any.isWildcard());
		assertFalse(any.isLoopback());
		assertEquals("127.0.0.1", any.urlHost());
		assertFalse(any.allowedHosts().contains("0.0.0.0:*"), any.allowedHosts().toString());
	}

	@Test
	void bracketsAnIpv6Address() {
		assertEquals("[::1]", new BindAddress("::1").urlHost());
		assertEquals("[::1]", new BindAddress("[::1]").urlHost());
	}

	@Test
	void acceptsTheCompressedSpellingOfIpv6() {
		List<String> hosts = new BindAddress("fd00::1").allowedHosts();

		assertTrue(hosts.contains("[fd00::1]:*"), hosts.toString());
		assertTrue(hosts.contains("[fd00:0:0:0:0:0:0:1]:*"), hosts.toString());
		assertTrue(new BindAddress("2001:db8:0:1::5").allowedHosts().contains("[2001:db8:0:1::5]:*"));
	}

	@Test
	void publishesTheCanonicalFormOfALiteral() {
		BindAddress padded = new BindAddress("2001:0db8:0000:0001::5");

		assertEquals("[2001:db8:0:1::5]", padded.urlHost());
		assertTrue(padded.allowedHosts().contains("[2001:db8:0:1::5]:*"), padded.allowedHosts().toString());
	}

	@Test
	void keepsAHostNameAndBracketsWildcardsAndMappedAddresses() {
		BindAddress name = new BindAddress("LocalHost");

		assertEquals("LocalHost", name.urlHost());
		assertTrue(name.allowedHosts().contains("localhost:*"), name.allowedHosts().toString());
		assertEquals("[::1]", new BindAddress("::").urlHost());
		assertEquals("127.0.0.1", new BindAddress("::ffff:127.0.0.1").urlHost());
	}

	@Test
	void aForeignAddressIsNotLocal() {
		assertTrue(new BindAddress("127.0.0.1").isLocal());
		assertTrue(new BindAddress("0.0.0.0").isLocal());
		assertFalse(new BindAddress("192.0.2.1").isLocal(), "TEST-NET-1 is never assigned to a machine");
	}

	@Test
	void escapesTheZoneOfALinkLocalAddress() {
		BindAddress linkLocal = new BindAddress("fe80::1%1");

		assertEquals("[fe80::1%251]", linkLocal.urlHost());
		assertTrue(linkLocal.allowedHosts().contains("[fe80::1%251]:*"), linkLocal.allowedHosts().toString());
		assertTrue(linkLocal.allowedHosts().contains("[fe80::1]:*"), linkLocal.allowedHosts().toString());
	}

	@Test
	void theHostCheckAcceptsEverySpellingOfTheAddress() throws ServerTransportSecurityException {
		HostCheck check = new HostCheck(new BindAddress("2001:db8:0:1::5"));

		for (String host : List.of("[2001:db8:0:1::5]:8642", "[2001:0DB8:0000:0001::5]:8642", "LOCALHOST:8642")) {
			check.validateHeaders(Map.of("host", List.of(host)));
		}
		assertThrows(ServerTransportSecurityException.class,
				() -> check.validateHeaders(Map.of("Host", List.of("[2001:db8:0:1::6]:8642"))));
		assertThrows(ServerTransportSecurityException.class,
				() -> check.validateHeaders(Map.of("Host", List.of("evil.example:8642"))));
	}
}
