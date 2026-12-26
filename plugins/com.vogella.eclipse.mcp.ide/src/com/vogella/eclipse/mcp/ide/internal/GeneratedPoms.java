package com.vogella.eclipse.mcp.ide.internal;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.vogella.eclipse.mcp.core.FileLocations;

/**
 * Finds and removes the {@code pom.tycho} files that Tycho's pomless extension writes into a source tree when a Maven
 * configurator merely reads it, and deletes only when the JVM ends.
 */
public final class GeneratedPoms {

	private static final String FILE_NAME = "pom.tycho";

	/** What every generated file contains, so one a person wrote is never touched. */
	private static final String MARKER = "## tycho automatic module detection";

	private static final Set<String> SKIPPED = Set.of(".git", "target", "node_modules");

	private final Path root;

	private final Set<Path> before;

	private GeneratedPoms(Path root) {
		this.root = root;
		before = new HashSet<>(find(root, false));
	}

	/** Remembers the files that exist now, which {@link #added} leaves out. */
	public static GeneratedPoms before(Path root) {
		// a walk does not descend into a root that is a link itself
		return new GeneratedPoms(FileLocations.realPath(root));
	}

	/** The generated files that appeared since. */
	public List<Path> added() {
		return find(root, true).stream().filter(file -> !before.contains(file)).toList();
	}

	/** Deletes the generated files that appeared since and returns those that could not be. */
	public List<Path> removeAdded() {
		List<Path> left = new ArrayList<>();
		for (Path file : added()) {
			try {
				Files.deleteIfExists(file);
			} catch (IOException e) {
				left.add(file);
			}
		}
		return left;
	}

	private static List<Path> find(Path root, boolean onlyGenerated) {
		List<Path> found = new ArrayList<>();
		try {
			Files.walkFileTree(root, new SimpleFileVisitor<>() {
				@Override
				public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
					return !directory.equals(root) && SKIPPED.contains(directory.getFileName().toString())
							? FileVisitResult.SKIP_SUBTREE
							: FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
					if (file.getFileName().toString().equals(FILE_NAME) && (!onlyGenerated || isGenerated(file))) {
						found.add(file);
					}
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult visitFileFailed(Path file, IOException e) {
					return FileVisitResult.CONTINUE;
				}
			});
		} catch (IOException e) {
			// what could not be walked is not reported
		}
		return found;
	}

	private static boolean isGenerated(Path file) {
		try {
			return Files.readString(file).contains(MARKER);
		} catch (IOException e) {
			return false;
		}
	}
}
