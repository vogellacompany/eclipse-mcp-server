package com.vogella.eclipse.mcp.ide.internal;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IProjectDescription;
import org.eclipse.core.resources.IWorkspace;
import org.eclipse.core.resources.IWorkspaceDescription;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.jobs.IJobChangeEvent;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.core.runtime.jobs.JobChangeAdapter;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.internal.wizards.datatransfer.SmartImportJob;
import org.eclipse.ui.wizards.datatransfer.ProjectConfigurator;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.FileLocations;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;
import com.vogella.eclipse.mcp.ui.internal.Workbenches;

/**
 * Imports projects that already exist on disk, through the platform's own smart
 * import.
 * <p>
 * This lives in the ide bundle rather than in basic because
 * {@link SmartImportJob} is in {@code org.eclipse.ui.ide}, and it is reached
 * through a discouraged access to an {@code x-internal} package. That was a
 * deliberate decision: the alternative is a hand written walk for {@code
 * .project} files, which is what this replaced, and which could not import a
 * Maven or Gradle module that has no {@code .project} yet. Driving the
 * configurators is the whole point, and there is no public entry point that
 * does it.
 * <p>
 * Three hazards of that class are handled here rather than discovered later.
 * It raises a modal question when it decides the root project is not worth
 * keeping, and that branch is reachable only when no directories to import were
 * set, so this always sets them, from the proposals it just read. It switches
 * auto-build off for the duration, and before eclipse.platform.ui#4256 any
 * exception leaves it off for good; this restores what it found. And it creates a project for every
 * directory it is handed whatever {@code configureProjects} says, which writes a
 * {@code .project} file, so {@code configure false} filters the proposals down
 * to what is already a project rather than passing on everything a configurator
 * merely recognised.
 */
