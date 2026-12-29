package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import javax.tools.ToolProvider;

import org.eclipse.core.resources.IMarker;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IWorkspaceDescription;
import org.eclipse.core.resources.IncrementalProjectBuilder;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IPath;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunchConfiguration;
import org.eclipse.debug.core.ILaunchConfigurationWorkingCopy;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.pde.launching.IPDELauncherConstants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.WorkspaceSync;
import com.vogella.eclipse.mcp.jdt.internal.RunTestsTool;

class RunTestsToolTest {

	private static final String TOOL = "eclipse_run_tests";

	private static final String PROJECT = "mcp-runtests-test";

	private static final String JUNIT6_PROJECT = "mcp-runtests-junit6-test";

	private final TestFixture fixture = new TestFixture();

	@TempDir
	Path temporary;

	@AfterEach
	void deleteTestProjects() throws Exception {
		fixture.dispose();
	}

	private IJavaProject withTests() throws Exception {
		return withTests(5);
	}

	/** A project on the given JUnit, 5 or later, with one passing and one failing test. */
	private IJavaProject withTests(int junitVersion) throws Exception {
		IJavaProject project = withJUnit(junitVersion);
		TestFixture.addType(project, "sample", "SampleTest", """
				package sample;
				import org.junit.jupiter.api.Test;
				import static org.junit.jupiter.api.Assertions.assertEquals;
				public class SampleTest {
					@Test
					public void passes() {
						assertEquals(1, 1);
					}
					@Test
					public void fails() {
						assertEquals("expected", "actual");
					}
				}
				""");
		TestFixture.build(project.getProject());
		return project;
	}

	private IJavaProject withJUnit(int junitVersion) throws Exception {
		IJavaProject project = fixture.createJavaProject(PROJECT);
		IClasspathEntry[] existing = project.getRawClasspath();
		IClasspathEntry[] withJUnit = new IClasspathEntry[existing.length + 1];
		System.arraycopy(existing, 0, withJUnit, 0, existing.length);
		// the literal container path, because JUnitCore is access restricted here: this
		// bundle does not require org.eclipse.jdt.junit.core, only the tool under test does
		withJUnit[existing.length] = JavaCore
				.newContainerEntry(new org.eclipse.core.runtime.Path("org.eclipse.jdt.junit.JUNIT_CONTAINER/" + junitVersion));
		project.setRawClasspath(withJUnit, null);
		return project;
	}

	private IJavaProject withVmArgumentTest() throws Exception {
		IJavaProject project = fixture.createJavaProject(PROJECT);
		IClasspathEntry[] existing = project.getRawClasspath();
		IClasspathEntry[] withJUnit = new IClasspathEntry[existing.length + 1];
		System.arraycopy(existing, 0, withJUnit, 0, existing.length);
		withJUnit[existing.length] = JavaCore.newContainerEntry(
				IPath.fromOSString("org.eclipse.jdt.junit.JUNIT_CONTAINER/5"));
		project.setRawClasspath(withJUnit, null);

		TestFixture.addType(project, "sample", "VmArgumentTest", """
				package sample;
				import org.junit.jupiter.api.Test;
				import static org.junit.jupiter.api.Assertions.assertEquals;
				public class VmArgumentTest {
					@Test
					public void receivesTheVmArgument() {
						assertEquals("ordinary", System.getProperty("example.test.scenario"));
					}
				}
				""");
		TestFixture.build(project.getProject());
		return project;
	}

	@Test
	void anUnknownTestMethodIsRefusedByName() throws Exception {
		withTests();
		TestFixture.assertRefused(TestFixture.call(TOOL,
				Map.of("project", PROJECT, "testClass", "sample.SampleTest", "testMethod", "nope")), "No method 'nope'");
	}

	@Test
	void anEditOutsideTheIdeIsTested() throws Exception {
		IJavaProject project = withTests();
		Path source = JavaCore.create(project.getProject()).findType("sample.SampleTest").getResource().getLocation()
				.toPath();
		Files.writeString(source, Files.readString(source).replace("\"actual\"", "\"expected\"").replace("passes()", "renamed()"));

		Map<String, Object> result = TestFixture.callAndParse(TOOL,
				Map.of("project", PROJECT, "testClass", "sample.SampleTest", "testMethod", "renamed",
						"timeoutSeconds", Integer.valueOf(120)));
		assertEquals(Integer.valueOf(1), result.get("passed"), result.toString());

		result = TestFixture.callAndParse(TOOL,
				Map.of("project", PROJECT, "testClass", "sample.SampleTest", "timeoutSeconds", Integer.valueOf(120)));
		assertEquals(Integer.valueOf(2), result.get("passed"), "the old class ran: " + result);
	}

