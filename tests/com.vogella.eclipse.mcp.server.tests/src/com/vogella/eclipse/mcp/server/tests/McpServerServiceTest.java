package com.vogella.eclipse.mcp.server.tests;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Collectors;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IProjectDescription;
import org.eclipse.core.resources.IncrementalProjectBuilder;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.ILogListener;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.preferences.InstanceScope;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.core.compiler.IProblem;
import org.eclipse.jdt.launching.JavaRuntime;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.osgi.framework.FrameworkUtil;
import org.osgi.service.prefs.Preferences;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolRegistry;
import com.vogella.eclipse.mcp.server.McpEndpoint;
import com.vogella.eclipse.mcp.server.McpPreferences;
import com.vogella.eclipse.mcp.server.McpServerException;
import com.vogella.eclipse.mcp.server.McpServerLifecycle;
import com.vogella.eclipse.mcp.server.McpServerService;
import com.vogella.eclipse.mcp.server.internal.ActiveSessions;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.json.schema.jackson3.JacksonJsonSchemaValidatorSupplier;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ImageContent;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;

/**
 * Drives the running server the way an MCP client does, over Streamable HTTP.
 */
class McpServerServiceTest {

	/** A free port, so parallel builds on one machine and a developer's own IDE never collide. */
	private static int testPort;

	private static final String PROJECT = "mcp-endpoint-test";

	private static final String PORT_FILE_NAME = "port.properties";

	private static final String SAMPLE = "/%s/src/example/Sample.java".formatted(PROJECT);

	private static final String QUICK_FIX_SAMPLE = "/%s/src/example/QuickFixSample.java".formatted(PROJECT);

	private static final Set<String> WRITES_FILES = Set.of("eclipse_organize_imports", "eclipse_format",
			"eclipse_write_file", "eclipse_apply_quick_fix");

	private static final String IMAGE = "/%s/pixel.png".formatted(PROJECT);

	/** A 1x1 PNG. */
	private static final byte[] PIXEL = Base64.getDecoder().decode(
			"iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==");

	/** A target whose only location is an empty directory, so resolving it needs no network. */
	private static final String TARGET = "/%s/smoke.target".formatted(PROJECT);

	/** A throwaway bundle jar the install tool can look at without installing it. */
	private static Path SMOKE_JAR;

	private static final String STATELESS_VERSION = "2026-07-28";

	/** An initialize request answers 200 without a session, which makes it a usable probe. */
	private static final String INITIALIZE = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":"
			+ "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},"
			+ "\"clientInfo\":{\"name\":\"probe\",\"version\":\"1\"}}}";

	@BeforeAll
	static void startServer() throws Exception {
		try (ServerSocket probe = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
			testPort = probe.getLocalPort();
		}
		InstanceScope.INSTANCE.getNode(McpPreferences.QUALIFIER).putInt(McpPreferences.KEY_PORT, testPort);
		McpServerService.getInstance().start();
		assertNotNull(endpoint(), "The server did not report an endpoint");
		createSampleProject();
		SMOKE_JAR = createSmokeBundleJar();
	}

