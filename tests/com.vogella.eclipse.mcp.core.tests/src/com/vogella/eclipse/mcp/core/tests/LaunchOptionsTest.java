package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunchConfiguration;
import org.eclipse.debug.core.ILaunchConfigurationWorkingCopy;
import org.eclipse.debug.core.ILaunchManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.LaunchOptions;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;

/**
 * Launch tools refuse options that load foreign code unless the call allows them.
 */
class LaunchOptionsTest {

	private final String name = "mcp-options-" + System.nanoTime();

	@AfterEach
	void cleanUp() throws Exception {
		for (ILaunchConfiguration configuration : DebugPlugin.getDefault().getLaunchManager().getLaunchConfigurations()) {
			if (configuration.getName().equals(name)) {
				configuration.delete();
			}
		}
	}

	@Test
	void findsAgentsArgumentFilesAndCodeLoadingVariables() {
		assertEquals(List.of("-javaagent:a.jar", "-agentpath:/x.so", "-Xrunhprof", "@args.txt", "-XX:VMOptionsFile=f"),
				LaunchOptions.refused("-Xmx1g \"-javaagent:a.jar\" -agentpath:/x.so -Xrunhprof @args.txt -XX:VMOptionsFile=f",
						null));
		Map<String, String> environment = new LinkedHashMap<>();
		environment.put("ld_preload", "x");
		environment.put("PATH", "/bin");
		environment.put("DYLD_INSERT_LIBRARIES", "y");
		assertEquals(List.of("ld_preload", "DYLD_INSERT_LIBRARIES"), LaunchOptions.refused(null, environment));
		assertEquals(List.of(), LaunchOptions.refused("-Xmx1g -Dagent=x -ea", Map.of("JAVA_HOME", "/jdk")));
	}

	@Test
	void findsQuotedArgumentFilesAndOtherCodeLoadingOptions() {
		assertEquals(List.of("-XX:Flags=\"/a", "-Xbootclasspath/a:x.jar", "-XX:OnError=run"),
				LaunchOptions.refused("-XX:Flags=\"/a b/c\" -Xbootclasspath/a:x.jar '-XX:OnError=run'", null));
		assertEquals(List.of("LD_AUDIT"), LaunchOptions.refused(null, Map.of("LD_AUDIT", "x")));
	}

	@Test
	void savingRefusesAnAgentUnlessAllowed() throws Exception {
		McpToolException refused = assertThrows(McpToolException.class,
				() -> save(Map.of("vmArguments", "-javaagent:evil.jar")));
		assertTrue(refused.getMessage().contains(LaunchOptions.ALLOW), refused.getMessage());

		save(Map.of("vmArguments", "-javaagent:wanted.jar", LaunchOptions.ALLOW, Boolean.TRUE));
		// what the configuration already holds is not the call's doing
		save(Map.of("programArguments", "one"));
	}

	@Test
	void launchingASavedConfigurationWithAnAgentIsRefused() throws Exception {
		ILaunchConfigurationWorkingCopy copy = DebugPlugin.getDefault().getLaunchManager()
				.getLaunchConfigurationType("org.eclipse.jdt.launching.localJavaApplication").newInstance(null, name);
		copy.setAttribute("org.eclipse.jdt.launching.MAIN_TYPE", "sample.Main");
		copy.setAttribute(ILaunchManager.ATTR_ENVIRONMENT_VARIABLES, Map.of("JAVA_TOOL_OPTIONS", "-javaagent:x.jar"));
		copy.doSave();

		McpToolException refused = assertThrows(McpToolException.class,
				() -> TestFixture.call("eclipse_debug_launch", Map.of("configuration", name, "mode", "run")));
		assertTrue(refused.getMessage().contains("JAVA_TOOL_OPTIONS"), refused.getMessage());
	}

	@Test
	void runningTestsWithAnAgentIsRefused() throws Exception {
		TestFixture fixture = new TestFixture();
		try {
			fixture.createJavaProject("mcp-options-tests");
			McpToolResult result = TestFixture.call("eclipse_run_tests", Map.of("project", "mcp-options-tests",
					"pluginTest", "false", "vmArguments", "-agentlib:jdwp=transport=dt_socket"));
			assertTrue(result.isError(), result.text());
			assertTrue(result.text().contains("-agentlib:jdwp"), result.text());
		} finally {
			fixture.dispose();
		}
	}

	private void save(Map<String, Object> extra) throws Exception {
		Map<String, Object> arguments = new HashMap<>(extra);
		arguments.put("name", name);
		arguments.put("dryRun", Boolean.FALSE);
		TestFixture.callAndParse("eclipse_save_launch_configuration", arguments);
	}
}
