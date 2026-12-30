package com.vogella.eclipse.mcp.p2.internal;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;

import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.OperationCanceledException;
import org.eclipse.core.runtime.jobs.IJobChangeEvent;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.core.runtime.jobs.JobChangeAdapter;
import org.eclipse.equinox.p2.core.IProvisioningAgent;
import org.eclipse.equinox.p2.engine.IProfileRegistry;
import org.eclipse.equinox.p2.engine.ProvisioningContext;
import org.eclipse.equinox.p2.operations.ProfileChangeOperation;
import org.eclipse.equinox.p2.operations.ProvisioningJob;
import org.eclipse.equinox.p2.repository.metadata.IMetadataRepositoryManager;
import org.osgi.framework.BundleContext;
import org.osgi.framework.FrameworkUtil;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.Stopwatch;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Shared plumbing for the provisioning tools: the agent, the repository
 * allowlist and the job handles.
 */
final class Provisioning {

	private static final AtomicLong IDS = new AtomicLong();

	private static final Map<String, Operation> OPERATIONS = new LinkedHashMap<>() {
		private static final long serialVersionUID = 1L;

		@Override
		protected boolean removeEldestEntry(Map.Entry<String, Operation> eldest) {
			return size() > 10 && !eldest.getValue().running;
		}
	};

	private static String lastId;

	private Provisioning() {
	}

	/** One provisioning job, polled through {@code eclipse_get_provisioning_status}. */
	static final class Operation {

		private final String id;
		private final String kind;
		private final Stopwatch clock = new Stopwatch();
		private final CountDownLatch finished = new CountDownLatch(1);

		private final List<Runnable> cleanup = new ArrayList<>();

		private boolean cleanedUp;

		private volatile boolean running = true;
		private volatile String state = "running";
		private volatile String message;
		private volatile JsonArray changes = new JsonArray();
		private volatile int changesTotal = -1;
		private volatile boolean changesTruncated;
		private volatile String previousConfiguration;
		private volatile JsonArray trustPrompts = new JsonArray();

		/** How many p2 asked about, which is more than the list keeps. */
		private volatile int trustPromptCount;
		private volatile boolean trustedUnsigned;
		private volatile JsonObject plan;
		private volatile Job job;

		Operation(String id, String kind) {
			this.id = id;
			this.kind = kind;
		}

		boolean await(long seconds) throws InterruptedException {
			return finished.await(seconds, TimeUnit.SECONDS);
		}

		JsonObject toJson() {
			JsonObject json = new JsonObject().put("operationId", id)
					.put("kind", kind)
					.put("state", state)
					.put("elapsedMillis", clock.millis())
					.put("changes", changes)
					.put("message", message)
					.put("previousConfiguration", previousConfiguration)
					.put("trustedUnsigned", trustedUnsigned)
					// one key whatever happened: naming it after the intention hid what
					// p2 had actually asked about when the operation then failed on trust
					.put("trustPrompts", trustPrompts)
					.put("trustPromptsTotal", Integer.valueOf(trustPromptCount))
					.put("trustPromptsTruncated", Boolean.valueOf(trustPromptCount > trustPrompts.size()));
			if (plan != null) {
				json.put("plan", plan);
			}
			if (changesTotal >= 0) {
				json.put("total", Integer.valueOf(changesTotal)).put("truncated", Boolean.valueOf(changesTruncated));
			}
			if (!trustPrompts.isEmpty() && trustedUnsigned) {
				json.put("trustNote",
						"p2 asked whether to trust content that is unsigned or signed by a certificate this IDE does not trust, and this server accepted it, because an install it performs is unattended and there is nobody to answer a dialog. A client can configure a new repository through eclipse_add_repository, so which sites are configured does not bound this. Nothing was added to the IDE's permanent trust store. Pass trustUnsigned false to refuse instead.");
			}
			if (!trustPrompts.isEmpty() && !trustedUnsigned) {
				json.put("blockedBy",
						"trustUnsigned was false, so this server refused content that is unsigned or signed by an untrusted certificate rather than installing it.");
			}
			if ("done".equals(state)) {
				json.put("restartRequired", true)
						.put("note",
								"The new code is not active until the IDE restarts. Use eclipse_restart, which works independently of this tool, so a half applied update can still be recovered. If the update turns out to be bad, revert from Help > About > Installation Details > Installation History using the previousConfiguration timestamp above.");
			}
			return json;
		}
	}

