package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.basic.internal.ShellEnvironment;

/** Reading the environment of the user's shell for {@code eclipse_run_command}. */
class ShellEnvironmentTest {

	@BeforeEach
	void unix() {
		assumeFalse(java.io.File.separatorChar == '\\', "Windows commands keep the IDE's environment");
	}

	private static Path shell(String body) throws Exception {
		Path script = Files.createTempFile("mcp-shell", ".sh");
		Files.writeString(script, "#!/bin/sh\n" + body);
		Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
		return script;
	}

	@Test
	void whatTheStartupFilesExportIsReadAndWhatTheyPrintIsIgnored() throws Exception {
		// stands in for a shell whose rc file prints a greeting and exports a tool's PATH
		Path fake = shell("echo welcome back\nexport MCP_FROM_RC=yes\nexec /bin/sh -c \"$2\"\n");

		ShellEnvironment.Snapshot snapshot = ShellEnvironment.read(fake.toString(), 5000);

		assertEquals("yes", snapshot.variables().get("MCP_FROM_RC"), snapshot.source());
		assertTrue(snapshot.variables().containsKey("PATH"), snapshot.source());
		assertFalse(snapshot.variables().containsKey("SHLVL"), "the probing shell's own level is not the user's");
		assertTrue(snapshot.source().startsWith(fake.toString()), snapshot.source());
		Files.delete(fake);
	}

	@Test
	void aShellThatHangsFallsBackToTheIdesEnvironment() throws Exception {
		Path hanging = shell("sleep 5\n");
		try {
			ShellEnvironment.Snapshot snapshot = ShellEnvironment.read(hanging.toString(), 300);

			assertTrue(snapshot.source().startsWith("ide"), snapshot.source());
			assertEquals(System.getenv("PATH"), snapshot.variables().get("PATH"));
		} finally {
			Files.deleteIfExists(hanging);
		}
	}

	@Test
	void aProgramIsLookedUpOnTheGivenPathNotTheIdes() throws Exception {
		Path directory = Files.createTempDirectory("mcp-path");
		Path tool = directory.resolve("mcp-sample-tool");
		Files.writeString(tool, "#!/bin/sh\n");
		Files.setPosixFilePermissions(tool, PosixFilePermissions.fromString("rwx------"));
		try {
			var resolved = ShellEnvironment.resolve(java.util.List.of("mcp-sample-tool", "-v"),
					java.util.Map.of("PATH", directory.toString()));

			assertEquals(java.util.List.of(tool.toString(), "-v"), resolved);
			assertEquals(java.util.List.of("mcp-sample-tool"),
					ShellEnvironment.resolve(java.util.List.of("mcp-sample-tool"), java.util.Map.of("PATH", "/nonexistent")));
		} finally {
			Files.deleteIfExists(tool);
			Files.deleteIfExists(directory);
		}
	}
}
