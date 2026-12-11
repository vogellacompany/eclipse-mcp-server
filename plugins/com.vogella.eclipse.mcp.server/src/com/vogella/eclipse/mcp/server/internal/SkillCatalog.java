package com.vogella.eclipse.mcp.server.internal;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.eclipse.core.runtime.ILog;

import com.vogella.eclipse.mcp.core.McpLog;
import com.vogella.eclipse.mcp.core.McpSkill;

import tools.jackson.core.JacksonException;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * The skills the server publishes, with the manifest of each as the Skills extension
 * (io.modelcontextprotocol/skills) lists it: every file's URI, SHA-256 digest and size,
 * computed from the bytes that {@code resources/read} serves.
 */
public final class SkillCatalog {

	public static final String SCHEME = "skill://"; //$NON-NLS-1$

	/** The name rule of the Agent Skills specification. */
	private static final Pattern NAME = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*"); //$NON-NLS-1$

	private static final int MAX_NAME = 64;

	private static final YAMLMapper YAML = YAMLMapper.builder().build();

	/** One file of a skill as it is served. */
	public record SkillFile(String uri, String mimeType, byte[] content, String digest) {

		/** The content as text when it is valid UTF-8, otherwise {@code null}, so it is served as a blob. */
		public String text() {
			try {
				return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
						.onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(content)).toString();
			} catch (CharacterCodingException e) {
				return null;
			}
		}
	}

	/** One published skill. */
	public record Skill(String name, String uri, Map<String, Object> frontmatter, List<SkillFile> files) {

		/** The entry {@code skills/list} and {@code skills/get} answer with. */
		public Map<String, Object> entry() {
			List<Map<String, Object>> manifest = files.stream().map(file -> Map.<String, Object>of("uri", file.uri(), //$NON-NLS-1$
					"digest", file.digest(), "size", Long.valueOf(file.content().length))).toList(); //$NON-NLS-1$ //$NON-NLS-2$
			Map<String, Object> entry = new LinkedHashMap<>();
			entry.put("uri", uri); //$NON-NLS-1$
			entry.put("frontmatter", frontmatter); //$NON-NLS-1$
			entry.put("resources", manifest); //$NON-NLS-1$
			return entry;
		}
	}

	private final Map<String, Skill> byUri = new LinkedHashMap<>();

	private final Map<String, SkillFile> files = new LinkedHashMap<>();

	private SkillCatalog(List<Skill> skills) {
		for (Skill skill : skills) {
			byUri.put(skill.uri(), skill);
			skill.files().forEach(file -> files.put(file.uri(), file));
		}
	}

	/**
	 * The skills that are valid and name only tools in {@code published}; the others are
	 * logged and left out. With two skills of one name, the first in the list wins.
	 */
	public static SkillCatalog of(List<McpSkill> contributed, Collection<String> published) {
		Map<String, Skill> byName = new LinkedHashMap<>();
		for (McpSkill contribution : contributed) {
			String where = contribution.contributor() + "/" + contribution.directory(); //$NON-NLS-1$
			try {
				Skill skill = toSkill(contribution, published);
				if (skill == null) {
					continue;
				}
				if (byName.containsKey(skill.name())) {
					ILog.get().warn("The skill %s has the name of one already published and is left out".formatted(where)); //$NON-NLS-1$
					continue;
				}
				byName.put(skill.name(), skill);
			} catch (IllegalArgumentException e) {
				ILog.get().warn("The skill %s is not published: %s".formatted(where, e.getMessage())); //$NON-NLS-1$
			}
		}
		return new SkillCatalog(new ArrayList<>(byName.values()));
	}

	private static Skill toSkill(McpSkill contribution, Collection<String> published) {
		byte[] skillFile = contribution.files().get(McpSkill.SKILL_FILE);
		if (skillFile == null) {
			throw new IllegalArgumentException("it has no " + McpSkill.SKILL_FILE); //$NON-NLS-1$
		}
		String text = new String(skillFile, StandardCharsets.UTF_8);
		Map<String, Object> frontmatter = frontmatter(text);
		if (!(frontmatter.get("name") instanceof String name) || !NAME.matcher(name).matches() //$NON-NLS-1$
				|| name.length() > MAX_NAME) {
			throw new IllegalArgumentException(
					"its frontmatter needs a name of lowercase letters, digits and single hyphens, at most 64 characters"); //$NON-NLS-1$
		}
		if (!(frontmatter.get("description") instanceof String description) || description.isBlank()) { //$NON-NLS-1$
			throw new IllegalArgumentException("its frontmatter has no description"); //$NON-NLS-1$
		}
		if (!name.equals(contribution.directoryName())) {
			throw new IllegalArgumentException(
					"its name '%s' differs from its directory '%s'".formatted(name, contribution.directoryName())); //$NON-NLS-1$
		}
		Set<String> missing = new TreeSet<>();
		contribution.files().forEach((path, content) -> {
			if (path.endsWith(".md") || path.endsWith(".txt")) { //$NON-NLS-1$ //$NON-NLS-2$
				missing.addAll(ToolReferences.named(new String(content, StandardCharsets.UTF_8)));
			}
		});
		missing.removeAll(published);
		if (!missing.isEmpty()) {
			McpLog.info(SkillCatalog.class, "The skill %s is not published, because this server does not publish %s".formatted(name, //$NON-NLS-1$
					String.join(", ", missing))); //$NON-NLS-1$
			return null;
		}
		List<SkillFile> skillFiles = new ArrayList<>();
		contribution.files().forEach((path, content) -> skillFiles
				.add(new SkillFile(SCHEME + name + "/" + path, mimeType(path), content, digest(content)))); //$NON-NLS-1$
		return new Skill(name, SCHEME + name + "/" + McpSkill.SKILL_FILE, frontmatter, List.copyOf(skillFiles)); //$NON-NLS-1$
	}

	/** The YAML frontmatter of a SKILL.md, every field as written. */
	static Map<String, Object> frontmatter(String text) {
		String normalized = text.startsWith("﻿") ? text.substring(1) : text; //$NON-NLS-1$
		if (!normalized.startsWith("---")) { //$NON-NLS-1$
			throw new IllegalArgumentException("SKILL.md does not begin with YAML frontmatter"); //$NON-NLS-1$
		}
		int start = normalized.indexOf('\n') + 1;
		int end = normalized.indexOf("\n---", start - 1); //$NON-NLS-1$
		if (start == 0 || end < 0) {
			throw new IllegalArgumentException("the frontmatter of SKILL.md is not closed with ---"); //$NON-NLS-1$
		}
		String yaml = normalized.substring(start, Math.max(start, end));
		try {
			Object parsed = YAML.readValue(yaml, Object.class);
			if (!(parsed instanceof Map<?, ?> map)) {
				throw new IllegalArgumentException("the frontmatter of SKILL.md is not a mapping"); //$NON-NLS-1$
			}
			Map<String, Object> fields = new LinkedHashMap<>();
			map.forEach((key, value) -> fields.put(String.valueOf(key), value));
			return fields;
		} catch (JacksonException e) {
			throw new IllegalArgumentException("the frontmatter of SKILL.md is not valid YAML: " + e.getOriginalMessage()); //$NON-NLS-1$
		}
	}

	private static String mimeType(String path) {
		String lower = path.toLowerCase(java.util.Locale.ROOT);
		if (lower.endsWith(".md")) { //$NON-NLS-1$
			return "text/markdown"; //$NON-NLS-1$
		}
		if (lower.endsWith(".json")) { //$NON-NLS-1$
			return "application/json"; //$NON-NLS-1$
		}
		if (lower.endsWith(".yaml") || lower.endsWith(".yml")) { //$NON-NLS-1$ //$NON-NLS-2$
			return "application/yaml"; //$NON-NLS-1$
		}
		if (lower.endsWith(".js")) { //$NON-NLS-1$
			return "text/javascript"; //$NON-NLS-1$
		}
		if (lower.endsWith(".py")) { //$NON-NLS-1$
			return "text/x-python"; //$NON-NLS-1$
		}
		if (lower.endsWith(".sh")) { //$NON-NLS-1$
			return "text/x-shellscript"; //$NON-NLS-1$
		}
		// the JDK's table knows images, HTML, XML and the other common types
		String guessed = java.net.URLConnection.guessContentTypeFromName(lower);
		return guessed != null ? guessed : "text/plain"; //$NON-NLS-1$
	}

	private static String digest(byte[] content) {
		try {
			return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)); //$NON-NLS-1$ //$NON-NLS-2$
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("Every Java runtime has SHA-256", e); //$NON-NLS-1$
		}
	}

	public List<Skill> skills() {
		return List.copyOf(byUri.values());
	}

	/** The skill whose SKILL.md has this URI, or {@code null}. */
	public Skill skill(String uri) {
		return byUri.get(uri);
	}

	/** The file with this URI, or {@code null}. */
	public SkillFile file(String uri) {
		return files.get(uri);
	}

	public Collection<SkillFile> files() {
		return files.values();
	}

	/**
	 * A paragraph for the server instructions naming every skill, for clients that do not speak the Skills
	 * extension and would otherwise never learn they exist.
	 */
	public String instructions() {
		if (isEmpty()) {
			return ""; //$NON-NLS-1$
		}
		StringBuilder text = new StringBuilder(
				" Skills: before a task one of these describes, read its SKILL.md with resources/read."); //$NON-NLS-1$
		for (Skill skill : byUri.values()) {
			String description = String.valueOf(skill.frontmatter().get("description")).strip().replaceAll("\\s+", " "); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			if (description.length() > 400) {
				int cut = Character.isHighSurrogate(description.charAt(396)) ? 396 : 397;
				description = description.substring(0, cut) + "..."; //$NON-NLS-1$
			}
			text.append(" %s (%s): %s".formatted(skill.name(), skill.uri(), description)); //$NON-NLS-1$
		}
		return text.toString();
	}

	public boolean isEmpty() {
		return byUri.isEmpty();
	}
}