	static synchronized Operation start(String kind, Function<Operation, Job> jobFactory) {
		String id = "provisioning-" + IDS.incrementAndGet();
		Operation operation = new Operation(id, kind);
		operation.previousConfiguration = currentConfiguration();
		OPERATIONS.put(id, operation);
		lastId = id;
		Job job = jobFactory.apply(operation);
		operation.job = job;
		job.addJobChangeListener(new JobChangeAdapter() {
			@Override
			public void done(IJobChangeEvent event) {
				// before anything is released, so an answer built by a waiter already
				// carries what the cleanup records
				runCleanup(operation);
				IStatus status = event.getResult();
				operation.state = ProvisioningStatus.stateOf(status);
				if (status != null && status.getSeverity() != IStatus.OK) {
					operation.message = ProvisioningStatus.describe(status);
				}
				operation.clock.stop();
				operation.running = false;
				operation.finished.countDown();
			}
		});
		job.schedule();
		return operation;
	}

	/**
	 * Starts the resolved operation's job, answering p2's trust prompts for it, or answers {@code null} when p2 made no
	 * job for it.
	 *
	 * @param describe records what the operation changes, before anyone can see it
	 */
	static Operation apply(IProvisioningAgent agent, ProfileChangeOperation resolved, String kind, boolean trustUnsigned,
			Consumer<Operation> describe) {
		HeadlessTrust trust = new HeadlessTrust(trustUnsigned);
		HeadlessTrust.install(agent, trust);
		ProvisioningJob job = resolved.getProvisioningJob(null);
		if (job == null) {
			HeadlessTrust.restore(agent, trust);
			return null;
		}
		Operation handle = start(kind, tracked -> {
			describe.accept(tracked);
			return job;
		});
		onFinished(handle, () -> {
			setTrust(handle, trust, trustUnsigned);
			HeadlessTrust.restore(agent, trust);
		});
		return handle;
	}

