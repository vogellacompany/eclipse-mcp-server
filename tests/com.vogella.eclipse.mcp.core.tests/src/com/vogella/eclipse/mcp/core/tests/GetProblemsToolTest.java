package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IMarker;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IWorkspace;
import org.eclipse.core.resources.IWorkspaceDescription;
import org.eclipse.core.resources.IncrementalProjectBuilder;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jdt.core.IJavaProject;

import com.vogella.eclipse.mcp.basic.internal.BuildRegistry;
import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.WorkspaceSync;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class GetProblemsToolTest {

	private static final String PROJECT = "mcp-problems-test";

	private final TestFixture fixture = new TestFixture();

	@AfterEach
	void deleteTestProjects() throws Exception {
		fixture.dispose();
	}

	@Test
	@SuppressWarnings("unchecked")
	void aMarkerReportsOnlyWhatChangedSince() throws Exception {
		IJavaProject project = fixture.createJavaProject("mcp-problem-marker-test");
		TestFixture.addType(project, "example", "Broken", """
				package example;
				public class Broken {
					Missing first;
				}
				""");
		TestFixture.build(project.getProject());

		Map<String, Object> mark = TestFixture.callAndParse("eclipse_mark_problems", Map.of());
		String marker = String.valueOf(mark.get("marker"));

		TestFixture.addType(project, "example", "AlsoBroken", """
				package example;
				public class AlsoBroken {
					AlsoMissing second;
				}
				""");
		TestFixture.build(project.getProject());

		Map<String, Object> result = TestFixture.callAndParse("eclipse_get_problems",
				Map.of("project", "mcp-problem-marker-test", "marker", marker, "maxResults", Integer.valueOf(200)));

		// only the new one: the problem that was already there is what the marker
		// exists to leave out
		List<Map<String, Object>> problems = (List<Map<String, Object>>) result.get("problems");
		// exactly one, rather than a substring check: "AlsoMissing cannot be resolved"
		// contains "Missing cannot be resolved", so asserting on text passes either way
		assertEquals(1, problems.size(), "only the new problem should be reported, got " + problems);
		assertTrue(String.valueOf(problems.get(0).get("message")).startsWith("AlsoMissing"), "got " + problems);
		assertEquals(Boolean.TRUE, result.get("sinceMarker"));
	}

	@Test
	@SuppressWarnings("unchecked")
	void aScopedQueryDiffsOnlyItsOwnScope() throws Exception {
		IJavaProject asked = fixture.createJavaProject("mcp-marker-scope-asked");
		IJavaProject other = fixture.createJavaProject("mcp-marker-scope-other");
		TestFixture.addType(other, "example", "Broken", """
				package example;
				public class Broken {
					Missing field;
				}
				""");
		TestFixture.build(other.getProject());

		String marker = String.valueOf(TestFixture.callAndParse("eclipse_mark_problems", Map.of()).get("marker"));

		Map<String, Object> result = TestFixture.callAndParse("eclipse_get_problems",
				Map.of("project", "mcp-marker-scope-asked", "marker", marker, "severity", "all"));

		// the marker is taken workspace wide and the query is not: without narrowing
		// the baseline to the scope asked about, every problem in every other project
		// is reported as resolved while it is still sitting there
		assertEquals(Integer.valueOf(0), result.get("resolvedCount"),
				"another project's problems are not this query's business, got " + result.get("resolved"));
		assertTrue(((List<Object>) result.get("problems")).isEmpty(), "got " + result);
	}

	@Test
	@SuppressWarnings("unchecked")
	void aMarkerReportsNewWarningsWithoutBeingAskedFor() throws Exception {
		IProject project = fixture.createProject(PROJECT);
		String marker = String.valueOf(TestFixture.callAndParse("eclipse_mark_problems", Map.of()).get("marker"));
		createMarker(project, "warning.txt", IMarker.SEVERITY_WARNING, "A new warning", 1);

		Map<String, Object> result = TestFixture.callAndParse("eclipse_get_problems",
				Map.of("project", PROJECT, "marker", marker));

		assertEquals("all", result.get("severity"));
		assertEquals("A new warning", onlyProblem(result).get("message"));
		Map<String, Object> explicit = TestFixture.callAndParse("eclipse_get_problems",
				Map.of("project", PROJECT, "marker", marker, "severity", "error"));
		assertTrue(((List<Object>) explicit.get("problems")).isEmpty(), "an explicit severity still applies");
	}

	@Test
	void groupsProblemsThatDifferOnlyInTheirLocation() throws Exception {
		IProject project = fixture.createProject(PROJECT);
		for (int i = 0; i < 4; i++) {
			createMarker(project, "same" + i + ".txt", IMarker.SEVERITY_WARNING, "Same thing", i + 1);
		}
		createMarker(project, "other.txt", IMarker.SEVERITY_ERROR, "Other thing", 7);

		Map<String, Object> result = TestFixture.callAndParse("eclipse_get_problems",
				Map.of("project", PROJECT, "severity", "all", "groupBy", "message"));

		assertFalse(result.containsKey("problems"), "got " + result);
		assertEquals(Integer.valueOf(5), result.get("total"), "got " + result);
		List<?> groups = (List<?>) result.get("groups");
		assertEquals(2, groups.size(), "got " + result);
		assertEquals("Other thing", ((Map<?, ?>) groups.get(0)).get("message"), "errors come first, got " + result);
		Map<?, ?> same = (Map<?, ?>) groups.get(1);
		assertEquals(Integer.valueOf(4), same.get("count"), "got " + result);
		assertEquals(List.of("/" + PROJECT + "/same0.txt:1", "/" + PROJECT + "/same1.txt:2",
				"/" + PROJECT + "/same2.txt:3"), same.get("samples"), "got " + result);
	}

	@Test
	void accessRestrictionsOfOneLibraryFormOneGroup() throws Exception {
		IProject project = fixture.createProject(PROJECT);
		String library = "(restriction on required library '/opt/ide/plugins/lib_1.0.jar')";
		createMarker(project, "a.txt", IMarker.SEVERITY_WARNING, "Discouraged access: The type 'A' is not API " + library, 1);
		createMarker(project, "b.txt", IMarker.SEVERITY_WARNING, "Discouraged access: The type 'B' is not API " + library, 2);

		Map<String, Object> grouped = TestFixture.callAndParse("eclipse_get_problems",
				Map.of("project", PROJECT, "severity", "all", "groupBy", "message"));
		List<?> groups = (List<?>) grouped.get("groups");
		assertEquals(1, groups.size(), "got " + grouped);
		Map<?, ?> group = (Map<?, ?>) groups.get(0);
		assertEquals("Discouraged access: The type '...' is not API (restriction on required library 'lib_1.0.jar')",
				group.get("message"));
		assertEquals(List.of("/" + PROJECT + "/a.txt:1 A", "/" + PROJECT + "/b.txt:2 B"), group.get("samples"));

		assertEquals(Integer.valueOf(2), TestFixture.callAndParse("eclipse_get_problems", Map.of("project", PROJECT,
				"severity", "all", "messageFilter", String.valueOf(group.get("message")))).get("total"));

		Map<String, Object> plain = TestFixture.callAndParse("eclipse_get_problems",
				Map.of("project", PROJECT, "severity", "all"));
		assertFalse(plain.toString().contains("/opt/ide"), "got " + plain);
		assertTrue(plain.toString().contains("'A' is not API"), "got " + plain);
	}

	@Test
	void aMarkerSaysWhenNothingWasBuiltSince() throws Exception {
		IWorkspace workspace = ResourcesPlugin.getWorkspace();
		IWorkspaceDescription description = workspace.getDescription();
		boolean autoBuilding = description.isAutoBuilding();
		description.setAutoBuilding(false);
		workspace.setDescription(description);
		try {
			IProject project = fixture.createProject(PROJECT);
			TestFixture.waitForBackgroundJobs();
			String marker = String.valueOf(TestFixture.callAndParse("eclipse_mark_problems", Map.of()).get("marker"));

			Map<String, Object> before = TestFixture.callAndParse("eclipse_get_problems",
					Map.of("project", PROJECT, "marker", marker));
			assertEquals(0L, ((Number) before.get("buildsSinceMarker")).longValue());
			String staleness = String.valueOf(before.get("staleness"));
			assertTrue(staleness.contains("Auto-build is off") && staleness.contains("Nothing was built"),
					"both notes, got " + before);

			TestFixture.build(project);
			Map<String, Object> after = TestFixture.callAndParse("eclipse_get_problems",
					Map.of("project", PROJECT, "marker", marker));
			assertTrue(((Number) after.get("buildsSinceMarker")).longValue() > 0, "got " + after);
			String afterStaleness = String.valueOf(after.get("staleness"));
			assertTrue(afterStaleness.contains("Auto-build is off"), "got " + after);
			assertFalse(afterStaleness.contains("Nothing was built"), "got " + after);
		} finally {
			description.setAutoBuilding(autoBuilding);
			workspace.setDescription(description);
		}
	}

	@Test
	void bothToolsWaitForABuildTheServerStarted() throws Exception {
		fixture.createProject(PROJECT);
		AtomicBoolean finished = startServerBuild();
		Map<String, Object> mark = TestFixture.callAndParse("eclipse_mark_problems", Map.of());
		assertTrue(finished.get(), "the marker was taken while the build ran");
		assertEquals(Boolean.TRUE, mark.get("waitedForBuild"));

		finished = startServerBuild();
		Map<String, Object> problems = TestFixture.callAndParse("eclipse_get_problems",
				Map.of("project", PROJECT, "marker", String.valueOf(mark.get("marker"))));
		assertTrue(finished.get(), "the problems were read while the build ran");
		assertEquals(Boolean.TRUE, problems.get("waitedForBuild"));
	}

	/** Starts a job in eclipse_build's family and returns once it runs. */
	private static AtomicBoolean startServerBuild() throws InterruptedException {
		AtomicBoolean finished = new AtomicBoolean();
		Job build = new Job("mcp-test-build") {
			@Override
			protected IStatus run(IProgressMonitor monitor) {
				try {
					Thread.sleep(500);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				finished.set(true);
				return Status.OK_STATUS;
			}

			@Override
			public boolean belongsTo(Object family) {
				return BuildRegistry.FAMILY.equals(family);
			}
		};
		build.schedule();
		long deadline = System.currentTimeMillis() + 5000;
		while (build.getState() != Job.RUNNING && !finished.get() && System.currentTimeMillis() < deadline) {
			Thread.sleep(10);
		}
		return finished;
	}

	@Test
	void aHeldWorkspaceLockEndsTheRefreshInsteadOfTheCall() throws Exception {
		fixture.createProject(PROJECT);
		// or the auto-build queued behind the lock is rightly reported as pending
		TestFixture.waitForBackgroundJobs();
		CountDownLatch holding = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		Job holder = Job.create("Waiting for a person", monitor -> {
			holding.countDown();
			try {
				release.await(60, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			return Status.OK_STATUS;
		});
		holder.setRule(ResourcesPlugin.getWorkspace().getRoot());
		holder.schedule();
		try {
			assertTrue(holding.await(10, TimeUnit.SECONDS), "the lock holder never started");
			long start = System.currentTimeMillis();
			CallBudget.enter(5);
			Map<String, Object> result = TestFixture.callAndParse("eclipse_get_problems",
					Map.of("project", PROJECT, "severity", "all"));
			assertEquals(Boolean.FALSE, result.get("refreshed"));
			assertEquals(Boolean.FALSE, result.get("upToDate"));
			assertTrue(String.valueOf(result.get("staleness")).contains("Waiting for a person"), "got " + result);
			assertFalse(String.valueOf(result.get("staleness")).contains("build was still pending"), "got " + result);
			assertTrue(System.currentTimeMillis() - start < 10_000, "the call waited for the lock");
			assertFalse(List.of(Job.getJobManager().find(null)).stream()
					.anyMatch(job -> job.getName().equals("Refresh /" + PROJECT)), "the refresh stayed queued");
		} finally {
			CallBudget.leave();
			release.countDown();
			holder.join();
		}
	}

	@Test
	void rejectsAMarkerItNoLongerHolds() throws Exception {
		McpToolResult result = TestFixture.call("eclipse_get_problems", Map.of("marker", "mcpproblems-999999"));

		assertTrue(result.isError());
		assertTrue(result.text().contains("mark_problems"), result.text());
	}

	@Test
	void reportsAMarkerCreatedByTheTest() throws Exception {
		IProject project = fixture.createProject(PROJECT);
		createMarker(project, "broken.txt", IMarker.SEVERITY_ERROR, "Something is broken", 42);

		Map<String, Object> result = TestFixture.callAndParse("eclipse_get_problems", Map.of("project", PROJECT));
		Map<String, Object> problem = onlyProblem(result);

		assertEquals("/%s/broken.txt".formatted(PROJECT), problem.get("path"));
		assertEquals(PROJECT, problem.get("project"));
		assertEquals("error", problem.get("severity"));
		assertEquals("Something is broken", problem.get("message"));
		assertEquals(Integer.valueOf(42), problem.get("line"));
	}

	@Test
	void filtersBySeverity() throws Exception {
		IProject project = fixture.createProject(PROJECT);
		createMarker(project, "error.txt", IMarker.SEVERITY_ERROR, "An error", 1);
		createMarker(project, "warning.txt", IMarker.SEVERITY_WARNING, "A warning", 2);

		Map<String, Object> errors = TestFixture.callAndParse("eclipse_get_problems",
				Map.of("project", PROJECT, "severity", "error"));
		assertEquals("An error", onlyProblem(errors).get("message"));

		Map<String, Object> warnings = TestFixture.callAndParse("eclipse_get_problems",
				Map.of("project", PROJECT, "severity", "warning"));
		assertEquals("A warning", onlyProblem(warnings).get("message"));

		Map<String, Object> all = TestFixture.callAndParse("eclipse_get_problems",
				Map.of("project", PROJECT, "severity", "all"));
		assertEquals(Integer.valueOf(2), all.get("total"));
	}

	@Test
	void filtersByProject() throws Exception {
		IProject withMarker = fixture.createProject(PROJECT);
		fixture.createProject(PROJECT + "-other");
		createMarker(withMarker, "error.txt", IMarker.SEVERITY_ERROR, "An error", 1);

		Map<String, Object> other = TestFixture.callAndParse("eclipse_get_problems",
				Map.of("project", PROJECT + "-other"));
		assertEquals(Integer.valueOf(0), other.get("total"));
		Map<String, Object> marked = TestFixture.callAndParse("eclipse_get_problems", Map.of("project", PROJECT));
		assertEquals(Integer.valueOf(1), marked.get("total"));
	}

	@Test
	@SuppressWarnings("unchecked")
	void reportsTruncation() throws Exception {
		IProject project = fixture.createProject(PROJECT);
		for (int i = 0; i < 3; i++) {
			createMarker(project, "broken%d.txt".formatted(i), IMarker.SEVERITY_ERROR, "Error " + i, i + 1);
		}

		Map<String, Object> result = TestFixture.callAndParse("eclipse_get_problems",
				Map.of("project", PROJECT, "maxResults", Integer.valueOf(1)));

		assertEquals(Integer.valueOf(3), result.get("total"));
		assertEquals(Boolean.TRUE, result.get("truncated"));
		assertEquals(1, ((List<Map<String, Object>>) result.get("problems")).size());
	}

	@Test
	@SuppressWarnings("unchecked")
	void refreshPicksUpAFileWrittenOutsideTheIde() throws Exception {
		IJavaProject javaProject = fixture.createJavaProject(PROJECT);
		Path packageDirectory = javaProject.getProject().getFolder("src").getLocation().toFile().toPath()
				.resolve("example");
		Files.createDirectories(packageDirectory);
		Files.writeString(packageDirectory.resolve("Broken.java"), """
				package example;

				public class Broken {
					Missing field;
				}
				""");

		Map<String, Object> stale = TestFixture.callAndParse("eclipse_get_problems",
				Map.of("project", PROJECT, "refresh", Boolean.FALSE));
		assertEquals(Integer.valueOf(0), stale.get("total"), "The IDE cannot know about the file yet");
		assertEquals(Boolean.FALSE, stale.get("upToDate"), "An unrefreshed answer must say so");

		// the refresh brings the file into the workspace; compiling it is a separate
		// decision with a separate cost, and this tool no longer makes it
		TestFixture.callAndParse("eclipse_get_problems", Map.of("project", PROJECT));
		TestFixture.build(javaProject.getProject());

		Map<String, Object> fresh = TestFixture.callAndParse("eclipse_get_problems", Map.of("project", PROJECT));
		List<Map<String, Object>> problems = (List<Map<String, Object>>) fresh.get("problems");
		assertTrue(problems.stream().anyMatch(problem -> "/%s/src/example/Broken.java".formatted(PROJECT)
				.equals(problem.get("path"))), "The compile error was not picked up, got " + problems);
	}

	@Test
	@SuppressWarnings("unchecked")
	void neverStartsABuildOfItsOwn() throws Exception {
		IWorkspace workspace = ResourcesPlugin.getWorkspace();
		IWorkspaceDescription description = workspace.getDescription();
		boolean autoBuilding = description.isAutoBuilding();
		description.setAutoBuilding(false);
		workspace.setDescription(description);
		try {
			IJavaProject javaProject = fixture.createJavaProject(PROJECT);
			Path packageDirectory = javaProject.getProject().getFolder("src").getLocation().toFile().toPath()
					.resolve("example");
			Files.createDirectories(packageDirectory);
			Files.writeString(packageDirectory.resolve("AlsoBroken.java"), """
					package example;

					public class AlsoBroken {
						Missing field;
					}
					""");

			Map<String, Object> result = TestFixture.callAndParse("eclipse_get_problems", Map.of("project", PROJECT));

			assertEquals(Boolean.FALSE, result.get("autoBuild"), "The fixture turned auto-build off");
			// this tool never starts a build. Asking for markers used to start an
			// incremental build that JDT turned into a batch compile of every open
			// project, so a read cost thirty seconds; the file is simply not compiled
			// yet and the answer says so rather than paying for it
			List<Map<String, Object>> problems = (List<Map<String, Object>>) result.get("problems");
			assertTrue(problems.stream().noneMatch(problem -> "/%s/src/example/AlsoBroken.java".formatted(PROJECT)
					.equals(problem.get("path"))), "nothing has compiled it, got " + problems);
			assertEquals(Boolean.FALSE, result.get("upToDate"));
			assertTrue(String.valueOf(result.get("staleness")).contains("eclipse_build"), "got " + result);

			TestFixture.build(javaProject.getProject());
			List<Map<String, Object>> afterBuild = (List<Map<String, Object>>) TestFixture
					.callAndParse("eclipse_get_problems", Map.of("project", PROJECT)).get("problems");
			assertTrue(afterBuild.stream().anyMatch(problem -> "/%s/src/example/AlsoBroken.java".formatted(PROJECT)
					.equals(problem.get("path"))), "after an explicit build it is there, got " + afterBuild);
		} finally {
			description.setAutoBuilding(autoBuilding);
			workspace.setDescription(description);
		}
	}

	@Test
	void rejectsAnUnknownProject() throws Exception {
		McpToolResult result = TestFixture.call("eclipse_get_problems", Map.of("project", "mcp-no-such-project"));

		assertTrue(result.isError(), result.text());
		assertTrue(result.text().contains("mcp-no-such-project"), result.text());
	}

	@Test
	void excludedTypesAreNotReportedAsResolvedAgainstAMarker() throws Exception {
		IProject project = fixture.createProject(PROJECT);
		IFile file = project.getFile("typed.txt");
		file.create(new ByteArrayInputStream(new byte[0]), true, new NullProgressMonitor());
		IMarker typed = file.createMarker("org.eclipse.jdt.core.problem");
		typed.setAttribute(IMarker.SEVERITY, IMarker.SEVERITY_ERROR);
		typed.setAttribute(IMarker.MESSAGE, "Flickers");
		typed.setAttribute(IMarker.LINE_NUMBER, 1);
		String marker = String.valueOf(TestFixture.callAndParse("eclipse_mark_problems", Map.of()).get("marker"));

		Map<String, Object> result = TestFixture.callAndParse("eclipse_get_problems", Map.of("project", PROJECT,
				"marker", marker, "excludeTypes", List.of("org.eclipse.jdt.core.problem")));

		// the excluded type is filtered from the current side, so without the same
		// filter on the baseline the problem would read as fixed
		assertEquals(Integer.valueOf(0), result.get("resolvedCount"), "got " + result);
	}

	@Test
	void rejectsAnUnknownSeverity() throws Exception {
		assertTrue(TestFixture.call("eclipse_get_problems", Map.of("severity", "critical")).isError());
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> onlyProblem(Map<String, Object> result) {
		List<Map<String, Object>> problems = (List<Map<String, Object>>) result.get("problems");
		assertEquals(1, problems.size(), "Expected exactly one problem, got " + problems);
		return problems.get(0);
	}

	private static void createMarker(IProject project, String fileName, int severity, String message, int line)
			throws Exception {
		IFile file = project.getFile(fileName);
		file.create(new ByteArrayInputStream(new byte[0]), true, new NullProgressMonitor());
		IMarker marker = file.createMarker(IMarker.PROBLEM);
		marker.setAttribute(IMarker.SEVERITY, severity);
		marker.setAttribute(IMarker.MESSAGE, message);
		marker.setAttribute(IMarker.LINE_NUMBER, line);
	}

	@Test
	void aFileCreatedRightAfterABuildIsReported() throws Exception {
		IJavaProject project = fixture.createJavaProject(PROJECT);
		TestFixture.addType(project, "sample", "Fine", "package sample; public class Fine { }");
		Path folder = project.getProject().getLocation().toPath().resolve("src/sample");
		rightAfterAFullBuild(() -> {
			Files.writeString(folder.resolve("Late.java"), "package sample; public class Late { int x = \"\"; }");
			Map<String, Object> result = TestFixture.callAndParse("eclipse_get_problems", Map.of("project", PROJECT));
			assertTrue(result.toString().contains("Late.java"), "the new error is missing: " + result);
			return null;
		});
	}

	@Test
	void aRefreshRightAfterABuildLosesNothing() throws Exception {
		IJavaProject project = fixture.createJavaProject(PROJECT);
		Path folder = project.getProject().getLocation().toPath().resolve("src");
		rightAfterAFullBuild(() -> {
			Files.writeString(folder.resolve("Late.java"), "public class Late { int x = \"\"; }");
			TestFixture.call("eclipse_refresh", Map.of("project", PROJECT));
			Map<String, Object> result = TestFixture.callAndParse("eclipse_get_problems", Map.of("project", PROJECT));
			assertTrue(result.toString().contains("Late.java"), "the new error is missing: " + result);
			return null;
		});
	}

	/** Switches auto-build on for {@code body}, which starts right after a full build. */
	private static void rightAfterAFullBuild(Callable<Void> body) throws Exception {
		boolean was = ResourcesPlugin.getWorkspace().isAutoBuilding();
		setAutoBuilding(true);
		try {
			WorkspaceSync.waitForBuild(null);
			// only a build of the whole workspace makes the platform skip the next auto-build
			ResourcesPlugin.getWorkspace().build(IncrementalProjectBuilder.FULL_BUILD, null);
			body.call();
		} finally {
			setAutoBuilding(was);
		}
	}

	private static void setAutoBuilding(boolean value) throws Exception {
		IWorkspaceDescription description = ResourcesPlugin.getWorkspace().getDescription();
		description.setAutoBuilding(value);
		ResourcesPlugin.getWorkspace().setDescription(description);
	}

	@Test
	void aProblemThatOnlyMovedIsNeitherNewNorResolved() throws Exception {
		var file = fixture.createProject(PROJECT).getFile("moved.txt");
		file.create("a\n".getBytes(java.nio.charset.StandardCharsets.UTF_8), IResource.FORCE, null);
		var marker = file.createMarker(IMarker.PROBLEM,
				Map.of(IMarker.MESSAGE, "same problem", IMarker.LINE_NUMBER,
						Integer.valueOf(3), IMarker.SEVERITY, Integer.valueOf(2)));
		Object taken = TestFixture.callAndParse("eclipse_mark_problems", Map.of()).get("marker");
		marker.setAttribute(IMarker.LINE_NUMBER, 7);

		Map<String, Object> result = TestFixture.callAndParse("eclipse_get_problems",
				Map.of("project", PROJECT, "marker", taken));

		assertEquals(Integer.valueOf(0), result.get("total"), "got " + result);
		assertEquals(Integer.valueOf(0), result.get("resolvedCount"), "got " + result);
		assertEquals(Integer.valueOf(1), result.get("movedCount"), "got " + result);
	}
}
