package com.vogella.eclipse.mcp.core;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;

import org.eclipse.core.runtime.IConfigurationElement;
import org.eclipse.core.runtime.IExtensionRegistry;
import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.Platform;
import org.osgi.framework.Bundle;

/**
 * An Agent Skill a bundle contributes through the {@code com.vogella.eclipse.mcp.core.skills}
 * extension point: the files of its directory, keyed by their path relative to it.
 */
public record McpSkill(String contributor, String directory, SortedMap<String, byte[]> files) {

	public static final String EXTENSION_POINT_ID = "com.vogella.eclipse.mcp.core.skills"; //$NON-NLS-1$

	public static final String SKILL_FILE = "SKILL.md"; //$NON-NLS-1$

	/** The limits the Skills extension asks a server to stay within. */
	public static final int MAX_FILES = 512;

	public static final long MAX_BYTES = 16L * 1024 * 1024;

	public McpSkill {
		files = Collections.unmodifiableSortedMap(new TreeMap<>(files));
	}

	/** The last segment of the directory, which the Skills extension requires to be the skill's name. */
	public String directoryName() {
		String trimmed = directory.endsWith("/") ? directory.substring(0, directory.length() - 1) : directory; //$NON-NLS-1$
		return trimmed.substring(trimmed.lastIndexOf('/') + 1);
	}

	/**
	 * The contributed skills, sorted by contributor and directory. A contribution that cannot be
	 * read, has no {@value #SKILL_FILE} or exceeds the limits is logged and skipped.
	 */
	public static List<McpSkill> read() {
		IExtensionRegistry registry = Platform.getExtensionRegistry();
		if (registry == null) {
			return List.of();
		}
		List<McpSkill> skills = new ArrayList<>();
		for (IConfigurationElement element : registry.getConfigurationElementsFor(EXTENSION_POINT_ID)) {
			String contributor = element.getContributor().getName();
			try {
				if (!"skill".equals(element.getName())) { //$NON-NLS-1$
					ILog.get().warn("Unknown element <%s> contributed by %s to %s".formatted(element.getName(), //$NON-NLS-1$
							contributor, EXTENSION_POINT_ID));
					continue;
				}
				McpSkill skill = load(Platform.getBundle(contributor), element.getAttribute("path")); //$NON-NLS-1$
				if (skill != null) {
					skills.add(skill);
				}
			} catch (IOException | RuntimeException e) {
				ILog.get().error("Could not read a skill %s contributes to %s".formatted(contributor, EXTENSION_POINT_ID), //$NON-NLS-1$
						e);
			}
		}
		skills.sort(Comparator.comparing(McpSkill::contributor).thenComparing(McpSkill::directory));
		return skills;
	}

	/** The skill in {@code directory} of {@code bundle}, or {@code null} with a warning when it is not usable. */
	public static McpSkill load(Bundle bundle, String directory) throws IOException {
		if (bundle == null || directory == null || directory.isBlank()) {
			ILog.get().warn("A contribution to %s names no bundle directory".formatted(EXTENSION_POINT_ID)); //$NON-NLS-1$
			return null;
		}
		String root = strip(directory);
		SortedMap<String, byte[]> files = new TreeMap<>();
		long bytes = 0;
		Enumeration<URL> entries = bundle.findEntries(root, "*", true); //$NON-NLS-1$
		while (entries != null && entries.hasMoreElements()) {
			URL entry = entries.nextElement();
			String path = entry.getPath();
			if (path.endsWith("/")) { //$NON-NLS-1$
				continue;
			}
			String relative = path.substring(path.indexOf(root) + root.length() + 1);
			if (relative.startsWith(".") || relative.contains("/.")) { //$NON-NLS-1$ //$NON-NLS-2$
				continue;
			}
			try (InputStream in = entry.openStream()) {
				byte[] content = in.readAllBytes();
				bytes += content.length;
				files.put(relative, content);
			}
		}
		String where = "%s/%s".formatted(bundle.getSymbolicName(), root); //$NON-NLS-1$
		if (!files.containsKey(SKILL_FILE)) {
			ILog.get().warn("The skill %s has no %s and is not published".formatted(where, SKILL_FILE)); //$NON-NLS-1$
			return null;
		}
		if (files.size() > MAX_FILES || bytes > MAX_BYTES) {
			ILog.get().warn("The skill %s has %d files and %d bytes, more than the %d files and %d bytes a client has to accept, and is not published" //$NON-NLS-1$
					.formatted(where, Integer.valueOf(files.size()), Long.valueOf(bytes), Integer.valueOf(MAX_FILES),
							Long.valueOf(MAX_BYTES)));
			return null;
		}
		return new McpSkill(bundle.getSymbolicName(), root, files);
	}

	private static String strip(String directory) {
		String path = directory.strip();
		while (path.startsWith("/")) { //$NON-NLS-1$
			path = path.substring(1);
		}
		while (path.endsWith("/")) { //$NON-NLS-1$
			path = path.substring(0, path.length() - 1);
		}
		return path;
	}
}