	private static Path createSmokeBundleJar() throws Exception {
		Path path = Files.createTempFile("mcp-install-bundle-smoke", ".jar");
		path.toFile().deleteOnExit();
		Manifest manifest = new Manifest();
		Attributes main = manifest.getMainAttributes();
		main.putValue("Manifest-Version", "1.0");
		main.putValue("Bundle-ManifestVersion", "2");
		main.putValue("Bundle-SymbolicName", "org.mcp.smoke.installable");
		main.putValue("Bundle-Version", "0.0.1");
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(path), manifest)) {
			out.flush();
		}
		return path;
	}

	/** The Java tools need something to work on, otherwise they rightly refuse. */
	private static void createSampleProject() throws Exception {
		IProject project = ResourcesPlugin.getWorkspace().getRoot().getProject(PROJECT);
		project.create(new NullProgressMonitor());
		project.open(new NullProgressMonitor());
		IProjectDescription description = project.getDescription();
		description.setNatureIds(new String[] { JavaCore.NATURE_ID });
		project.setDescription(description, new NullProgressMonitor());

		IFolder source = project.getFolder("src");
		source.create(false, true, new NullProgressMonitor());
		IJavaProject javaProject = JavaCore.create(project);
		javaProject.setRawClasspath(new IClasspathEntry[] { JavaCore.newSourceEntry(source.getFullPath()),
				JavaRuntime.getDefaultJREContainerEntry() }, project.getFolder("bin").getFullPath(),
				new NullProgressMonitor());
		javaProject.getPackageFragmentRoot(source).createPackageFragment("example", false, new NullProgressMonitor())
				.createCompilationUnit("Sample.java", """
						package example;

						public class Sample {
							void run() {
							}
						}
						""", false, new NullProgressMonitor());
		// one unused import, so the quick fix smoke test has a problem to fix
		javaProject.getPackageFragmentRoot(source).getPackageFragment("example").createCompilationUnit(
				"QuickFixSample.java", """
						package example;

						import java.util.Map;

						public class QuickFixSample {
						}
						""", false, new NullProgressMonitor());
		Path empty = Files.createTempDirectory("mcp-endpoint-test");
		empty.toFile().deleteOnExit();
		project.getFile("smoke.target").create("""
				<?xml version="1.0" encoding="UTF-8" standalone="no"?>
				<?pde version="3.8"?>
				<target name="MCP smoke target" sequenceNumber="1">
				<locations>
				<location path="%s" type="Directory"/>
				</locations>
				</target>
				""".formatted(empty.toAbsolutePath()).getBytes(StandardCharsets.UTF_8),
				org.eclipse.core.resources.IResource.NONE, new NullProgressMonitor());
		// a second write, so the local history tools have a version to work with
		IFile target = project.getFile("smoke.target");
		target.setContents(target.readAllBytes(), org.eclipse.core.resources.IResource.KEEP_HISTORY,
				new NullProgressMonitor());
		project.getFile("pixel.png").create(PIXEL, org.eclipse.core.resources.IResource.NONE, new NullProgressMonitor());
		project.build(IncrementalProjectBuilder.FULL_BUILD, new NullProgressMonitor());
	}

	/** Read live, because regenerating the token replaces it. */
	private static McpEndpoint endpoint() {
		return McpServerService.getInstance().getEndpoint();
	}

	@AfterAll
	static void stopServer() throws Exception {
		IProject project = ResourcesPlugin.getWorkspace().getRoot().getProject(PROJECT);
		if (project.exists()) {
			project.delete(true, true, new NullProgressMonitor());
		}
		McpServerService.getInstance().stop();
		InstanceScope.INSTANCE.getNode(McpPreferences.QUALIFIER).remove(McpPreferences.KEY_PORT);
		InstanceScope.INSTANCE.getNode(McpPreferences.QUALIFIER).flush();
	}

	/** A stateless client never ends a session, so it would count as a second client for a minute. */
	@AfterEach
	void forgetClients() {
		ActiveSessions.clear();
	}

	@Test
	void theQueryOfTheUrlSelectsACompactListAndTheToolSets() throws Exception {
		long full;
		try (McpSyncClient client = connect()) {
			full = client.listTools().tools().stream()
					.mapToLong(tool -> tool.description().length() + tool.inputSchema().toString().length()).sum();
		}
		try (McpSyncClient client = connect("?compact=1")) {
			List<Tool> tools = client.listTools().tools();
			long compact = tools.stream()
					.mapToLong(tool -> tool.description().length() + tool.inputSchema().toString().length()).sum();
			assertTrue(compact < full * 0.95, "compact " + compact + " of " + full);
			assertTrue(tools.stream().anyMatch(tool -> tool.name().equals("eclipse_run_command")));
		}
		try (McpSyncClient client = connect("?compact=2")) {
			long minimal = client.listTools().tools().stream()
					.mapToLong(tool -> tool.description().length() + tool.inputSchema().toString().length()).sum();
			assertTrue(minimal < full * 0.75, "minimal " + minimal + " of " + full);
		}
		try (McpSyncClient client = connect("?toolsets=java&exclude=eclipse_find_references")) {
			List<String> served = client.listTools().tools().stream().map(Tool::name).toList();
			assertFalse(served.contains("eclipse_run_command"), served.toString());
			assertFalse(served.contains("eclipse_find_references"), served.toString());
			assertTrue(served.contains("eclipse_find_implementations"), served.toString());
			assertTrue(served.contains("eclipse_get_problems"), "A tool in no set is always published");
		}
		try (McpSyncClient client = connect()) {
			assertTrue(client.listTools().tools().stream().anyMatch(tool -> tool.name().equals("eclipse_run_command")),
					"the plain URL keeps every tool");
		}
	}

	@Test
	void leavesOutTheExcludedTools() throws Exception {
		McpServerService service = McpServerService.getInstance();
		try {
			service.stop();
			System.setProperty(McpPreferences.EXCLUDED_TOOLS_PROPERTY, "eclipse_mark_log, ECLIPSE_get_problems");
			service.start();
			try (McpSyncClient client = connect()) {
				String instructions = client.initialize().instructions();
				List<String> served = client.listTools().tools().stream().map(Tool::name).toList();

				assertFalse(served.contains("eclipse_mark_log"), served.toString());
				assertFalse(served.contains("eclipse_get_problems"), served.toString());
				assertTrue(served.contains("eclipse_build"), served.toString());
				assertTrue(instructions.contains("The tools eclipse_get_problems, eclipse_mark_log are excluded"), instructions);
				// the sentence naming an excluded tool is dropped, and no tool set is blamed
				assertFalse(instructions.contains("eclipse_mark_log then"), instructions);
				assertFalse(instructions.contains("restricted to the tool sets"), instructions);
			}
		} finally {
			System.clearProperty(McpPreferences.EXCLUDED_TOOLS_PROPERTY);
			service.stop();
			service.start();
		}
	}

	@Test
	void publishesOnlyTheEnabledToolSets() throws Exception {
		McpServerService service = McpServerService.getInstance();
		try {
			service.stop();
			System.setProperty(McpPreferences.TOOL_SETS_PROPERTY, "java");
			service.start();
			try (McpSyncClient client = connect()) {
				String instructions = client.initialize().instructions();
				List<String> served = client.listTools().tools().stream().map(Tool::name).toList();

				assertTrue(served.contains("eclipse_find_references"), served.toString());
				assertTrue(served.contains("eclipse_get_problems"), "A tool in no set is always published");
				assertFalse(served.contains("eclipse_run_command"), served.toString());
				assertTrue(instructions.contains("restricted to the tool sets java"), instructions);
			}
		} finally {
			System.clearProperty(McpPreferences.TOOL_SETS_PROPERTY);
			service.stop();
			service.start();
		}
	}

	@Test
	void listensOnTheConfiguredLoopbackPort() {
		assertTrue(McpServerService.getInstance().isRunning());
		assertEquals(testPort, McpServerService.getInstance().getPort());
		assertEquals("http://127.0.0.1:%d/mcp".formatted(testPort), endpoint().url());
	}

	@Test
	void startsWithoutAPersistedPortAndPublishesTheAssignedPort() throws Exception {
		McpServerService service = McpServerService.getInstance();
		try (ServerTestState ignored = new ServerTestState()) {
			Files.deleteIfExists(portFile());
			int configuredPort = McpPreferences.getPort();
			try (ServerSocket blocker = new ServerSocket(configuredPort, 0, InetAddress.getByName("127.0.0.1"))) {
				System.setProperty(McpServerService.EPHEMERAL_PORT_PROPERTY, "true");
				service.start();

				int actualPort = service.getPort();
				assertTrue(actualPort > 0);
				assertNotEquals(configuredPort, actualPort);
				assertEquals(configuredPort, McpPreferences.getPort());
				assertTrue(service.isPortEphemeral());
				assertTrue(Files.readString(portFile()).contains("lastPort=" + actualPort));
				assertEquals("http://127.0.0.1:%d/mcp".formatted(actualPort), endpoint().url());
				String discovery = Files.readString(McpServerService.getEndpointFile());
				assertTrue(discovery.contains(endpoint().url()), "The discovery file should advertise the bound port");

				try (McpSyncClient client = connect()) {
					assertNotNull(client.initialize());
					assertFalse(client.listTools().tools().isEmpty());

					InstanceScope.INSTANCE.getNode(McpPreferences.QUALIFIER).putBoolean(McpPreferences.KEY_ENABLED, true);
					McpServerLifecycle.reconcile().join();
					assertEquals(actualPort, service.getPort(),
							"Applying the preferences must not move an ephemeral port");
					assertFalse(client.listTools().tools().isEmpty(), "The existing MCP session must remain usable");
				}
			}
		}
	}

	@Test
	void listensOnTheConfiguredAddressUntilThePreferenceIsRemoved() throws Exception {
		McpServerService service = McpServerService.getInstance();
		try (ServerTestState ignored = new ServerTestState()) {
			// every 127/8 address is loopback on Linux, so this exercises the wiring without opening the server to the network
			try (ServerSocket probe = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.2"))) {
				// bindable
			} catch (IOException e) {
				Assumptions.abort("127.0.0.2 cannot be bound here: " + e.getMessage());
			}
			Preferences preferences = InstanceScope.INSTANCE.getNode(McpPreferences.QUALIFIER);
			preferences.put(McpPreferences.KEY_BIND_ADDRESS, "127.0.0.2");
			preferences.putBoolean(McpPreferences.KEY_ENABLED, true);
			McpServerLifecycle.reconcile().join();

			assertEquals("127.0.0.2", service.getBindAddress());
			assertEquals("http://127.0.0.2:%d/mcp".formatted(testPort), endpoint().url());
			assertEquals(200, post("Bearer " + endpoint().token()), "the Host header naming the address is accepted");
			try (Socket loopback = new Socket()) {
				assertThrows(IOException.class, () -> loopback.connect(new InetSocketAddress("127.0.0.1", testPort), 2000));
			}

			preferences.remove(McpPreferences.KEY_BIND_ADDRESS);
			McpServerLifecycle.reconcile().join();

			assertEquals("127.0.0.1", service.getBindAddress());
			assertEquals("http://127.0.0.1:%d/mcp".formatted(testPort), endpoint().url());
			assertEquals(200, post("Bearer " + endpoint().token()));
		}
	}

	@Test
	void blamesTheListenAddressRatherThanThePort() throws Exception {
		McpServerService service = McpServerService.getInstance();
		try (ServerTestState ignored = new ServerTestState()) {
			InstanceScope.INSTANCE.getNode(McpPreferences.QUALIFIER).put(McpPreferences.KEY_BIND_ADDRESS, "192.0.2.1");

			assertThrows(McpServerException.class, service::start);
			assertFalse(service.isRunning());
			assertFalse(service.isLastErrorPortFailure(), service.getLastError());
			assertTrue(service.getLastError().contains("listen address 192.0.2.1"), service.getLastError());
		}
	}

	@Test
	void reusesTheSavedPortAfterShutdown() throws Exception {
		McpServerService service = McpServerService.getInstance();
		try (ServerTestState ignored = new ServerTestState()) {
			Files.deleteIfExists(portFile());
			System.setProperty(McpServerService.EPHEMERAL_PORT_PROPERTY, "true");
			service.start();
			int previousPort = service.getPort();
			assertTrue(Files.readString(portFile()).contains("lastPort=" + previousPort));

			service.stop();
			assertTrue(Files.exists(portFile()), "Normal shutdown must preserve the saved port");
			service.start();

			assertEquals(previousPort, service.getPort());
			assertTrue(service.isPortEphemeral());
			try (McpSyncClient client = connect()) {
				assertNotNull(client.initialize());
				assertFalse(client.listTools().tools().isEmpty());
			}
		}
	}

	@Test
	void fallsBackWhenTheSavedPortIsOccupied() throws Exception {
		McpServerService service = McpServerService.getInstance();
		try (ServerTestState ignored = new ServerTestState();
				ServerSocket blocker = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
			int occupiedPort = blocker.getLocalPort();
			Files.writeString(portFile(), "lastPort=" + occupiedPort + System.lineSeparator());
			System.setProperty(McpServerService.EPHEMERAL_PORT_PROPERTY, "true");
			service.start();

			int actualPort = service.getPort();
			assertTrue(actualPort > 0);
			assertNotEquals(occupiedPort, actualPort);
			assertTrue(service.isPortEphemeral());
			assertTrue(Files.readString(portFile()).contains("lastPort=" + actualPort));
			String discovery = Files.readString(McpServerService.getEndpointFile());
			assertTrue(discovery.contains("\"listening\""), discovery);
			assertFalse(discovery.contains("\"failed\""), discovery);
			assertTrue(discovery.contains(endpoint().url()), discovery);

			try (McpSyncClient client = connect()) {
				assertNotNull(client.initialize());
				assertFalse(client.listTools().tools().isEmpty());
			}
		}
	}

	@Test
	void ignoresCorruptedOrInvalidSavedPorts() throws Exception {
		McpServerService service = McpServerService.getInstance();
		int configuredPort = McpPreferences.getPort();
		List<String> invalidFiles = List.of("lastPort=not-a-number\n", "lastPort=65536\n",
				"lastPort=" + "\\" + "uZZZZ\n");
		try (ServerTestState ignored = new ServerTestState();
				ServerSocket blocker = new ServerSocket(configuredPort, 0, InetAddress.getByName("127.0.0.1"))) {
			System.setProperty(McpServerService.EPHEMERAL_PORT_PROPERTY, "true");
			for (String invalidFile : invalidFiles) {
				Files.writeString(portFile(), invalidFile);
				service.start();

				assertTrue(service.getPort() > 0);
				assertNotEquals(configuredPort, service.getPort());
				assertTrue(Files.readString(portFile()).contains("lastPort=" + service.getPort()));
				service.stop();
			}
		}
	}

	@Test
	void fixedPortModeIgnoresSavedPortForBinding() throws Exception {
		McpServerService service = McpServerService.getInstance();
		int configuredPort = McpPreferences.getPort();
		int savedPort = McpServerService.findFreePort(configuredPort);
		assertTrue(savedPort > configuredPort, "Expected a distinct available port for the persisted value");
		try (ServerTestState ignored = new ServerTestState()) {
			String savedValue = "lastPort=" + savedPort + System.lineSeparator();
			Files.writeString(portFile(), savedValue);
			System.clearProperty(McpServerService.EPHEMERAL_PORT_PROPERTY);
			service.start();

			assertEquals(configuredPort, service.getPort());
			assertFalse(service.isPortEphemeral());
			assertTrue(Files.readString(portFile()).contains("lastPort=" + configuredPort));
			try (McpSyncClient client = connect()) {
				assertNotNull(client.initialize());
				assertFalse(client.listTools().tools().isEmpty());
			}
		}
	}

	@Test
	void ephemeralModeDoesNotReuseTheConfiguredFixedPort() throws Exception {
		McpServerService service = McpServerService.getInstance();
		int configuredPort = McpPreferences.getPort();
		AtomicBoolean attemptedSavedPort = new AtomicBoolean();
		ILog log = Platform.getLog(FrameworkUtil.getBundle(McpServerService.class));
		ILogListener listener = (status, pluginId) -> {
			if (status.getMessage().startsWith("Saved port ")) {
				attemptedSavedPort.set(true);
			}
		};
		log.addLogListener(listener);
		try {
			try (ServerTestState ignored = new ServerTestState();
					ServerSocket blocker = new ServerSocket(configuredPort, 0, InetAddress.getByName("127.0.0.1"))) {
				Files.writeString(portFile(), "lastPort=" + configuredPort + System.lineSeparator());
				System.setProperty(McpServerService.EPHEMERAL_PORT_PROPERTY, "true");
				service.start();

				assertFalse(attemptedSavedPort.get(), "The configured port must be skipped without a bind attempt");
				assertNotEquals(configuredPort, service.getPort());
				assertTrue(service.isPortEphemeral());
				assertTrue(Files.readString(portFile()).contains("lastPort=" + service.getPort()));
				try (McpSyncClient client = connect()) {
					assertNotNull(client.initialize());
					assertFalse(client.listTools().tools().isEmpty());
				}
			}
		} finally {
			log.removeLogListener(listener);
		}
	}

	@Test
	void failedFixedPortStartupDoesNotOverwriteTheSavedPort() throws Exception {
		McpServerService service = McpServerService.getInstance();
		try (ServerTestState ignored = new ServerTestState();
				ServerSocket blocker = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
			String savedValue = "lastPort=43210" + System.lineSeparator();
			Files.writeString(portFile(), savedValue);
			System.clearProperty(McpServerService.EPHEMERAL_PORT_PROPERTY);
			InstanceScope.INSTANCE.getNode(McpPreferences.QUALIFIER).putInt(McpPreferences.KEY_PORT,
					blocker.getLocalPort());

			assertThrows(McpServerException.class, service::start);
			assertEquals(savedValue, Files.readString(portFile()));
		}
	}

	@Test
	void suggestsAFreePortPastAnOccupiedOne() throws Exception {
		// the running server holds testPort, the first port the search looks at
		int free = McpServerService.findFreePort(testPort - 1);
		assertTrue(free > testPort, "Expected a port after the occupied " + testPort + ", got " + free);
		try (ServerSocket socket = new ServerSocket(free, 0, InetAddress.getLoopbackAddress())) {
			assertEquals(free, socket.getLocalPort());
		}
	}

	@Test
	void flagsAnOccupiedPortAsAPortFailure() throws Exception {
		McpServerService service = McpServerService.getInstance();
		service.stop();
		try (ServerSocket blocker = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
			InstanceScope.INSTANCE.getNode(McpPreferences.QUALIFIER).putInt(McpPreferences.KEY_PORT,
					blocker.getLocalPort());
			assertThrows(McpServerException.class, service::start);
			assertTrue(service.isLastErrorPortFailure());
			// a client waiting for the discovery file learns why, instead of timing out
			String content = Files.readString(McpServerService.getEndpointFile());
			assertTrue(content.contains("\"failed\""), "expected a failed record, got " + content);
			assertTrue(content.contains(String.valueOf(blocker.getLocalPort())), "and the port it wanted: " + content);
		} finally {
			InstanceScope.INSTANCE.getNode(McpPreferences.QUALIFIER).putInt(McpPreferences.KEY_PORT, testPort);
			service.start();
		}
	}

	@Test
	void waitsForAPortThatComesFreeShortly() throws Exception {
		McpServerService service = McpServerService.getInstance();
		service.stop();
		ServerSocket blocker = new ServerSocket(0, 0, InetAddress.getLoopbackAddress());
		int port = blocker.getLocalPort();
		// what a runtime IDE meets when the one before it is still closing its socket
		Thread release = new Thread(() -> {
			try {
				Thread.sleep(2000);
				blocker.close();
			} catch (Exception e) {
				// the start below fails then, which is the assertion
			}
		});
		try {
			InstanceScope.INSTANCE.getNode(McpPreferences.QUALIFIER).putInt(McpPreferences.KEY_PORT, port);
			release.start();
			service.start();
			assertEquals(port, service.getPort());
		} finally {
			release.join();
			blocker.close();
			service.stop();
			InstanceScope.INSTANCE.getNode(McpPreferences.QUALIFIER).putInt(McpPreferences.KEY_PORT, testPort);
			service.start();
		}
	}

	@Test
	void writesTheDiscoveryFile() throws Exception {
		String content = Files.readString(McpServerService.getEndpointFile());
		assertTrue(content.contains(endpoint().url()), "The endpoint file should carry the URL: " + content);
		assertTrue(content.contains(endpoint().token()), "The endpoint file should carry the token");
		assertTrue(content.contains("\"listening\""), "and say that it is listening: " + content);
	}

	@Test
	void recordsThatTheServerStoppedRatherThanRemovingTheFile() throws Exception {
		McpServerService service = McpServerService.getInstance();
		try {
			service.stop();
			String content = Files.readString(McpServerService.getEndpointFile());
			// a missing file cannot be told from one that was never written, and the
			// case that matters is a self update that stops this bundle and does not
			// finish: nothing else is left to say what happened
			assertTrue(content.contains("\"stopped\""), "expected a stopped record, got " + content);
			assertFalse(content.contains("\"url\""), "a stopped record should not advertise a URL: " + content);
		} finally {
			service.start();
		}
	}

	@Test
	void rejectsRequestsWithoutTheBearerToken() throws Exception {
		assertEquals(401, post(null));
		assertEquals(401, post("Bearer not-the-token"));
	}

	@Test
	void initializesAndListsEveryRegisteredTool() throws Exception {
		try (McpSyncClient client = connect()) {
			assertNotNull(client.initialize());
			List<String> served = client.listTools().tools().stream().map(Tool::name).sorted().toList();
			List<String> registered = McpToolRegistry.getInstance().getTools().stream().map(IMcpTool::getName).sorted()
					.toList();
			assertEquals(registered, served);
		}
	}

	@Test
	void callsEveryRegisteredTool() throws Exception {
		try (McpSyncClient client = connect()) {
			client.initialize();
			for (Tool tool : client.listTools().tools()) {
				CallToolResult result = client.callTool(new CallToolRequest(tool.name(), arguments(tool.name())));
				assertFalse(result.content().isEmpty(), tool.name() + " returned no content");
				assertTrue(result.content().get(0) instanceof TextContent,
						tool.name() + " returned something other than text");
				assertNotEquals(Boolean.TRUE, result.isError(),
						tool.name() + " failed: " + ((TextContent) result.content().get(0)).text());
			}
		}
	}

	@Test
	void answersAnUnknownSessionWithAJsonRpcErrorRatherThanAJavaException() throws Exception {
		HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(endpoint().url()))
				.header("Authorization", "Bearer " + endpoint().token()).header("Content-Type", "application/json")
				.header("Accept", "application/json, text/event-stream").header("Mcp-Session-Id", "no-such-session")
				.POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
				.build(), HttpResponse.BodyHandlers.ofString());

		assertEquals(404, response.statusCode());
		assertFalse(response.body().contains("stackTrace"), response.body());
		assertTrue(response.body().contains("\"jsonrpc\""), response.body());
		assertTrue(response.body().contains("initialize a new one"), response.body());
	}

	@Test
	void answersAMissingSessionIdAsAnInvalidRequest() throws Exception {
		HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(endpoint().url()))
				.header("Authorization", "Bearer " + endpoint().token()).header("Content-Type", "application/json")
				.header("Accept", "application/json, text/event-stream")
				.POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
				.build(), HttpResponse.BodyHandlers.ofString());

		assertEquals(400, response.statusCode());
		assertTrue(response.body().contains("-32600"), response.body());
	}

	@Test
	void reportsSchemaViolationsInEnglishWhateverTheLocale() throws Exception {
		Locale previous = Locale.getDefault();
		Locale.setDefault(Locale.GERMAN);
		try (McpSyncClient client = connect()) {
			client.initialize();
			CallToolResult result = client.callTool(new CallToolRequest("eclipse_log_status", Map.of()));

			assertEquals(Boolean.TRUE, result.isError());
			String text = ((TextContent) result.content().get(0)).text();
			assertTrue(text.contains("required property 'message' not found"), text);
		} finally {
			Locale.setDefault(previous);
		}
	}

	@Test
	void returnsAnImageAsImageContent() throws Exception {
		try (McpSyncClient client = connect()) {
			client.initialize();
			CallToolResult result = client.callTool(new CallToolRequest("eclipse_read_image", Map.of("path", IMAGE)));

			assertNotEquals(Boolean.TRUE, result.isError());
			assertEquals(2, result.content().size(), result.content().toString());
			assertTrue(((TextContent) result.content().get(0)).text().contains("\"width\":1"));
			ImageContent image = (ImageContent) result.content().get(1);
			assertEquals("image/png", image.mimeType());
			assertArrayEquals(PIXEL, Base64.getDecoder().decode(image.data()));
		}
	}

	@Test
	void refusesTheMostRecentDefaultWhileASecondClientIsConnected() throws Exception {
		try (McpSyncClient first = connect(); McpSyncClient second = connect()) {
			first.initialize();
			second.initialize();

			CallToolResult result = first
					.callTool(new CallToolRequest("eclipse_get_build_status", Map.of()));

			// the registries are global, so "the most recent build" may be the other
			// client's and the wrong answer looks exactly like a right one
			assertEquals(Boolean.TRUE, result.isError(), "expected a refusal");
			String text = ((TextContent) result.content().get(0)).text();
			assertTrue(text.contains("MCP sessions or clients"), text);
			// sessions, not clients: a client opening one per call and never ending it
			// otherwise reads as a room full of other agents
			assertTrue(text.contains("HTTP DELETE"), "the refusal should say how a session ends: " + text);
			assertTrue(text.contains("buildId"), "the refusal should name the argument to pass: " + text);
		}
	}

	@Test
	void publishesTheToolAnnotationsInBothGenerationsAndInACompactList() throws Exception {
		try (McpSyncClient client = connect("?compact=2")) {
			Map<String, Tool> tools = client.listTools().tools().stream()
					.collect(Collectors.toMap(Tool::name, Function.identity()));
			var read = tools.get("eclipse_list_projects").annotations();
			assertEquals(Boolean.TRUE, read.readOnlyHint());
			assertEquals(Boolean.FALSE, read.openWorldHint());
			assertNull(read.destructiveHint(), "a read tool leaves out the hints it implies");
			var command = tools.get("eclipse_run_command").annotations();
			assertEquals(Boolean.FALSE, command.readOnlyHint());
			assertEquals(Boolean.TRUE, command.destructiveHint());
			assertEquals(Boolean.TRUE, command.openWorldHint());
		}
		var stateless = connectStateless("stateless-probe").tools().list().tools().stream()
				.filter(tool -> tool.name().equals("eclipse_build")).findFirst().orElseThrow().annotations();
		assertEquals(Boolean.FALSE, stateless.readOnlyHint());
		assertEquals(Boolean.FALSE, stateless.destructiveHint());
		assertEquals(Boolean.TRUE, stateless.idempotentHint());
		assertEquals(Boolean.FALSE, stateless.openWorldHint());
	}

	@Test
	void discoversAndListsEveryRegisteredToolStatelesslyInNameOrder() throws Exception {
		var client = connectStateless("stateless-probe");
		var discovered = client.discover();
		assertTrue(discovered.supportedVersions().contains(STATELESS_VERSION), discovered.toString());
		assertNotNull(discovered.capabilities().tools(), "tools are not advertised");
		assertTrue(discovered.instructions().contains("eclipse_"), discovered.instructions());

		List<String> served = client.tools().list().tools().stream()
				.map(io.modelcontextprotocol.modern.McpSchema.Tool::name).toList();
		List<String> registered = McpToolRegistry.getInstance().getTools().stream().map(IMcpTool::getName).sorted()
				.toList();
		assertEquals(registered, served);
	}

	@Test
	void callsAToolStatelesslyAndReturnsItsImage() throws Exception {
		var client = connectStateless("stateless-probe");
		var result = client.tool("eclipse_read_image").arguments(Map.of("path", IMAGE)).call();

		assertNotEquals(Boolean.TRUE, result.isError(), result.toString());
		assertEquals(2, result.content().size(), result.content().toString());
		var text = (io.modelcontextprotocol.modern.McpSchema.TextContent) result.content().get(0);
		assertTrue(text.text().contains("\"width\":1"), text.text());
		var image = (io.modelcontextprotocol.modern.McpSchema.ImageContent) result.content().get(1);
		assertEquals("image/png", image.mimeType());
		assertArrayEquals(PIXEL, Base64.getDecoder().decode(image.data()));
	}

	@Test
	void reportsSchemaViolationsStatelesslyAsAToolError() throws Exception {
		var client = connectStateless("stateless-probe");
		var result = client.tool("eclipse_log_status").arguments(Map.of()).call();

		assertEquals(Boolean.TRUE, result.isError());
		var text = (io.modelcontextprotocol.modern.McpSchema.TextContent) result.content().get(0);
		assertTrue(text.text().contains("message"), text.text());
	}

	@Test
	void rejectsAStatelessCallWhoseNameHeaderIsMissing() throws Exception {
		HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(endpoint().url()))
				.header("Authorization", "Bearer " + endpoint().token()).header("Content-Type", "application/json")
				.header("Accept", "application/json, text/event-stream").header("Mcp-Method", "tools/call")
				.header("MCP-Protocol-Version", STATELESS_VERSION)
				.POST(HttpRequest.BodyPublishers.ofString(("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":"
						+ "{\"name\":\"eclipse_list_projects\",\"arguments\":{},\"_meta\":{"
						+ "\"io.modelcontextprotocol/protocolVersion\":\"%s\","
						+ "\"io.modelcontextprotocol/clientCapabilities\":{}}}}").formatted(STATELESS_VERSION)))
				.build(), HttpResponse.BodyHandlers.ofString());

		assertEquals(400, response.statusCode(), response.body());
		assertTrue(response.body().contains("Mcp-Name"), response.body());
	}

	@Test
	void answersALegacyInitializeAndAStatelessDiscoverOnTheSameEndpoint() throws Exception {
		assertEquals(200, post("Bearer " + endpoint().token()));
		var client = connectStateless("stateless-probe");
		assertNotNull(client.discover());
	}

	@Test
	void countsAStatelessClientAsASecondClient() throws Exception {
		var statelessClient = connectStateless("another-agent");
		try (McpSyncClient sessionClient = connect()) {
			sessionClient.initialize();
			statelessClient.tools().list();

			CallToolResult result = sessionClient.callTool(new CallToolRequest("eclipse_get_build_status", Map.of()));

			assertEquals(Boolean.TRUE, result.isError(), "expected a refusal");
			String text = ((TextContent) result.content().get(0)).text();
			assertTrue(text.contains("2026-07-28"), "the refusal should say how a stateless client is counted: " + text);
		}
	}

	@Test
	void refusesTheImplicitDefaultToASingleStatelessClient() throws Exception {
		var client = connectStateless("only-agent");

		var result = client.tool("eclipse_get_build_status").arguments(Map.of()).call();

		assertEquals(Boolean.TRUE, result.isError(), "a stateless client cannot be told from a copy of itself");
		String text = ((io.modelcontextprotocol.modern.McpSchema.TextContent) result.content().get(0)).text();
		assertTrue(text.contains("cannot be told from a second copy"), text);
	}

	@Test
	void reportsToolFailuresAsErrorResults() throws Exception {
		try (McpSyncClient client = connect()) {
			client.initialize();
			for (String name : WRITES_FILES) {
				// content only where the schema has it: an unknown argument would be
				// refused by the validator, and the refusal under test is the tool's
				Map<String, Object> arguments = switch (name) {
					case "eclipse_write_file" -> Map.of("path", "/no-such-project/src/Nothing.java", "content", "nothing");
					case "eclipse_apply_quick_fix" -> Map.of("path", "/no-such-project/src/Nothing.java", "problemId",
							Integer.valueOf(1), "offset", Integer.valueOf(0), "fix", "Nothing", "dryRun", Boolean.FALSE);
					default -> Map.of("path", "/no-such-project/src/Nothing.java");
				};
				CallToolResult result = client.callTool(new CallToolRequest(name, arguments));
				assertEquals(Boolean.TRUE, result.isError(), name + " should report a missing file as an error");
				assertTrue(result.content().get(0) instanceof TextContent, name + " should explain itself in text");
			}
		}
	}

	@Test
	void keepsTheTokenAcrossRestarts() throws Exception {
		String before = endpoint().token();
		McpServerService.getInstance().stop();
		McpServerService.getInstance().start();
		assertEquals(before, endpoint().token(), "The token should survive a restart of the server");
	}

	@Test
	void keepsTheTokenOutOfTheRealUserScopeLocation() {
		// this test class regenerates the token, and user scope is shared by every
		// Eclipse this user runs, so without the redirect it would replace the token
		// the developer's own IDE is serving
		assertNotNull(System.getProperty("com.vogella.eclipse.mcp.tokenDirectory"),
				"The tests have to redirect the token away from ~/.eclipse; see the surefire argLine");
	}

	@Test
	void regeneratingTheTokenReplacesItAndKeepsTheServerRunning() throws Exception {
		String before = endpoint().token();
		McpServerService.getInstance().regenerateToken();
		assertNotEquals(before, endpoint().token(), "The token should have changed");
		assertTrue(McpServerService.getInstance().isRunning(), "The server should still be running");
		assertEquals(401, post("Bearer " + before), "The old token should no longer be accepted");
		assertEquals(200, post("Bearer " + endpoint().token()), "The new token should be accepted");
	}

	/**
	 * Arguments that let every tool produce a real answer rather than a "missing argument"
	 * error, so that the round trip is actually exercised.
	 */
	private static Map<String, Object> arguments(String toolName) {
		return switch (toolName) {
		case "eclipse_get_type_hierarchy", "eclipse_get_source", "eclipse_get_outline" ->
			Map.of("typeName", "java.lang.Object");
		// scoped to the fixture: a binary type is searched by name, so asking for
		// references to java.lang.Object walks the whole workspace
		case "eclipse_find_references" -> Map.of("typeName", "example.Sample", "project", PROJECT);
		case "eclipse_search_types" -> Map.of("pattern", "java.lang.Object");
		case "eclipse_get_preferences" -> Map.of("qualifier", "org.eclipse.core.resources");
		// writes one entry into the test IDE's own log, which is what the tool is for
		case "eclipse_log_status" -> Map.of("message", "written by the smoke test");
		case "eclipse_refresh", "eclipse_get_classpath" -> Map.of("project", PROJECT);
		// a dry run against the fixture, so the smoke test edits nothing
		case "eclipse_edit_file" -> Map.of("path", "/" + PROJECT + "/src/example/Sample.java",
				"oldText", "class Sample", "newText", "class Sample", "dryRun", Boolean.TRUE);
		// nothing has the fixture open, so this answers workingCopy false and edits nothing
		case "eclipse_edit_working_copy" -> Map.of("path", SAMPLE, "oldText", "class Sample", "newText", "class Sample");
		// dry run: the smoke test must not launch a JVM
		case "eclipse_run_tests" -> Map.of("project", PROJECT, "dryRun", Boolean.TRUE);
		case "eclipse_open" -> Map.of("path", SAMPLE);
		// headless, so there is no part to capture; a named one keeps the refusal specific
		case "eclipse_screenshot" -> Map.of("target", "part", "part", "org.eclipse.ui.views.ProblemView");
		// scoped to the fixture: an unscoped search for a JDK method walks the whole
		// workspace and outruns the client timeout on a slow machine
		case "eclipse_get_call_hierarchy" ->
			Map.of("typeName", "example.Sample", "methodName", "run", "project", PROJECT, "depth", 1);
		case "eclipse_find_implementations" -> Map.of("typeName", "example.Sample", "project", PROJECT);
		case "eclipse_find_affected_tests", "eclipse_analyze_change_impact" -> Map.of("files", List.of(SAMPLE));
		// a dry run against the sample type, so the smoke test renames nothing
		case "eclipse_rename" -> Map.of("typeName", "example.Sample", "newName", "Renamed");
		case "eclipse_set_preference" ->
			Map.of("qualifier", "org.eclipse.core.runtime", "key", "mcp.server.smoke.test", "value", "yes");
		// a dry run against a name that matches nothing, so the smoke test changes nothing
		case "eclipse_set_project_state" -> Map.of("state", "open", "namePattern", "no-such-project-*");
		case "eclipse_organize_imports", "eclipse_format" -> Map.of("path", SAMPLE);
		case "eclipse_read_file", "eclipse_read_working_copy", "eclipse_get_local_history" -> Map.of("path", SAMPLE);
		// a dry run, so the smoke test restores nothing
		case "eclipse_restore_local_history" -> Map.of("path", TARGET, "dryRun", Boolean.TRUE);
		case "eclipse_read_image" -> Map.of("path", IMAGE);
		case "eclipse_resolve_path" -> Map.of("of", List.of(PROJECT));
		// a name nothing matches, so the smoke test removes nothing even by accident
		case "eclipse_remove_project" -> Map.of("namePattern", "no-such-project-*");
		// the fixture's own directory: it has a .project and its name is already taken,
		// so the tool reports that rather than importing anything
		case "eclipse_import_project" -> Map.of("location", org.eclipse.core.resources.ResourcesPlugin.getWorkspace()
				.getRoot().getLocation().append(PROJECT).toOSString());
		// a name nothing has, so the search runs over every scope and finds nothing
		case "eclipse_find_resources" -> Map.of("namePattern", "no-such-icon-*.svg");
		// an id nothing matches, so the smoke test hides nothing persistently
		case "eclipse_set_model_visibility" -> Map.of("elementId", "no.such.model.element", "visible", Boolean.TRUE);
		// a dry run: a real save in the test runtime runs every save participant, and
		// one of them failing left later tests in this same runtime failing too
		case "eclipse_save_workspace" -> Map.of("mode", "snapshot");
		// one second, because the smoke test must not sit through a build
		case "eclipse_wait_until_quiet" -> Map.of("timeoutSeconds", Integer.valueOf(1));
		// headless, so there is no folder to select in; a named path keeps the refusal specific
		case "eclipse_select_tab" -> Map.of("part", "org.eclipse.ui.views.ProblemView", "path", "0/i0");
		// a dry run against the fixture, so no compliance is actually written
		case "eclipse_set_java_version" -> Map.of("version", "21", "project", PROJECT);
		// a command that does nothing, in the temporary directory the setup allows
		case "eclipse_run_command" -> Map.of("args", List.of("true"), "directory",
				System.getProperty("java.io.tmpdir"), "wait", Boolean.TRUE);
		// a dry run, so the smoke test writes nothing
		case "eclipse_write_file" -> Map.of("path", "/%s/written.txt".formatted(PROJECT), "content", "smoke\n",
				"dryRun", Boolean.TRUE);
		// resolveOnly against an empty directory: nothing is downloaded, and the
		// target platform of the test IDE stays what it was
		case "eclipse_set_target_platform" -> Map.of("file", TARGET, "resolveOnly", Boolean.TRUE, "timeoutSeconds", 60);
		// dryRun defaults true, so the smoke test rewrites nothing
		case "eclipse_remove_unused_imports" -> Map.of("path", SAMPLE);
		// dryRun defaults true, so the smoke test removes nothing
		case "eclipse_apply_quick_fix" -> Map.of("path", QUICK_FIX_SAMPLE, "problemId", IProblem.UnusedImport,
				"line", 3, "fix", "Remove unused import");
		case "eclipse_get_quick_fixes" -> Map.of("path", QUICK_FIX_SAMPLE);
		// dryRun defaults true, so the smoke test transforms nothing
		case "eclipse_clean_up" -> Map.of("path", SAMPLE, "cleanUps", List.of("cleanup.remove_unused_imports"));
		// dryRun defaults true, so the smoke test deletes nothing; naming the fixture
		// type keeps the refusal specific rather than a resolution failure
		case "eclipse_delete" -> Map.of("typeName", "example.Sample");
		// a dry run against a throwaway jar, so the smoke test installs nothing
		case "eclipse_install_bundle" -> Map.of("jar", SMOKE_JAR.toString(), "dryRun", Boolean.TRUE);
		// scoped to the fixture: an unscoped text search reads every file in the
		// workspace and outruns the client timeout
		case "eclipse_search_text" -> Map.of("pattern", "class", "projects", List.of(PROJECT));
		case "eclipse_get_code_metrics" -> Map.of("projects", List.of(PROJECT));
		default -> Map.of();
		};
	}

	@Test
	void advertisesTheSkillsAndTasksExtensionsOnDiscover() throws Exception {
		var extensions = connectStateless("stateless-probe").discover().capabilities().extensions();

		assertNotNull(extensions, "no extensions advertised");
		assertTrue(extensions.containsKey("io.modelcontextprotocol/skills"), extensions.toString());
		assertTrue(extensions.containsKey("io.modelcontextprotocol/tasks"), extensions.toString());
	}

	@Test
	void listsOnlySkillsWhoseToolsArePublishedAndServesTheirFiles() throws Exception {
		Map<?, ?> listed = (Map<?, ?>) statelessCall("skills/list", null, "{}", false).get("result");
		List<?> skills = (List<?>) listed.get("skills");
		List<?> names = skills.stream().map(skill -> ((Map<?, ?>) ((Map<?, ?>) skill).get("frontmatter")).get("name"))
				.toList();
		assertTrue(names.contains("eclipse-java-fix-loop"), names.toString());
		assertEquals("complete", listed.get("resultType"));
		assertNotNull(listed.get("ttlMs"));

		String uri = "skill://eclipse-java-fix-loop/SKILL.md";
		Map<?, ?> entry = (Map<?, ?>) ((Map<?, ?>) statelessCall("skills/get", null,
				"{\"uri\":\"%s\"}".formatted(uri), false).get("result")).get("skill");
		Map<?, ?> file = (Map<?, ?>) ((List<?>) entry.get("resources")).get(0);
		assertEquals(uri, file.get("uri"));

		var read = connectStateless("stateless-probe").resource(uri).read();
		String text = ((io.modelcontextprotocol.modern.McpSchema.TextResourceContents) read.contents().get(0)).text();
		byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
		assertEquals(((Number) file.get("size")).longValue(), bytes.length);
		assertEquals(file.get("digest"), "sha256:" + java.util.HexFormat.of()
				.formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)));
		assertTrue(text.startsWith("---\nname: eclipse-java-fix-loop\n"), text);

		Map<?, ?> unknown = (Map<?, ?>) statelessCall("skills/get", null, "{\"uri\":\"skill://nope/SKILL.md\"}", false)
				.get("error");
		assertEquals(-32602, ((Number) unknown.get("code")).intValue());
	}

	@Test
	void aSessionClientLearnsTheSkillsFromTheInstructionsAndReadsThem() throws Exception {
		String uri = "skill://eclipse-java-fix-loop/SKILL.md";
		try (McpSyncClient client = connect()) {
			String instructions = client.initialize().instructions();
			assertTrue(instructions.contains("eclipse-java-fix-loop (" + uri + "): "), instructions);
			assertTrue(instructions.contains("resources/read"), instructions);

			assertTrue(client.listResources().resources().stream().anyMatch(resource -> uri.equals(resource.uri())));
		}
		// by hand: the SDK client resolves the deduced contents type through a class loader a test bundle lacks
		Map<?, ?> read = (Map<?, ?>) sessionCall("resources/read", "{\"uri\":\"%s\"}".formatted(uri)).get("result");
		String text = (String) ((Map<?, ?>) ((List<?>) read.get("contents")).get(0)).get("text");
		assertTrue(text.startsWith("---\nname: eclipse-java-fix-loop\n"), text);
	}

	/** Opens a session of a session-based revision by hand and sends one request in it. */
	private static Map<?, ?> sessionCall(String method, String params) throws Exception {
		try (HttpClient client = HttpClient.newHttpClient()) {
			HttpResponse<String> initialized = client.send(sessionRequest(null,
					"{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"session-probe\",\"version\":\"1\"}}}"),
					HttpResponse.BodyHandlers.ofString());
			String session = initialized.headers().firstValue("Mcp-Session-Id").orElseThrow();
			client.send(sessionRequest(session, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"),
					HttpResponse.BodyHandlers.ofString());
			String answer = client.send(sessionRequest(session,
					"{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"%s\",\"params\":%s}".formatted(method, params)),
					HttpResponse.BodyHandlers.ofString()).body();
			client.send(HttpRequest.newBuilder(URI.create(endpoint().url()))
					.header("Authorization", "Bearer " + endpoint().token()).header("Mcp-Session-Id", session).DELETE()
					.build(), HttpResponse.BodyHandlers.discarding());
			String json = answer.strip().startsWith("{") ? answer
					: answer.lines().filter(line -> line.startsWith("data:")).map(line -> line.substring(5).strip())
							.reduce((first, last) -> last).orElse(answer);
			return (Map<?, ?>) com.vogella.eclipse.mcp.core.json.Json.parse(json);
		}
	}

	private static HttpRequest sessionRequest(String session, String body) {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(endpoint().url()))
				.header("Authorization", "Bearer " + endpoint().token()).header("Content-Type", "application/json")
				.header("Accept", "application/json, text/event-stream").POST(HttpRequest.BodyPublishers.ofString(body));
		if (session != null) {
			request.header("Mcp-Session-Id", session).header("MCP-Protocol-Version", "2025-06-18");
		}
		return request.build();
	}

	@Test
	void answersALongCallWithATaskTheClientPollsToItsResult() throws Exception {
		McpServerService service = McpServerService.getInstance();
		service.stop();
		System.setProperty(McpServerService.TASK_AFTER_PROPERTY, "0");
		try {
			service.start();
			String params = "{\"name\":\"eclipse_get_problems\",\"arguments\":{\"project\":\"%s\"}}".formatted(PROJECT);

			Map<?, ?> created = (Map<?, ?>) statelessCall("tools/call", "eclipse_get_problems", params, true)
					.get("result");
			assertEquals("task", created.get("resultType"), created.toString());
			assertEquals("working", created.get("status"));
			String taskId = (String) created.get("taskId");

			Map<?, ?> task = created;
			long deadline = System.nanoTime() + 30_000_000_000L;
			while ("working".equals(task.get("status")) && System.nanoTime() < deadline) {
				Thread.sleep(100);
				task = (Map<?, ?>) statelessCall("tasks/get", null, "{\"taskId\":\"%s\"}".formatted(taskId), true)
						.get("result");
				assertEquals("complete", task.get("resultType"));
			}
			assertEquals("completed", task.get("status"), task.toString());
			Map<?, ?> result = (Map<?, ?>) task.get("result");
			assertNotEquals(Boolean.TRUE, result.get("isError"), result.toString());
			assertFalse(((List<?>) result.get("content")).isEmpty());

			Map<?, ?> undeclared = (Map<?, ?>) statelessCall("tasks/get", null,
					"{\"taskId\":\"%s\"}".formatted(taskId), false).get("error");
			assertEquals(-32021, ((Number) undeclared.get("code")).intValue());
			Map<?, ?> unknown = (Map<?, ?>) statelessCall("tasks/get", null, "{\"taskId\":\"no-such-task\"}", true)
					.get("error");
			assertEquals(-32602, ((Number) unknown.get("code")).intValue());

			Map<?, ?> direct = (Map<?, ?>) statelessCall("tools/call", "eclipse_get_problems", params, false)
					.get("result");
			assertEquals("complete", direct.get("resultType"), "a client without the extension gets the result itself");
		} finally {
			System.clearProperty(McpServerService.TASK_AFTER_PROPERTY);
			service.stop();
			service.start();
		}
	}

	/**
	 * Sends one request of the 2026-07-28 revision by hand, for the methods the SDK's client
	 * does not know, and answers the JSON-RPC response.
	 */
	private static Map<?, ?> statelessCall(String method, String name, String params, boolean declareTasks)
			throws Exception {
		String capabilities = declareTasks ? "{\"extensions\":{\"io.modelcontextprotocol/tasks\":{}}}" : "{}";
		String meta = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"%s\",\"io.modelcontextprotocol/clientCapabilities\":%s}"
				.formatted(STATELESS_VERSION, capabilities);
		String body = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"%s\",\"params\":%s}".formatted(method,
				params.equals("{}") ? "{" + meta + "}" : params.substring(0, params.length() - 1) + "," + meta + "}");
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(endpoint().url()))
				.header("Authorization", "Bearer " + endpoint().token()).header("Content-Type", "application/json")
				.header("Accept", "application/json, text/event-stream").header("Mcp-Method", method)
				.header("MCP-Protocol-Version", STATELESS_VERSION).POST(HttpRequest.BodyPublishers.ofString(body));
		if (name != null) {
			request.header("Mcp-Name", name);
		}
		try (HttpClient client = HttpClient.newHttpClient()) {
			String answer = client.send(request.build(), HttpResponse.BodyHandlers.ofString()).body();
			String json = answer.strip().startsWith("{") ? answer
					: answer.lines().filter(line -> line.startsWith("data:")).map(line -> line.substring(5).strip())
							.reduce((first, last) -> last).orElse(answer);
			return (Map<?, ?>) com.vogella.eclipse.mcp.core.json.Json.parse(json);
		}
	}

	private static McpSyncClient connect() {
		return connect("");
	}

	/** A client of the endpoint with a query such as {@code ?compact=1}. */
	private static McpSyncClient connect(String query) {
		HttpClientStreamableHttpTransport transport = HttpClientStreamableHttpTransport
				.builder("http://127.0.0.1:%d".formatted(McpServerService.getInstance().getPort())).endpoint("/mcp" + query)
				.jsonMapper(new JacksonMcpJsonMapperSupplier().get())
				.httpRequestCustomizer((builder, method, uri, body, context) -> builder.header("Authorization",
						"Bearer " + endpoint().token()))
				.build();
		return McpClient.sync(transport).jsonSchemaValidator(schemaValidator()).build();
	}

	/** A stateless client of protocol 2026-07-28, which holds no connection state to close. */
	private static io.modelcontextprotocol.modern.client.McpSyncClient connectStateless(String clientName) {
		var transport = io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport
				.builder(endpoint().url()).jsonMapper(new JacksonMcpJsonMapperSupplier().get())
				.requestCustomizer((request, headers, context) -> {
					headers.set("Authorization", "Bearer " + endpoint().token());
					return reactor.core.publisher.Mono.empty();
				}).build();
		return io.modelcontextprotocol.modern.client.McpClient.sync(transport)
				.clientInfo(new io.modelcontextprotocol.modern.McpSchema.Implementation(clientName, null, "1", null, null,
						null))
				.jsonMapper(new JacksonMcpJsonMapperSupplier().get()).roundTimeout(java.time.Duration.ofSeconds(60))
				.build();
	}

	private static Path portFile() {
		return McpServerService.getEndpointFile().resolveSibling(PORT_FILE_NAME);
	}

	private static void restoreProperty(String name, String value) {
		if (value == null) {
			System.clearProperty(name);
		} else {
			System.setProperty(name, value);
		}
	}

	private static final class ServerTestState implements AutoCloseable {

		private final McpServerService service = McpServerService.getInstance();

		private final Preferences preferences;

		private final String ephemeralProperty;

		private final String portPreference;

		private final String enabledPreference;

		private final String bindAddressPreference;

		private final boolean wasRunning;

		private final boolean hadPortFile;

		private final String portFileContents;

		ServerTestState() throws IOException {
			preferences = InstanceScope.INSTANCE.getNode(McpPreferences.QUALIFIER);
			ephemeralProperty = System.getProperty(McpServerService.EPHEMERAL_PORT_PROPERTY);
			portPreference = preferences.get(McpPreferences.KEY_PORT, null);
			enabledPreference = preferences.get(McpPreferences.KEY_ENABLED, null);
			bindAddressPreference = preferences.get(McpPreferences.KEY_BIND_ADDRESS, null);
			wasRunning = service.isRunning();
			hadPortFile = Files.exists(portFile());
			portFileContents = hadPortFile ? Files.readString(portFile()) : null;
			service.stop();
		}

		@Override
		public void close() throws Exception {
			service.stop();
			try {
				restoreProperty(McpServerService.EPHEMERAL_PORT_PROPERTY, ephemeralProperty);
				restorePreference(McpPreferences.KEY_PORT, portPreference);
				restorePreference(McpPreferences.KEY_ENABLED, enabledPreference);
				restorePreference(McpPreferences.KEY_BIND_ADDRESS, bindAddressPreference);
				if (hadPortFile) {
					Files.writeString(portFile(), portFileContents);
				} else {
					Files.deleteIfExists(portFile());
				}
				preferences.flush();
			} finally {
				if (wasRunning) {
					service.start();
				}
			}
		}

		private void restorePreference(String key, String value) {
			if (value == null) {
				preferences.remove(key);
			} else {
				preferences.put(key, value);
			}
		}

	}

	/**
	 * The validator reads its bundled meta-schemas through the context class loader, which
	 * inside Equinox cannot see them. Clearing it makes the library fall back to its own.
	 */
	private static JsonSchemaValidator schemaValidator() {
		Thread thread = Thread.currentThread();
		ClassLoader previous = thread.getContextClassLoader();
		thread.setContextClassLoader(null);
		try {
			return new JacksonJsonSchemaValidatorSupplier().get();
		} finally {
			thread.setContextClassLoader(previous);
		}
	}

	private static int post(String authorization) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(endpoint().url()))
				.header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
				.POST(HttpRequest.BodyPublishers.ofString(INITIALIZE));
		if (authorization != null) {
			request.header("Authorization", authorization);
		}
		try (HttpClient client = HttpClient.newHttpClient()) {
			return client.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
		}
	}
}
