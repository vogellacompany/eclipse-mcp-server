package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.eclipse.equinox.p2.core.IProvisioningAgent;
import org.eclipse.equinox.p2.repository.metadata.IMetadataRepositoryManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.osgi.framework.FrameworkUtil;

import com.vogella.eclipse.mcp.core.McpToolResult;

class AddRepositoryToolTest {

	@Test
	void rejectsAUrlWithNoScheme() throws Exception {
		McpToolResult result = TestFixture.call("eclipse_add_repository", Map.of("url", "/home/me/repository"));

		assertTrue(result.isError(), "got " + result.text());
		assertTrue(result.text().contains("no scheme"), "got " + result.text());
	}

	@Test
	void reportsAUrlThatIsNotARepository() throws Exception {
		McpToolResult result = TestFixture.call("eclipse_add_repository",
				Map.of("url", "file:/home/me/not-a-p2-repository-at-all"));

		assertTrue(result.isError(), "got " + result.text());
		assertTrue(result.text().contains("Could not read a p2 repository"), "got " + result.text());
	}

	@Test
	@SuppressWarnings("unchecked")
	void removingAUrlThatWasNeverConfiguredChangesNothing() throws Exception {
		Map<String, Object> result = TestFixture.callAndParse("eclipse_remove_repository",
				Map.of("url", "file:/home/me/never-configured", "dryRun", Boolean.FALSE));

		assertEquals(Boolean.FALSE, result.get("wasConfigured"), "got " + result);
		assertEquals(Boolean.FALSE, result.get("removed"), "got " + result);
	}

	@Test
	void aDryRunLeavesADisabledSiteDisabled(@TempDir Path folder) throws Exception {
		Files.writeString(folder.resolve("content.xml"), """
				<?xml version='1.0' encoding='UTF-8'?>
				<?metadataRepository version='1.1.0'?>
				<repository name='Empty' type='org.eclipse.equinox.internal.p2.metadata.repository.LocalMetadataRepository' version='1'>
				</repository>
				""");
		var context = FrameworkUtil.getBundle(AddRepositoryToolTest.class).getBundleContext();
		var agent = context.getService(context.getServiceReference(IProvisioningAgent.class));
		var manager = agent.getService(IMetadataRepositoryManager.class);
		URI uri = folder.toUri();
		manager.addRepository(uri);
		manager.setEnabled(uri, false);
		try {
			Map<String, Object> dry = TestFixture.callAndParse("eclipse_add_repository", Map.of("url", uri.toString()));
			assertEquals(Boolean.TRUE, dry.get("wasDisabled"), "got " + dry);
			assertEquals(false, manager.isEnabled(uri), "a dry run changes nothing");

			TestFixture.callAndParse("eclipse_add_repository", Map.of("url", uri.toString(), "dryRun", Boolean.FALSE));
			assertTrue(manager.isEnabled(uri));
		} finally {
			manager.removeRepository(uri);
		}
	}
}