	@Test
	void onlyCompilerErrorsCountAsCompileErrors() throws Exception {
		IJavaProject project = fixture.createJavaProject(PROJECT);
		IMarker other = project.getProject().createMarker(IMarker.PROBLEM);
		other.setAttribute(IMarker.SEVERITY, IMarker.SEVERITY_ERROR);
		assertEquals("[]", RunTestsTool.projectsWithErrors(project.getProject()).toString());

		TestFixture.addType(project, "sample", "Broken", "package sample; public class Broken { int x = \"\"; }");
		TestFixture.build(project.getProject());
		assertEquals("[\"" + PROJECT + "\"]", RunTestsTool.projectsWithErrors(project.getProject()).toString());
	}

	/**
	 * A project whose Jupiter API is version 6, which JDT launches through its own
	 * runner. The jar is built here because the test IDE resolves JUnit 5 only;
	 * JDT reads the version off the jar file name, so the name is the fixture.
	 */
	private IJavaProject withJUnit6OnTheBuildPath() throws Exception {
		IJavaProject project = fixture.createJavaProject(JUNIT6_PROJECT);
		Path sources = temporary.resolve("src/org/junit/jupiter/api/Test.java");
		Files.createDirectories(sources.getParent());
		Files.writeString(sources, """
				package org.junit.jupiter.api;
				import java.lang.annotation.*;
				@Retention(RetentionPolicy.RUNTIME) @Target(ElementType.METHOD)
				public @interface Test {}
				""");
		Path classes = temporary.resolve("classes");
		assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(),
				sources.toString()));
		Path jar = temporary.resolve("junit-jupiter-api-6.0.0.jar");
		try (JarOutputStream archive = new JarOutputStream(Files.newOutputStream(jar))) {
			archive.putNextEntry(new JarEntry("org/junit/jupiter/api/Test.class"));
			Files.copy(classes.resolve("org/junit/jupiter/api/Test.class"), archive);
			archive.closeEntry();
		}
		IClasspathEntry[] existing = project.getRawClasspath();
		IClasspathEntry[] withJUnit6 = new IClasspathEntry[existing.length + 1];
		System.arraycopy(existing, 0, withJUnit6, 0, existing.length);
		withJUnit6[existing.length] = JavaCore.newLibraryEntry(IPath.fromOSString(jar.toString()), null, null);
		project.setRawClasspath(withJUnit6, null);
		TestFixture.addType(project, "sample", "SampleTest", """
				package sample;
				import org.junit.jupiter.api.Test;
				public class SampleTest {
					@Test
					public void passes() {
					}
				}
				""");
		TestFixture.build(project.getProject());
		return project;
	}

	/**
	 * JUnit 6 has to be launched through JDT's junit6 runner, and picking junit5
	 * for it does not merely choose a different runner: the launch delegate
	 * rechecks the kind and aborts with "Cannot find
	 * 'org.junit.platform.commons.annotation.Testable' on project build path",
	 * naming the one library that IS on the path, so no test runs at all.
	 * <p>
	 * The dry run is what is assertable here, since this test IDE has no JUnit 6
	 * to launch; that a JUnit 6 project then runs was measured against a full SDK.
	 * Reported by JKutscha in PR #5.
	 */
	@Test
	void aJUnit6ProjectIsLaunchedAsJUnit6() throws Exception {
		withJUnit6OnTheBuildPath();

		Map<String, Object> result = TestFixture.callAndParse(TOOL,
				Map.of("project", JUNIT6_PROJECT, "dryRun", Boolean.TRUE));

		assertEquals("org.eclipse.jdt.junit.loader.junit6", result.get("testKind"), String.valueOf(result));
	}

	@Test
	void runsASavedConfigurationByNameWithoutChangingIt() throws Exception {
		withTests();
		ILaunchConfigurationWorkingCopy copy = DebugPlugin.getDefault().getLaunchManager()
				.getLaunchConfigurationType("org.eclipse.jdt.junit.launchconfig").newInstance(null, "mcp-saved-" + System.nanoTime());
		copy.setAttribute("org.eclipse.jdt.launching.PROJECT_ATTR", PROJECT);
		copy.setAttribute("org.eclipse.jdt.launching.MAIN_TYPE", "sample.SampleTest");
		copy.setAttribute("org.eclipse.jdt.junit.TEST_KIND", "org.eclipse.jdt.junit.loader.junit5");
		copy.setAttribute("org.eclipse.jdt.junit.TESTNAME", "other");
		ILaunchConfiguration saved = copy.doSave();
		try {
			Map<String, Object> result = TestFixture.callAndParse(TOOL, Map.of("configuration", saved.getName(),
					"testClass", "sample.SampleTest", "testMethod", "passes", "timeoutSeconds", Integer.valueOf(120)));

			assertEquals("done", result.get("state"), "the run did not finish: " + result);
			assertEquals("configuration", result.get("launchedAs"), result.toString());
			assertEquals(Integer.valueOf(1), result.get("total"), "only the named method should run: " + result);
			assertEquals("other", saved.getAttribute("org.eclipse.jdt.junit.TESTNAME", (String) null),
					"the saved one changed");
		} finally {
			saved.delete();
		}
	}

	@Test
	void runsASavedConfigurationAsSavedAndRefusesAnotherProject() throws Exception {
		withTests();
		ILaunchConfigurationWorkingCopy copy = DebugPlugin.getDefault().getLaunchManager()
				.getLaunchConfigurationType("org.eclipse.jdt.junit.launchconfig").newInstance(null, "mcp-saved-" + System.nanoTime());
		copy.setAttribute("org.eclipse.jdt.launching.PROJECT_ATTR", PROJECT);
		copy.setAttribute("org.eclipse.jdt.launching.MAIN_TYPE", "sample.SampleTest");
		copy.setAttribute("org.eclipse.jdt.junit.TEST_KIND", "org.eclipse.jdt.junit.loader.junit5");
		ILaunchConfiguration saved = copy.doSave();
		try {
			assertTrue(TestFixture.call(TOOL, Map.of("configuration", saved.getName(), "project", "another-project"))
					.isError(), "a project the configuration does not belong to");

			Map<String, Object> result = TestFixture.callAndParse(TOOL,
					Map.of("configuration", saved.getName(), "timeoutSeconds", Integer.valueOf(120)));

			assertEquals("done", result.get("state"), "the run did not finish: " + result);
			assertEquals("configuration", result.get("launchedAs"), result.toString());
			assertTrue(((Number) result.get("total")).intValue() >= 1, result.toString());
		} finally {
			saved.delete();
		}
	}

	@Test
	void refusesAConfigurationThatIsNoJUnitOneOrUnknown() throws Exception {
		withTests();

		assertTrue(TestFixture.call(TOOL, Map.of("configuration", "no such configuration")).isError());
		assertTrue(TestFixture.call(TOOL, Map.of("project", PROJECT, "product", "some.product", "pluginTest", "false"))
				.isError(), "a product needs a plug-in test");
		assertTrue(TestFixture.call(TOOL, Map.of("project", PROJECT, "product", "some.product", "application",
				"some.application", "pluginTest", "true")).isError(), "product and application exclude each other");
	}

	@Test
	void aProductRunStartsTheProductOffTheUiThread() throws Exception {
		ILaunchConfigurationWorkingCopy copy = DebugPlugin.getDefault().getLaunchManager()
				.getLaunchConfigurationType("org.eclipse.pde.ui.JunitLaunchConfig").newInstance(null, "mcp-product");
		copy.setAttribute(IPDELauncherConstants.APPLICATION, "org.eclipse.pde.junit.runtime.coretestapplication");
		copy.setAttribute(IPDELauncherConstants.APP_TO_TEST, "org.eclipse.ui.ide.workbench");

		RunTestsTool.testIn(copy, "com.example.product", null, false);

		assertNull(copy.getAttribute(IPDELauncherConstants.APPLICATION, (String) null));
		assertNull(copy.getAttribute(IPDELauncherConstants.APP_TO_TEST, (String) null));
		assertTrue(copy.getAttribute(IPDELauncherConstants.USE_PRODUCT, false));
		assertEquals("com.example.product", copy.getAttribute(IPDELauncherConstants.PRODUCT, ""));
		assertEquals(Boolean.FALSE, Boolean.valueOf(copy.getAttribute(IPDELauncherConstants.RUN_IN_UI_THREAD, true)));

		RunTestsTool.testIn(copy, null, "com.example.application", true);

		assertEquals("com.example.application", copy.getAttribute(IPDELauncherConstants.APP_TO_TEST, ""));
		assertEquals(Boolean.FALSE, Boolean.valueOf(copy.getAttribute(IPDELauncherConstants.USE_PRODUCT, true)));
	}

	@Test
	void aDryRunFindsTheTestTypesWithoutRunningThem() throws Exception {
		withTests();

		Map<String, Object> result = TestFixture.callAndParse(TOOL,
				Map.of("project", PROJECT, "dryRun", Boolean.TRUE));

		assertEquals(Boolean.TRUE, result.get("dryRun"));
		assertEquals("org.eclipse.jdt.junit.loader.junit5", result.get("testKind"),
				"JUnit 5 on the build path should be detected");
		@SuppressWarnings("unchecked")
		List<String> types = (List<String>) result.get("testTypes");
		assertTrue(types.contains("sample.SampleTest"), types.toString());
	}

	@Test
	void aJUnit6ProjectGetsTheJUnit6Runner() throws Exception {
		withTests(6);

		Map<String, Object> dryRun = TestFixture.callAndParse(TOOL,
				Map.of("project", PROJECT, "testClass", "sample.SampleTest", "dryRun", Boolean.TRUE));
		assertEquals("org.eclipse.jdt.junit.loader.junit6", dryRun.get("testKind"), dryRun.toString());

		Map<String, Object> result = TestFixture.callAndParse(TOOL, Map.of("project", PROJECT, "testClass",
				"sample.SampleTest", "testMethod", "passes", "timeoutSeconds", Integer.valueOf(120)));
		assertEquals("done", result.get("state"), "the run did not finish: " + result);
		assertEquals(Integer.valueOf(1), result.get("total"), "only the named method should run: " + result);
		assertEquals(Integer.valueOf(1), result.get("passed"), result.toString());
	}

	@Test
	void aDryRunReportsTheSuppliedVmArguments() throws Exception {
		withTests();

		Map<String, Object> result = TestFixture.callAndParse(TOOL,
				Map.of("project", PROJECT, "dryRun", Boolean.TRUE, "pluginTest", "false",
						"vmArguments", "-Dexample.test.scenario=dry-run"));

		assertEquals("-Dexample.test.scenario=dry-run", result.get("vmArguments"));
	}

	@Test
	void aBlankVmArgumentsDryRunDoesNotAddLaunchArguments() throws Exception {
		withTests();

		Map<String, Object> result = TestFixture.callAndParse(TOOL,
				Map.of("project", PROJECT, "dryRun", Boolean.TRUE, "pluginTest", "false", "vmArguments", "  "));

		assertNull(result.get("vmArguments"), result.toString());
	}

	@Test
	void anOrdinaryJUnitLaunchPassesVmArgumentsToTheTestJvm() throws Exception {
		withVmArgumentTest();

		Map<String, Object> result = TestFixture.callAndParse(TOOL,
				Map.of("project", PROJECT, "testClass", "sample.VmArgumentTest", "pluginTest", "false",
						"vmArguments", "-Dexample.test.scenario=ordinary", "timeoutSeconds", Integer.valueOf(120)));

		assertEquals("done", result.get("state"), "the run did not finish: " + result);
		assertEquals(Integer.valueOf(1), result.get("total"), result.toString());
		assertEquals(Integer.valueOf(1), result.get("passed"), result.toString());
	}

	@Test
	void runsTheTestsAndReportsTheFailureWithItsTrace() throws Exception {
		withTests();

		Map<String, Object> result = TestFixture.callAndParse(TOOL,
				Map.of("project", PROJECT, "testClass", "sample.SampleTest", "timeoutSeconds", Integer.valueOf(120)));

		assertEquals("done", result.get("state"), "the run did not finish: " + result);
		assertEquals(Integer.valueOf(2), result.get("total"));
		assertEquals(Integer.valueOf(1), result.get("passed"));
		// failure versus error is JDT's classification of the throwable, not ours, so
		// assert that exactly one test did not pass rather than which bucket it landed in
		assertEquals(1, ((Number) result.get("failed")).intValue() + ((Number) result.get("errors")).intValue(),
				"exactly one test should not have passed: " + result);

		@SuppressWarnings("unchecked")
		List<Map<String, Object>> tests = (List<Map<String, Object>>) result.get("tests");
		assertEquals(1, cases(tests).size(), "only the failure should be reported by default");
		assertEquals("sample.SampleTest", tests.get(0).get("class"));
		Map<?, ?> failure = (Map<?, ?>) cases(tests).get(0);
		assertEquals("fails", failure.get("method"));
		assertEquals("expected", failure.get("expected"));
		assertEquals("actual", failure.get("actual"));
		assertTrue(String.valueOf(failure.get("trace")).contains("sample.SampleTest.fails"), String.valueOf(failure));
		assertTrue(List.of("FAILURE", "ERROR").contains(failure.get("result")), String.valueOf(failure));

		int counted = ((Number) result.get("passed")).intValue() + ((Number) result.get("failed")).intValue()
				+ ((Number) result.get("errors")).intValue() + ((Number) result.get("ignored")).intValue();
		// a summary that does not add up is how 38 errors were once reported as zero
		assertEquals(((Number) result.get("total")).intValue(), counted, "the counters must account for every case: " + result);
		assertNull(result.get("countsInconsistent"));
		assertNull(result.get("unclassified"));
		assertEquals("junit", result.get("launchedAs"));
		assertNull(result.get("caveat"), "a project with no PDE nature needs no warning");

		Map<String, Object> polled = TestFixture.callAndParse("eclipse_get_test_results",
				Map.of("runId", (String) result.get("runId"), "includePassed", Boolean.TRUE));
		assertEquals(result.get("runId"), polled.get("runId"));
		assertEquals(2, cases((List<?>) polled.get("tests")).size(), "includePassed should report both");
	}

	@Test
	void aTestProcessThatEndsBeforeAnyTestIsAFailedRun() throws Exception {
		withTests();

		Map<String, Object> result = TestFixture.callAndParse(TOOL,
				Map.of("project", PROJECT, "testClass", "sample.SampleTest", "pluginTest", "false",
						"vmArguments", "-version", "timeoutSeconds", Integer.valueOf(120)));

		assertEquals("failed", result.get("state"), result.toString());
		assertEquals(Integer.valueOf(0), result.get("total"), result.toString());
		assertTrue(String.valueOf(result.get("message")).contains("before it reported any test"), result.toString());
	}

	@Test
	void aJUnit4ProcessThatEndsBeforeAnyTestIsAFailedRunToo() throws Exception {
		IJavaProject project = withJUnit(4);
		TestFixture.addType(project, "sample", "OldTest", """
				package sample;
				import org.junit.Test;
				public class OldTest {
					@Test
					public void passes() {
					}
				}
				""");
		TestFixture.build(project.getProject());

		Map<String, Object> result = TestFixture.callAndParse(TOOL,
				Map.of("project", PROJECT, "testClass", "sample.OldTest", "pluginTest", "false",
						"vmArguments", "-version", "timeoutSeconds", Integer.valueOf(120)));

		assertEquals("failed", result.get("state"), result.toString());
		assertTrue(String.valueOf(result.get("message")).contains("before it reported any test"), result.toString());
	}

	@Test
	void aTestProcessThatEndsHalfwayIsAnIncompleteRun() throws Exception {
		IJavaProject project = withTests();
		TestFixture.addType(project, "sample", "HaltingTest", """
				package sample;
				import org.junit.jupiter.api.AfterAll;
				import org.junit.jupiter.api.Test;
				public class HaltingTest {
					@Test
					public void passes() {
					}
					@AfterAll
					public static void halt() {
						Runtime.getRuntime().halt(0);
					}
				}
				""");
		TestFixture.build(project.getProject());

		Map<String, Object> result = TestFixture.callAndParse(TOOL, Map.of("project", PROJECT, "testClass",
				"sample.HaltingTest", "timeoutSeconds", Integer.valueOf(120)));

		assertEquals("incomplete", result.get("state"), result.toString());
		assertEquals(Integer.valueOf(1), result.get("passed"), result.toString());
	}

	@Test
	void anAbandonedRunStaysAbandonedWhenItsProcessEnds() throws Exception {
		IJavaProject project = withTests();
		TestFixture.addType(project, "sample", "SleepingTest", """
				package sample;
				import org.junit.jupiter.api.Test;
				public class SleepingTest {
					@Test
					public void sleeps() throws Exception {
						Thread.sleep(60_000);
					}
				}
				""");
		TestFixture.build(project.getProject());

		Map<String, Object> started = TestFixture.callAndParse(TOOL, Map.of("project", PROJECT, "testClass",
				"sample.SleepingTest", "timeoutSeconds", Integer.valueOf(3)));
		assertEquals("running", started.get("state"), started.toString());

		Map<String, Object> result = TestFixture.callAndParse("eclipse_get_test_results",
				Map.of("runId", (String) started.get("runId"), "abandon", Boolean.TRUE));

		assertEquals("abandoned", result.get("state"), result.toString());
	}

	@Test
	void runsASingleMethod() throws Exception {
		withTests();

		Map<String, Object> result = TestFixture.callAndParse(TOOL, Map.of("project", PROJECT, "testClass",
				"sample.SampleTest", "testMethod", "passes", "timeoutSeconds", Integer.valueOf(120)));

		assertEquals("done", result.get("state"), String.valueOf(result));
		assertEquals(Integer.valueOf(1), result.get("total"));
		assertEquals(Integer.valueOf(1), result.get("passed"));
	}

	@Test
	void aPlugInProjectRunAsPlainJUnitSaysWhyItsResultsAreSuspect() throws Exception {
		IJavaProject project = withTests();
		org.eclipse.core.resources.IProjectDescription description = project.getProject().getDescription();
		description.setNatureIds(
				new String[] { JavaCore.NATURE_ID, "org.eclipse.pde.PluginNature" });
		project.getProject().setDescription(description, new org.eclipse.core.runtime.NullProgressMonitor());

		// pluginTest false forces the plain launcher, which is the misleading case:
		// OSGi errors that read as broken tests. Launching a real platform here would
		// start a second Eclipse, which is too heavy for this suite.
		Map<String, Object> result = TestFixture.callAndParse(TOOL, Map.of("project", PROJECT, "testClass",
				"sample.SampleTest", "pluginTest", "false", "timeoutSeconds", Integer.valueOf(120)));

		assertEquals("junit", result.get("launchedAs"));
		assertTrue(String.valueOf(result.get("caveat")).contains("plain JUnit"), String.valueOf(result.get("caveat")));
	}

	@Test
	void runsSeveralClassesAndFindsTheirProject() throws Exception {
		IJavaProject project = withTests();
		TestFixture.addType(project, "sample", "OtherTest", """
				package sample;
				import org.junit.jupiter.api.Test;
				public class OtherTest {
					@Test
					public void passes() {
					}
				}
				""");
		TestFixture.build(project.getProject());

		Map<String, Object> result = TestFixture.callAndParse(TOOL, Map.of("testClasses",
				List.of("sample.SampleTest", "sample.OtherTest"), "timeoutSeconds", Integer.valueOf(120)));

		@SuppressWarnings("unchecked")
		List<Map<String, Object>> runs = (List<Map<String, Object>>) result.get("runs");
		assertEquals(2, runs.size(), String.valueOf(result));
		assertEquals(Integer.valueOf(2), runs.get(0).get("total"));
		assertEquals(Integer.valueOf(1), runs.get(1).get("total"));
		assertNull(result.get("notRun"));
	}

	@Test
	void rejectsAMethodWithoutAClass() throws Exception {
		withTests();

		McpToolResult result = TestFixture.call(TOOL, Map.of("project", PROJECT, "testMethod", "passes"));

		assertTrue(result.isError());
		assertTrue(result.text().contains("testClass"), result.text());
	}

	@Test
	void rejectsAnUnknownTestClass() throws Exception {
		withTests();

		McpToolResult result = TestFixture.call(TOOL, Map.of("project", PROJECT, "testClass", "sample.NoSuchTest"));

		assertTrue(result.isError());
		assertTrue(result.text().contains("NoSuchTest"), result.text());
	}

	@Test
	void rejectsANonJavaProject() throws Exception {
		fixture.createProject("mcp-runtests-plain");

		McpToolResult result = TestFixture.call(TOOL, Map.of("project", "mcp-runtests-plain"));

		assertTrue(result.isError());
		assertTrue(result.text().contains("not a Java project"), result.text());
	}

	/** The cases of the per class groups under 'tests'. */
	private static List<?> cases(List<?> groups) {
		return groups.stream().flatMap(group -> ((List<?>) ((Map<?, ?>) group).get("methods")).stream()).toList();
	}

	@Test
	void aFileCreatedRightAfterABuildIsTested() throws Exception {
		IJavaProject project = withTests();
		Path folder = project.getProject().getLocation().toPath().resolve("src/sample");
		rightAfterAFullBuild(() -> {
			Files.writeString(folder.resolve("LateTest.java"), """
					package sample;
					public class LateTest {
						@org.junit.jupiter.api.Test
						public void late() {
						}
					}
					""");
			Map<String, Object> result = TestFixture.callAndParse(TOOL,
					Map.of("project", PROJECT, "timeoutSeconds", Integer.valueOf(120)));
			assertEquals(Integer.valueOf(3), result.get("total"), "the new class did not run: " + result);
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
}