@SuppressWarnings("restriction")
public final class ImportProjectTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_import_project";
	}

	@Override
	public String getDescription() {
		return "Imports existing on-disk projects, including nested ones, into the workspace via smart import. MODIFIES THE WORKSPACE; a dry run unless dryRun is false. A large import can outlast the call and keeps running. Check progress with eclipse_list_projects.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "location":   {"type":"string","description":"Absolute directory, searched at any depth."},
				    "configure":  {"type":"boolean","default":false,"description":"Run project configurators to import modules without .project (e.g. Maven, Gradle); WRITES .project and .classpath."},
				    "dryRun":     {"type":"boolean","default":true},
				    "maxResults": {"type":"integer","default":100,"minimum":1,"maximum":1000,"description":"Projects listed; all found are still imported."},
				    "timeoutSeconds": {"type":"integer","default":25,"minimum":1,"maximum":3600}
				  },
				  "required": ["location"],
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		if (!PlatformUI.isWorkbenchRunning()) {
			// before eclipse.platform.ui#4316 SmartImportJob needs PlatformUI for every project
			// it creates, whether or not any working set was asked for
			return McpToolResult.error(Workbenches.noIde());
		}
		ToolArguments args = ToolArguments.of(arguments);
		String location = args.getString("location");
		if (location == null) {
			return McpToolResult.error("The argument 'location' is required: the absolute path of the directory to import from.");
		}
		File directory = new File(location);
		if (!directory.isDirectory()) {
			return McpToolResult.error("'%s' is not a directory on this machine.".formatted(location));
		}
		boolean configure = args.getBoolean("configure", false);
		boolean dryRun = args.getBoolean("dryRun", true);
		int maxResults = args.getInt("maxResults", 100, 1, 1000);
		int requested = args.getInt("timeoutSeconds", 25, 1, 3600);
		int waitSeconds = CallBudget.boundedWaitSeconds(requested);

		SmartImportJob job = new SmartImportJob(directory, Collections.emptySet(), configure, true);
		IWorkspace workspace = ResourcesPlugin.getWorkspace();
		boolean wasAutoBuilding = workspace.isAutoBuilding();
		Map<File, List<ProjectConfigurator>>[] scanned = newProposalHolder();

		// the scan runs inside the job: asking every configurator walks the whole tree and can outlast the call timeout
		List<Path> generated = new CopyOnWriteArrayList<>();
		List<Path> notDeleted = new CopyOnWriteArrayList<>();
		Job work = Job.create("Smart import of " + directory.getAbsolutePath(), (IProgressMonitor jobMonitor) -> {
			GeneratedPoms poms = GeneratedPoms.before(directory.toPath());
			boolean imported = false;
			try {
				Map<File, List<ProjectConfigurator>> proposals = proposals(job, directory, jobMonitor);
				if (!configure) {
					proposals = onlyExistingProjects(proposals);
				}
				scanned[0] = proposals;
				if (!dryRun && !proposals.isEmpty()) {
					job.setDirectoriesToImport(proposals.keySet());
					imported = true;
					job.run(jobMonitor);
				}
			} finally {
				// projects imported as Maven projects may be bound to these files, so only then they stay
				if (configure && imported) {
					generated.addAll(poms.added());
				} else {
					notDeleted.addAll(poms.removeAdded());
				}
			}
		});

		// while the import runs auto-build stays off on purpose, so a wait that ran out restores it only when the job ends
		work.addJobChangeListener(new JobChangeAdapter() {
			@Override
			public void done(IJobChangeEvent event) {
				restoreAutoBuilding(workspace, wasAutoBuilding);
			}
		});
		boolean finished;
		try {
			work.schedule();
			finished = work.join(TimeUnit.SECONDS.toMillis(waitSeconds), monitor);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return McpToolResult.error("The import was interrupted.");
		}

		Map<File, List<ProjectConfigurator>> proposals = scanned[0];
		if (proposals == null) {
			return McpToolResult.of(new JsonObject().put("dryRun", Boolean.valueOf(dryRun))
					.put("stillRunning", Boolean.TRUE)
					.put("waitNote",
							"Still working out what is there after %d seconds, so nothing can be reported yet; nothing was cancelled. Asking every configurator walks the whole tree, which is the slow part on a large repository."
									.formatted(Integer.valueOf(waitSeconds)))
					.toString());
		}
		if (proposals.isEmpty()) {
			return McpToolResult.error(
					"No project was recognised below '%s'. Nothing there has a .project file; pass configure true if it holds a Maven or Gradle module that has never been imported."
							.formatted(location)
							+ (notDeleted.isEmpty() ? ""
									: " Tycho wrote these files during the scan, and they could not be deleted: " + notDeleted));
		}

		JsonObject answer = describe(proposals, maxResults, dryRun, dryRun ? null : job);
		answer.put("stillRunning", Boolean.valueOf(!finished));
		putFiles(answer, "generatedFiles", generated, maxResults,
				"Tycho's pomless extension wrote these into the source tree when m2e read it; they stay because the imported projects may use them.");
		putFiles(answer, "notDeleted", notDeleted, maxResults,
				"Tycho's pomless extension wrote these into the source tree when m2e read it, and they could not be deleted.");
		answer.put("note", dryRun
				? "Nothing was imported. Pass dryRun false to carry it out."
				: "The projects stay where they are on disk; the workspace only gained entries pointing at them.");
		if (!finished) {
			answer.put("waitNote",
					"The import did not finish within %d seconds and is still running; nothing was cancelled. eclipse_list_projects is what shows it finishing, and 'imported' here counts only what had landed when the wait ran out."
							.formatted(Integer.valueOf(waitSeconds)) + (configure && !dryRun
									? " pom.tycho files that Tycho leaves in the source tree are not listed either."
									: ""));
		}
		return McpToolResult.of(answer.toString());
	}

	private static void putFiles(JsonObject answer, String key, List<Path> files, int maxResults, String note) {
		if (files.isEmpty()) {
			return;
		}
		answer.put(key, JsonArray.of(files.stream().limit(maxResults).map(Path::toString).toList()))
				.put(key + "Total", Integer.valueOf(files.size())).put(key + "Note", note);
	}

	@SuppressWarnings("unchecked")
	private static Map<File, List<ProjectConfigurator>>[] newProposalHolder() {
		return new Map[1];
	}

	/**
	 * What the job finds below {@code directory}, also when that directory is itself below one starting with a dot,
	 * such as a worktree in {@code .claude/worktrees}, where the job drops every proposal.
	 */
	public static Map<File, List<ProjectConfigurator>> proposals(SmartImportJob job, File directory,
			IProgressMonitor monitor) {
		Path given = directory.getAbsoluteFile().toPath();
		Path root = FileLocations.realPath(given);
		// a configurator may answer paths with links resolved, so either one counts
		if (!hasDotFolder(given) && !hasDotFolder(root)) {
			return job.getImportProposals(monitor);
		}
		try {
			Method setter = SmartImportJob.class.getDeclaredMethod("setSkipDotFolders", boolean.class);
			setter.setAccessible(true);
			setter.invoke(job, Boolean.FALSE);
		} catch (ReflectiveOperationException | RuntimeException e) {
			ILog.get().warn("Smart import cannot be told to look into folders starting with a dot, so it can miss projects below '%s'"
					.formatted(directory), e);
			return job.getImportProposals(monitor);
		}
		Map<File, List<ProjectConfigurator>> kept = new LinkedHashMap<>(job.getImportProposals(monitor));
		kept.keySet().removeIf(found -> {
			Path path = found.getAbsoluteFile().toPath();
			return dotFolderBelow(given, path) || dotFolderBelow(root, FileLocations.realPath(path));
		});
		return kept;
	}

	private static boolean dotFolderBelow(Path root, Path path) {
		return path.startsWith(root) && hasDotFolder(root.relativize(path));
	}

	private static boolean hasDotFolder(Path path) {
		for (Path name : path) {
			if (name.toString().startsWith(".")) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Keeps only directories that are already Eclipse projects.
	 * <p>
	 * SmartImportJob creates a project for every directory it is given whatever
	 * configureProjects says, and IProject.create writes a .project file, so
	 * without this a call with configure false would write one into every
	 * directory that merely holds a pom.xml. On the platform aggregator that is
	 * the repository root and dozens more. The promise that configure false
	 * writes nothing is only true because of this filter.
	 */
	private static Map<File, List<ProjectConfigurator>> onlyExistingProjects(
			Map<File, List<ProjectConfigurator>> proposals) {
		Map<File, List<ProjectConfigurator>> kept = new LinkedHashMap<>();
		for (Map.Entry<File, List<ProjectConfigurator>> entry : proposals.entrySet()) {
			if (new File(entry.getKey(), IProjectDescription.DESCRIPTION_FILE_NAME).isFile()) {
				kept.put(entry.getKey(), entry.getValue());
			}
		}
		return kept;
	}

	/**
	 * Puts auto-build back the way it was found.
	 * <p>
	 * Before eclipse.platform.ui#4256 a failed SmartImportJob silently leaves the
	 * workspace with auto-build off. Setting it to what it already is
	 * costs nothing, so this does not try to work out whether that happened.
	 */
	private static void restoreAutoBuilding(IWorkspace workspace, boolean wasAutoBuilding) {
		if (workspace.isAutoBuilding() == wasAutoBuilding) {
			return;
		}
		try {
			IWorkspaceDescription description = workspace.getDescription();
			description.setAutoBuilding(wasAutoBuilding);
			workspace.setDescription(description);
		} catch (CoreException e) {
			// the import itself succeeded or failed on its own terms; losing the
			// restore must not turn either of those into a failed call
		}
	}

	/** The name a directory is imported under: the imported project's, else the one in its .project, else null. */
	public static String nameOf(File directory, IProject imported) {
		return imported != null ? imported.getName() : descriptionName(directory);
	}

	/** The project among {@code projects} whose location is {@code directory}, or null. */
	public static IProject projectAt(Collection<IProject> projects, File directory) {
		Path wanted = FileLocations.realPath(directory.toPath());
		for (IProject project : projects) {
			IPath location = project.getLocation();
			if (location != null && FileLocations.realPath(location.toFile().toPath()).equals(wanted)) {
				return project;
			}
		}
		return null;
	}

	/** Where the workspace project is that already has the name in the directory's .project, or null when it is free. */
	public static IPath nameTakenBy(File directory) {
		String name = descriptionName(directory);
		if (name == null) {
			return null;
		}
		IProject existing = ResourcesPlugin.getWorkspace().getRoot().getProject(name);
		if (!existing.exists() || projectAt(List.of(existing), directory) != null) {
			return null;
		}
		// a project on another file system has no local location
		return existing.getLocation() != null ? existing.getLocation() : existing.getFullPath();
	}

	/** The directories that cannot be imported because their name is taken, each with the location that has it. */
	public static Map<File, String> namesTaken(Collection<File> directories) {
		// the order smart import creates them in, in which the first of two equal names wins
		List<File> ordered = new ArrayList<>(directories);
		ordered.sort(Comparator.comparingInt((File each) -> each.getAbsolutePath().length()).thenComparing(each -> each));
		Map<String, File> first = new HashMap<>();
		Map<File, String> taken = new HashMap<>();
		for (File directory : ordered) {
			IPath existing = nameTakenBy(directory);
			if (existing != null) {
				taken.put(directory, existing.toOSString());
				continue;
			}
			String name = descriptionName(directory);
			if (name == null) {
				// smart import names it after the folder and evades a name already taken
				if (!exists(directory.getName())) {
					first.putIfAbsent(directory.getName(), directory);
				}
				continue;
			}
			if (exists(name)) {
				// already imported from here
				continue;
			}
			File other = first.putIfAbsent(name, directory);
			if (other != null) {
				taken.put(directory, other.getAbsolutePath());
			}
		}
		return taken;
	}

	private static boolean exists(String projectName) {
		return ResourcesPlugin.getWorkspace().getRoot().getProject(projectName).exists();
	}

	/** The natures the directory's .project names that no installed plug-in provides. */
	public static List<String> missingNatures(File directory) {
		IProjectDescription description = description(directory);
		if (description == null) {
			return List.of();
		}
		IWorkspace workspace = ResourcesPlugin.getWorkspace();
		return Stream.of(description.getNatureIds()).filter(nature -> workspace.getNatureDescriptor(nature) == null)
				.toList();
	}

	/** What missing natures mean for the projects, with the feature to install where it is known. */
	public static String missingNaturesNote(Set<String> natures) {
		StringBuilder note = new StringBuilder(
				"No installed plug-in provides these natures, so their builders and classpath containers do not work and the projects can show errors that are not in the code.");
		if (natures.contains("org.eclipse.buildship.core.gradleprojectnature")) {
			note.append(" Gradle projects need org.eclipse.buildship.feature.group.");
		}
		if (natures.contains("org.eclipse.m2e.core.maven2Nature")) {
			note.append(" Maven projects need org.eclipse.m2e.feature.feature.group.");
		}
		return note.toString();
	}

	/** The name in the directory's .project, or null when it has none yet. */
	private static String descriptionName(File directory) {
		IProjectDescription description = description(directory);
		return description == null ? null : description.getName();
	}

	private static IProjectDescription description(File directory) {
		File file = new File(directory, IProjectDescription.DESCRIPTION_FILE_NAME);
		if (!file.isFile()) {
			return null;
		}
		try {
			return ResourcesPlugin.getWorkspace().loadProjectDescription(IPath.fromFile(file));
		} catch (CoreException e) {
			return null;
		}
	}

	private static JsonObject describe(Map<File, List<ProjectConfigurator>> proposals, int maxResults, boolean dryRun,
			SmartImportJob job) {
		Set<IProject> configured = job == null ? Set.of() : Set.copyOf(copy(job.getConfiguredProjects()).keySet());
		Set<String> importedNames = new TreeSet<>();
		Map<Path, IProject> importedAt = new HashMap<>();
		for (IProject project : configured) {
			importedNames.add(project.getName());
			if (project.getLocation() != null) {
				importedAt.put(FileLocations.realPath(project.getLocation().toFile().toPath()), project);
			}
		}

		JsonArray projects = new JsonArray();
		Map<File, List<String>> missingByDirectory = new HashMap<>();
		proposals.keySet().forEach(found -> missingByDirectory.put(found, missingNatures(found)));
		Map<File, String> taken = namesTaken(proposals.keySet());
		Set<String> allMissing = new TreeSet<>();
		missingByDirectory.values().forEach(allMissing::addAll);
		List<File> directories = new ArrayList<>(proposals.keySet());
		directories.sort((left, right) -> left.getAbsolutePath().compareTo(right.getAbsolutePath()));
		for (File candidate : directories) {
			if (projects.size() >= maxResults) {
				break;
			}
			IProject imported = importedAt.get(FileLocations.realPath(candidate.toPath()));
			JsonObject entry = new JsonObject().put("name", nameOf(candidate, imported))
					.put("location", candidate.getAbsolutePath())
					.put("imported", Boolean.valueOf(imported != null))
					.put("configurators", names(proposals.get(candidate)));
			List<String> missing = missingByDirectory.get(candidate);
			if (!missing.isEmpty()) {
				entry.put("missingNatures", JsonArray.of(missing));
			}
			if (taken.containsKey(candidate)) {
				entry.put("nameTakenBy", taken.get(candidate));
			}
			projects.add(entry);
		}

		JsonObject answer = new JsonObject().put("dryRun", Boolean.valueOf(dryRun))
				.put("found", Integer.valueOf(proposals.size()))
				.put("total", Integer.valueOf(proposals.size()))
				.put("imported", Integer.valueOf(importedNames.size()))
				.put("listed", Integer.valueOf(projects.size()))
				.put("truncated", Boolean.valueOf(projects.size() < proposals.size()))
				.put("projects", projects);
		if (!allMissing.isEmpty()) {
			answer.put("missingNaturesNote", missingNaturesNote(allMissing));
		}
		if (!taken.isEmpty()) {
			answer.put("nameTakenNote",
					"Projects with nameTakenBy cannot be imported, because the project at that location, in the workspace or in this import, has the same name. Rename one of them in its .project, or remove the other from the workspace.");
		}
		if (job != null) {
			answer.put("errors", errors(job));
		}
		return answer;
	}

	private static JsonArray names(List<ProjectConfigurator> configurators) {
		JsonArray names = new JsonArray();
		if (configurators != null) {
			configurators.forEach(configurator -> names.add(configurator.getClass().getSimpleName()));
		}
		return names;
	}

	/** The messages of an exception and its causes, since smart import puts the reason into the cause. */
	public static String reason(Throwable error) {
		List<String> messages = new ArrayList<>();
		for (Throwable each = error; each != null; each = each.getCause()) {
			messages.add(each.getMessage() != null ? each.getMessage() : each.getClass().getSimpleName());
		}
		return String.join("\n", messages);
	}

	/** A copy, since a job that outlasted the wait still writes to its synchronized maps. */
	private static <K, V> Map<K, V> copy(Map<K, V> map) {
		synchronized (map) {
			return new HashMap<>(map);
		}
	}

	private static JsonArray errors(SmartImportJob job) {
		JsonArray errors = new JsonArray();
		for (Map.Entry<IPath, Exception> entry : copy(job.getErrors()).entrySet()) {
			errors.add(new JsonObject().put("path", entry.getKey().toOSString())
					.put("error", reason(entry.getValue())));
		}
		return errors;
	}
}