	/** The operation's answer, after waiting for it as {@code wait} and {@code timeoutSeconds} ask. */
	static JsonObject answer(Operation handle, ToolArguments args) {
		String waitNote = null;
		if (args.getBoolean("wait", false)) {
			int requested = args.getInt("timeoutSeconds", 25, 1, 3600);
			int bounded = CallBudget.boundedWaitSeconds(requested);
			boolean finished = false;
			try {
				finished = handle.await(bounded);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			waitNote = finished ? null : CallBudget.clampNote(requested, bounded, "eclipse_get_provisioning_status");
		}
		JsonObject answer = handle.toJson();
		if (waitNote != null) {
			answer.put("waitNote", waitNote);
		}
		return answer;
	}

	/** Records a finished operation that never needed a job, such as a failed resolve. */
	static Operation record(String kind, String state, String message, JsonArray changes) {
		return record(kind, state, message, changes, -1, false);
	}

	/** Records a finished operation with the count behind a {@code maxResults} cap, set before anyone can see it. */
	static synchronized Operation record(String kind, String state, String message, JsonArray changes, int total,
			boolean truncated) {
		String id = "provisioning-" + IDS.incrementAndGet();
		Operation operation = new Operation(id, kind);
		operation.previousConfiguration = currentConfiguration();
		operation.state = state;
		operation.message = message;
		operation.changes = changes == null ? new JsonArray() : changes;
		operation.changesTotal = total;
		operation.changesTruncated = truncated;
		operation.running = false;
		operation.clock.stop();
		runCleanup(operation);
		operation.finished.countDown();
		OPERATIONS.put(id, operation);
		lastId = id;
		return operation;
	}

	/**
	 * Runs {@code after} once the operation's job has finished, however it ended,
	 * and before anyone waiting on the operation is released.
	 */
	static void onFinished(Operation operation, Runnable after) {
		boolean now;
		synchronized (operation) {
			now = operation.cleanedUp;
			if (!now) {
				operation.cleanup.add(after);
			}
		}
		if (now) {
			after.run();
		}
	}

	private static void runCleanup(Operation operation) {
		List<Runnable> steps;
		synchronized (operation) {
			operation.cleanedUp = true;
			steps = List.copyOf(operation.cleanup);
		}
		for (Runnable step : steps) {
			try {
				step.run();
			} catch (RuntimeException e) {
				ILog.of(Provisioning.class).error("Cleanup after " + operation.id + " failed", e);
			}
		}
	}

	/** Cancels a running operation. p2's jobs honour cancellation. */
	static boolean cancel(Operation operation) {
		Job job = operation.job;
		if (job == null || !operation.running) {
			return false;
		}
		// before the cancel, so the done listener's final state overwrites it and never the reverse
		operation.state = "cancelling";
		job.cancel();
		return true;
	}

	static synchronized Operation find(String id) {
		return OPERATIONS.get(id);
	}

	static synchronized Operation findLatest() {
		return lastId == null ? null : OPERATIONS.get(lastId);
	}

	/** The ids still held, oldest first, for a caller that has to name one. */
	static synchronized List<String> ids() {
		return List.copyOf(OPERATIONS.keySet());
	}

	static void setChanges(Operation operation, JsonArray changes) {
		setChanges(operation, changes, -1, false);
	}

	/** Records the change list with the count behind a {@code maxResults} cap. */
	static void setChanges(Operation operation, JsonArray changes, int total, boolean truncated) {
		operation.changes = changes;
		operation.changesTotal = total;
		operation.changesTruncated = truncated;
	}

	static void setPlan(Operation operation, JsonObject plan) {
		operation.plan = plan;
	}

	/** Records what p2 asked about, so the answer is visible instead of looking like a slow download. */
	static void setTrust(Operation operation, HeadlessTrust trust, boolean trustUnsigned) {
		JsonArray prompts = JsonArray.of(trust.prompts());
		operation.trustPrompts = prompts;
		operation.trustPromptCount = trust.promptCount();
		operation.trustedUnsigned = trustUnsigned && trust.prompted();
	}

	static IProvisioningAgent agent() {
		BundleContext context = FrameworkUtil.getBundle(Provisioning.class).getBundleContext();
		if (context == null) {
			return null;
		}
		var reference = context.getServiceReference(IProvisioningAgent.class);
		return reference == null ? null : context.getService(reference);
	}

	/**
	 * The repositories the IDE is already configured with.
	 * <p>
	 * Installing from an arbitrary URL runs network code, so the allowlist is what the
	 * user already trusted.
	 */
	static List<URI> knownRepositories(IProvisioningAgent agent) {
		IMetadataRepositoryManager manager = agent.getService(IMetadataRepositoryManager.class);
		if (manager == null) {
			return List.of();
		}
		List<URI> known = new ArrayList<>();
		for (URI uri : manager.getKnownRepositories(IMetadataRepositoryManager.REPOSITORIES_ALL)) {
			known.add(uri);
		}
		return known;
	}

	/**
	 * Re-reads the configured repositories and reports the state of each.
	 * <p>
	 * A stale p2 cache reports "no updates found", like a current IDE does. The composite
	 * document has to be re-read too, because a release replaces the child rather than adding one.
	 */
	private static JsonArray describe(IProvisioningAgent agent, boolean refresh, List<URI> locations,
			Collection<String> unread, IProgressMonitor monitor) {
		IMetadataRepositoryManager manager = agent.getService(IMetadataRepositoryManager.class);
		JsonArray reported = new JsonArray();
		if (manager == null) {
			return reported;
		}
		for (URI uri : locations) {
			JsonObject entry = new JsonObject().put("uri", uri.toString());
			if (refresh) {
				try {
					manager.refreshRepository(uri, monitor);
					refreshArtifacts(agent, uri, monitor);
					entry.put("refreshed", Boolean.TRUE);
				} catch (org.eclipse.equinox.p2.core.ProvisionException | OperationCanceledException e) {
					entry.put("refreshed", Boolean.FALSE).put("error", e.getMessage());
					unread.add(uri.toString());
				}
			} else {
				entry.put("refreshed", Boolean.FALSE);
			}
			String timestamp = manager.getRepositoryProperty(uri, org.eclipse.equinox.p2.repository.IRepository.PROP_TIMESTAMP);
			entry.put("timestamp", timestamp == null ? null : stamp(timestamp));
			reported.add(entry);
		}
		return reported;
	}

	private static String stamp(String millis) {
		try {
			return millis + " (" + when(Long.parseLong(millis)) + ")";
		} catch (NumberFormatException e) {
			return millis;
		}
	}

	static List<String> stringList(Map<String, Object> arguments, String name) {
		List<String> values = new ArrayList<>();
		if (arguments != null && arguments.get(name) instanceof List<?> list) {
			for (Object entry : list) {
				String value = String.valueOf(entry).trim();
				if (!value.isEmpty()) {
					values.add(value);
				}
			}
		}
		return values;
	}

	/** The installed units matching {@code ids}, for scoping an update to named things. */
	static Set<org.eclipse.equinox.p2.metadata.IInstallableUnit> installedUnits(IProvisioningAgent agent,
			List<String> ids) {
		IProfileRegistry registry = agent.getService(IProfileRegistry.class);
		var profile = registry == null ? null : registry.getProfile(IProfileRegistry.SELF);
		Set<org.eclipse.equinox.p2.metadata.IInstallableUnit> units = new LinkedHashSet<>();
		if (profile == null) {
			return units;
		}
		for (String id : ids) {
			profile.query(org.eclipse.equinox.p2.query.QueryUtil.createIUQuery(id), null).forEach(units::add);
		}
		return units;
	}

	/**
	 * A new, unresolved update operation for {@code units} against every enabled repository.
	 * <p>
	 * A scope to the repositories supplying a unit finds where the INSTALLED version lives,
	 * which with a composite whose child changes per release never holds a newer one. The
	 * operation is new because an {@code UpdateOperation} keeps each unit's updates from its
	 * first resolution, so re-resolving the scoped one returns the same empty answer.
	 */
	static org.eclipse.equinox.p2.operations.UpdateOperation widenToAllRepositories(IProvisioningAgent agent,
			Collection<org.eclipse.equinox.p2.metadata.IInstallableUnit> units, Collection<String> unread,
			IProgressMonitor monitor) {
		// the metadata was refreshed for the scoped repositories only, so the enabled
		// ones, the composite among them, are still whatever p2 had cached. Widening
		// the scope without widening the refresh reads the same stale answer from a
		// bigger set: the composite's child list is exactly what has changed
		describeRepositories(agent, true, null, unread, monitor);
		var operation = new org.eclipse.equinox.p2.operations.UpdateOperation(
				new org.eclipse.equinox.p2.operations.ProvisioningSession(agent), units);
		operation.setProvisioningContext(new ProvisioningContext(agent));
		return operation;
	}

	/**
	 * The repositories that can supply {@code units}, resolved through composite
	 * children and references.
	 * <p>
	 * Cheaper than refreshing every configured site, one network round trip each.
	 */
	static URI[] sourcesFor(IProvisioningAgent agent,
			Collection<org.eclipse.equinox.p2.metadata.IInstallableUnit> units, IProgressMonitor monitor) {
		if (units.isEmpty()) {
			return null;
		}
		ProvisioningContext context = new ProvisioningContext(agent);
		Map<URI, Set<org.eclipse.equinox.p2.metadata.IInstallableUnit>> sources = context
				.getInstallableUnitSources(units, monitor);
		return sources == null || sources.isEmpty() ? null : sources.keySet().toArray(URI[]::new);
	}

	/**
	 * Restricts an operation to {@code locations}, or leaves it workspace wide when
	 * {@code locations} is null. Only the named repositories are loaded at all.
	 */
	static ProvisioningContext scope(IProvisioningAgent agent, URI[] locations) {
		ProvisioningContext context = new ProvisioningContext(agent);
		if (locations != null && locations.length > 0) {
			context.setMetadataRepositories(locations);
		}
		return context;
	}

	/**
	 * Refreshes the artifact side of a repository as well as its metadata.
	 * <p>
	 * Skipping this leaves the cached artifact composite pointing at a replaced child, so the
	 * update resolves and then fails in the download phase with "No repository found containing".
	 */
	static void refreshArtifacts(IProvisioningAgent agent, URI uri, IProgressMonitor monitor) {
		var artifacts = agent.getService(org.eclipse.equinox.p2.repository.artifact.IArtifactRepositoryManager.class);
		if (artifacts == null || !artifacts.contains(uri)) {
			return;
		}
		try {
			artifacts.refreshRepository(uri, monitor);
		} catch (org.eclipse.equinox.p2.core.ProvisionException | OperationCanceledException e) {
			// a site with no artifact repository of its own is normal, and the
			// metadata refresh above is what the caller asked about
		}
	}

	/**
	 * Refreshes just {@code locations}, or every configured repository when null, and adds the ones that could not be read
	 * to {@code unread}.
	 */
	static JsonArray describeRepositories(IProvisioningAgent agent, boolean refresh, URI[] locations,
			Collection<String> unread, IProgressMonitor monitor) {
		List<URI> scoped = locations == null ? knownRepositories(agent) : List.of(locations);
		return describe(agent, refresh, scoped, unread, monitor);
	}

	/** The timestamp of the current configuration, which is the revert point. */
	private static String currentConfiguration() {
		IProvisioningAgent agent = agent();
		if (agent == null) {
			return null;
		}
		IProfileRegistry registry = agent.getService(IProfileRegistry.class);
		if (registry == null) {
			return null;
		}
		long[] timestamps = registry.listProfileTimestamps(IProfileRegistry.SELF);
		if (timestamps == null || timestamps.length == 0) {
			return null;
		}
		long latest = timestamps[timestamps.length - 1];
		return latest + " (" + when(latest) + ")";
	}

	/** {@code millis} as ISO-8601 in the IDE's time zone, with its offset, so the text does not depend on the locale. */
	static String when(long millis) {
		return Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toOffsetDateTime().toString();
	}
}
