package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.vogella.eclipse.mcp.ide.internal.GeneratedPoms;

/**
 * An import must leave no generated file behind, and must never delete one it did not cause.
 */
class GeneratedPomsTest {

	private static final String GENERATED = "## tycho automatic module detection 1234\n";

	@TempDir
	Path root;

	@Test
	void removesOnlyGeneratedFilesThatAppearedSince() throws Exception {
		Path existing = write("bundles/pom.tycho", GENERATED);
		GeneratedPoms poms = GeneratedPoms.before(root);
		Path added = write("tests/pom.tycho", GENERATED);
		Path written = write("sites/pom.tycho", "<project/>");

		assertEquals(List.of(added), poms.added());
		assertEquals(List.of(), poms.removeAdded());
		assertFalse(Files.exists(added));
		assertTrue(Files.exists(existing));
		assertTrue(Files.exists(written));
	}

	private Path write(String path, String content) throws Exception {
		Path file = root.resolve(path);
		Files.createDirectories(file.getParent());
		return Files.writeString(file, content);
	}
}
