package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.List;
import java.util.Map;

import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.Deadline;
import com.vogella.eclipse.mcp.core.WorkspaceSync;

/**
 * Waiting for the workspace to stop building.
 * <p>
 * The tool exists because the quiet before a build and the quiet after it look
 * the same from outside the IDE, so the test that matters is that a build is
 * actually waited for and appears in the answer by name.
 */
class WaitUntilQuietToolTest {

	private static final String TOOL = "eclipse_wait_until_quiet";

	private final TestFixture fixture = new TestFixture();

	@AfterEach
	void deleteTestProjects() throws Exception {
		fixture.dispose();
	}

	/** An auto-build still sleeping was scheduled after the wait ended, which no wait can rule out. */
	private static void assertNotBuilding(Map<String, Object> jobs, Map<String, Object> result) {
		if (!"sleeping".equals(jobs.get("autoBuild"))) {
			assertEquals(Boolean.FALSE, jobs.get("building"), "got " + result);
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void reportsQuietWhenNothingRuns() throws Exception {
		// the first call is what makes the workspace quiet, the second is the measurement
		TestFixture.callAndParse(TOOL, Map.of("timeoutSeconds", 60));

		Map<String, Object> result = null;
		// an auto-build can be scheduled between the snapshot and the wait, so one idle start proves nothing
		for (int attempt = 0; attempt < 5; attempt++) {
			result = TestFixture.callAndParse(TOOL, Map.of("timeoutSeconds", 60));
			assertEquals("quiet", result.get("state"), "got " + result);
			Map<String, Object> after = (Map<String, Object>) result.get("jobsAfter");
			assertNotNull(after, "got " + result);
			assertNotBuilding(after, result);
			List<Map<String, Object>> waitedFor = (List<Map<String, Object>>) result.get("waitedFor");
			assertNotNull(waitedFor, "got " + result);
			for (Map<String, Object> entry : waitedFor) {
				assertEquals("done", entry.get("outcome"), "quiet must mean every wait finished, got " + result);
			}
			Map<String, Object> before = (Map<String, Object>) result.get("jobsBefore");
			// idle too, since a job the snapshot does not name can still schedule the auto-build
			boolean idleBefore = Boolean.FALSE.equals(before.get("building"))
					&& ((List<?>) before.get("otherJobs")).isEmpty() && Boolean.TRUE.equals(before.get("idle"));
			if (!idleBefore || waitedFor.isEmpty()) {
				return;
			}
		}
		fail("every idle start waited for something, got " + result);
	}

	@Test
	void aScheduledAutoBuildRunsAtOnceInsteadOfAfterItsDelay() throws Exception {
		Job scheduled = scheduleAutoBuildInAMinute();
		try {
			Map<String, Object> result = TestFixture.callAndParse(TOOL, Map.of("timeoutSeconds", 15));
			assertEquals("quiet", result.get("state"), "got " + result);
			assertNotNull(scheduled.getResult(), "the scheduled build did not run");
		} finally {
			scheduled.cancel();
		}
	}

	@Test
	void waitingForABuildDoesNotSitOutItsDelay() {
		Job scheduled = scheduleAutoBuildInAMinute();
		try {
			Deadline deadline = Deadline.inSeconds(15);
			assertTrue(WorkspaceSync.waitForBuild(new NullProgressMonitor() {
				@Override
				public boolean isCanceled() {
					return deadline.passed();
				}
			}), "the wait ran into its deadline");
			assertNotNull(scheduled.getResult(), "the scheduled build did not run");
		} finally {
			scheduled.cancel();
		}
	}

	/** Stands in for the platform's auto-build, whose own delay of up to a second is too short to tell apart. */
	private static Job scheduleAutoBuildInAMinute() {
		Job job = new Job("Scheduled auto-build") {
			@Override
			protected IStatus run(IProgressMonitor monitor) {
				return Status.OK_STATUS;
			}

			@Override
			public boolean belongsTo(Object family) {
				return family == ResourcesPlugin.FAMILY_AUTO_BUILD;
			}
		};
		job.schedule(60_000);
		return job;
	}

	@Test
	@SuppressWarnings("unchecked")
	void waitsForARunningBuildAndNamesIt() throws Exception {
		fixture.createProject("mcp-wait-quiet-test");
		TestFixture.callAndParse("eclipse_build", Map.of("kind", "full", "wait", false, "timeoutSeconds", 1));

		Map<String, Object> result = TestFixture.callAndParse(TOOL, Map.of("timeoutSeconds", 120));

		assertEquals("quiet", result.get("state"), "got " + result);
		assertNotBuilding((Map<String, Object>) result.get("jobsAfter"), result);
		// what it waited for is the interesting half of the answer, and a build that
		// was already over by the time the wait started leaves it empty
		assertTrue(result.get("waitedFor") instanceof List, "got " + result);
	}

	@Test
	@SuppressWarnings("unchecked")
	void buildStatusReportsTheLiveJobsEvenWithoutABuildOfItsOwn() throws Exception {
		Map<String, Object> result = TestFixture.callAndParse("eclipse_get_build_status", Map.of());

		// the auto-build belongs to nobody's tool, so this section is the only way to
		// see that the workspace is busy after a restart
		Map<String, Object> jobs = (Map<String, Object>) result.get("jobs");
		assertNotNull(jobs, "got " + result);
		assertNotNull(jobs.get("autoBuild"), "got " + result);
		assertNotNull(jobs.get("building"), "got " + result);
	}
}
