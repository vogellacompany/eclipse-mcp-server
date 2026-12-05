package com.vogella.eclipse.mcp.server.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.McpSkill;
import com.vogella.eclipse.mcp.server.internal.SkillCatalog;

class SkillCatalogTest {

	private static McpSkill skill(String contributor, String directory, String skillMd, String... more) {
		var files = new TreeMap<String, byte[]>();
		files.put("SKILL.md", skillMd.getBytes(StandardCharsets.UTF_8));
		for (int i = 0; i < more.length; i += 2) {
			files.put(more[i], more[i + 1].getBytes(StandardCharsets.UTF_8));
		}
		return new McpSkill(contributor, directory, files);
	}

	@Test
	void publishesAManifestOfEveryFileWithItsDigestAndKeepsTheFrontmatterAsWritten() {
		String md = "---\nname: code-review\ndescription: Review code using the team's checklist.\nmetadata:\n  owner: team\n---\n\n# Code review\n\nRead `references/checklist.md`, then review the diff.\n";
		var catalog = SkillCatalog.of(List.of(skill("a.bundle", "skills/code-review", md, "references/checklist.md",
				"# Review checklist\n\nCheck correctness, tests, and compatibility.\n")), List.of());

		SkillCatalog.Skill published = catalog.skill("skill://code-review/SKILL.md");
		assertNotNull(published);
		assertEquals(Map.of("owner", "team"), published.frontmatter().get("metadata"));
		Map<String, Object> entry = published.entry();
		List<?> resources = (List<?>) entry.get("resources");
		assertEquals(2, resources.size());
		// the digests of the specification's own example, whose files are these bytes
		assertEquals("sha256:dbab2de7bf7db9cc95cb6ce681c3690b26184db39f75b958a0287ca6d9e24e20",
				catalog.file("skill://code-review/references/checklist.md").digest());
		assertEquals("text/markdown", catalog.file("skill://code-review/SKILL.md").mimeType());
	}

	@Test
	void leavesOutASkillThatNamesAToolTheServerDoesNotPublish() {
		String md = "---\nname: needs-tools\ndescription: Uses tools.\n---\nCall eclipse_build, then eclipse_restart.\n";

		assertTrue(SkillCatalog.of(List.of(skill("a", "skills/needs-tools", md)), List.of("eclipse_build")).isEmpty());
		assertNotNull(SkillCatalog.of(List.of(skill("a", "skills/needs-tools", md)),
				List.of("eclipse_build", "eclipse_restart")).skill("skill://needs-tools/SKILL.md"));
	}

	@Test
	void refusesSkillsWhoseNameIsMissingInvalidOrNotTheirDirectory() {
		var catalog = SkillCatalog.of(List.of( //
				skill("a", "skills/other", "---\nname: mismatch\ndescription: d\n---\n"),
				skill("a", "skills/Bad_Name", "---\nname: Bad_Name\ndescription: d\n---\n"),
				skill("a", "skills/no-front", "# no frontmatter\n"),
				skill("a", "skills/no-description", "---\nname: no-description\n---\n"),
				new McpSkill("a", "skills/no-skill-file", new TreeMap<>(Map.of("README.md", new byte[0])))), List.of());

		assertTrue(catalog.isEmpty(), catalog.skills().toString());
	}

	@Test
	void keepsTheFirstOfTwoSkillsWithOneName() {
		var catalog = SkillCatalog.of(List.of(skill("a", "skills/twin", "---\nname: twin\ndescription: first\n---\n"),
				skill("b", "x/twin", "---\nname: twin\ndescription: second\n---\n")), List.of());

		assertEquals(1, catalog.skills().size());
		assertEquals("first", catalog.skills().get(0).frontmatter().get("description"));
		assertNull(catalog.skill("skill://twin/other.md"));
	}
}
