package com.vogella.eclipse.mcp.gradle.internal;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.OperationCanceledException;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.IJobChangeEvent;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.core.runtime.jobs.JobChangeAdapter;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Lists the tasks of a Gradle project through the model Buildship exposes.
 */
public final class ListGradleTasksTool implements IMcpTool {

	/** Model requests still in flight, so a call that outlasts the wait finds its answer on the next one. */
	private static final Map<String, Loading> PENDING = new ConcurrentHashMap<>();

	/** How long an answer nobody came back for is still handed out. */
	private static final long KEPT_NANOS = TimeUnit.MINUTES.toNanos(5);

	private static final class Loading extends CompletableFuture<List<GradleTaskInfo>> {
		private volatile long ended;

		Loading() {
			whenComplete((tasks, error) -> ended = System.nanoTime());
		}

		boolean isStale() {
			return isDone() && System.nanoTime() - ended > KEPT_NANOS;
		}
	}

	@Override
	public String getName() {
		return "eclipse_list_gradle_tasks";
	}

	@Override
	public String getDescription() {
		return "Lists Gradle tasks of a project and subprojects. RUNS GRADLE configuration, executing build scripts and possibly downloading. If state is running, call again.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "project":     {"type":"string","description":"Gradle project name."},
				    "projectPath": {"type":"string","description":"Only this Gradle project, e.g. ':app'."},
				    "includeAll":  {"type":"boolean","default":false,"description":"Include non-public tasks (no group)."},
				    "maxResults":  {"type":"integer","default":200,"minimum":1,"maximum":2000}
				  },
				  "required": ["project"],
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		if (!Buildship.isAvailable()) {
			return McpToolResult.error(Buildship.unavailable());
		}
		ToolArguments args = ToolArguments.of(arguments);
		Buildship.Lookup found = Buildship.find(args.getString("project"));
		if (found.failed()) {
			return McpToolResult.error(found.error());
		}
		IProject project = found.project();
		Loading request = PENDING.compute(project.getName(),
				(name, known) -> known == null || known.isStale() ? load(project) : known);
		List<GradleTaskInfo> tasks;
		try {
			tasks = request.get(Math.max(1, CallBudget.boundedWaitSeconds(CallBudget.maxWaitSeconds())), TimeUnit.SECONDS);
		} catch (TimeoutException e) {
			return McpToolResult.of(new JsonObject().put("project", project.getName()).put("state", "running")
					.put("note", "Gradle is still loading the model, which the call timeout does not wait for. Ask again for the list.")
					.toString());
		} catch (ExecutionException e) {
			PENDING.remove(project.getName(), request);
			return McpToolResult.error("Could not read the Gradle tasks of '%s': %s".formatted(project.getName(),
					GradleRuns.describe(e.getCause())));
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return McpToolResult.error("Interrupted while reading the Gradle tasks.");
		}
		PENDING.remove(project.getName(), request);
		return McpToolResult.of(describe(project, tasks, args).toString());
	}

	private static Loading load(IProject project) {
		Loading future = new Loading();
		Job job = Job.create("Listing Gradle tasks of " + project.getName(), (IProgressMonitor jobMonitor) -> {
			try {
				future.complete(GradleOperations.listTasks(project, jobMonitor));
			} catch (Exception | LinkageError e) {
				future.completeExceptionally(e);
			}
			return Status.OK_STATUS;
		});
		job.addJobChangeListener(new JobChangeAdapter() {
			@Override
			public void done(IJobChangeEvent event) {
				// a job cancelled before it ran never got to answer
				future.completeExceptionally(new OperationCanceledException("The request was cancelled."));
			}
		});
		job.setPriority(Job.LONG);
		job.schedule();
		return future;
	}

	private static JsonObject describe(IProject project, List<GradleTaskInfo> tasks, ToolArguments args) {
		String projectPath = args.getString("projectPath");
		boolean all = args.getBoolean("includeAll", false);
		int max = args.getInt("maxResults", 200, 1, 2000);
		List<GradleTaskInfo> selected = tasks.stream()
				.filter(task -> projectPath == null || projectPath.equals(task.project()))
				.filter(task -> all || task.isPublic()).toList();
		JsonArray listed = new JsonArray();
		for (GradleTaskInfo task : selected) {
			if (listed.size() >= max) {
				break;
			}
			listed.add(new JsonObject().put("path", task.path()).put("name", task.name())
					.put("project", task.project()).put("group", task.group())
					.put("description", task.description()));
		}
		return new JsonObject().put("project", project.getName())
				.put("total", Integer.valueOf(selected.size()))
				.put("truncated", Boolean.valueOf(selected.size() > listed.size()))
				.put("tasks", listed);
	}
}
