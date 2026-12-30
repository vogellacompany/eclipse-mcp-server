package com.vogella.eclipse.mcp.pde.internal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.launching.JavaRuntime;
import org.eclipse.jdt.launching.environments.IExecutionEnvironment;
import org.eclipse.pde.core.project.IBundleProjectDescription;
import org.eclipse.pde.core.project.IBundleProjectService;

import com.vogella.eclipse.mcp.core.Globs;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.WorkspaceSync;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Sets the execution environment of plug-in projects, together with the JDT
 * compiler settings that have to agree with it.
 */
public final class SetBreeTool implements IMcpTool {

	private static final String PLUGIN_NATURE = "org.eclipse.pde.PluginNature";

	/** The compiler options compared to decide whether a project is up to date. */
	private static final List<String> COMPLIANCE_KEYS = List.of(JavaCore.COMPILER_COMPLIANCE,
			JavaCore.COMPILER_SOURCE, JavaCore.COMPILER_CODEGEN_TARGET_PLATFORM);

	@Override
	public String getName() {
		return "eclipse_set_bree";
	}

	@Override
	public String getDescription() {
		return "Sets the Bundle-RequiredExecutionEnvironment of plug-in projects with matching JRE container and compiler settings. MODIFIES THE WORKSPACE (MANIFEST.MF, .classpath, compiler options); DRY RUN unless dryRun is false.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "bree":             {"type":"string","description":"e.g. JavaSE-21."},
				    "projects":         {"type":"array","items":{"type":"string"},"description":"Plug-in project names."},
				    "namePattern":      {"type":"string","description":"Glob over project names."},
				    "currentBree":      {"type":"string","description":"Only projects currently declaring this."},
				    "updateCompliance": {"type":"boolean","default":true,"description":"Also set the compiler options."},
				    "dryRun":           {"type":"boolean","default":true},
				    "maxResults":       {"type":"integer","default":200,"minimum":1,"maximum":2000}
				  },
				  "required": ["bree"],
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String bree = args.getString("bree");
		if (bree == null) {
			return ToolErrors.missingArgument("bree");
		}
		IExecutionEnvironment environment = JavaRuntime.getExecutionEnvironmentsManager().getEnvironment(bree);
		if (environment == null) {
			return McpToolResult.error("Unknown execution environment '%s'. Known ones are %s.".formatted(bree,
					String.join(", ", knownEnvironments())));
		}
		Pattern namePattern = Globs.compile(args.getString("namePattern"));
		Set<String> named = names(arguments);
		if (named.isEmpty() && namePattern == null) {
			return McpToolResult
					.error("Select projects with 'projects' or 'namePattern'; refusing to act on every plug-in.");
		}
		String currentBree = args.getString("currentBree");
		boolean updateCompliance = args.getBoolean("updateCompliance", true);
		boolean dryRun = args.getBoolean("dryRun", true);
		int maxResults = args.getInt("maxResults", 200, 1, 2000);

		return PdeServices.with(IBundleProjectService.class, "bundle project service",
				service -> run(service, environment, named, namePattern, currentBree, updateCompliance, dryRun,
						maxResults, monitor));
	}

	private McpToolResult run(IBundleProjectService service, IExecutionEnvironment environment, Set<String> named,
			Pattern namePattern, String currentBree, boolean updateCompliance, boolean dryRun, int maxResults,
			IProgressMonitor monitor) throws McpToolException {
		JsonArray reported = new JsonArray();
		int changed = 0;
		int skipped = 0;
		int considered = 0;

		// checked before anything is written, so a typo cannot fail the call after other projects changed
		for (String name : named) {
			if (!ResourcesPlugin.getWorkspace().getRoot().getProject(name).exists()) {
				return McpToolResult.error("No project named '%s' in this workspace.".formatted(name));
			}
		}
		for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
			if (monitor.isCanceled()) {
				return McpToolResult.error("The request was cancelled.");
			}
			if (!named.isEmpty() && !named.contains(project.getName())) {
				continue;
			}
			if (namePattern != null && !namePattern.matcher(project.getName()).matches()) {
				continue;
			}
			Outcome outcome;
			try {
				outcome = act(service, project, environment, currentBree, updateCompliance, dryRun, monitor);
			} catch (McpToolException e) {
				outcome = skip(new JsonObject().put("name", project.getName()), e.getMessage());
			}
			if (outcome == null) {
				continue;
			}
			considered++;
			if (outcome.changed()) {
				changed++;
			} else {
				skipped++;
			}
			if (reported.size() < maxResults) {
				reported.add(outcome.json());
			}
		}
		JsonObject result = new JsonObject().put("bree", environment.getId())
				.put("dryRun", dryRun)
				.put("total", considered)
				.put("changed", changed)
				.put("skipped", skipped)
				.put("truncated", considered > reported.size())
				.put("projects", reported);
		return McpToolResult.of(result.toString());
	}

	/** What happened to one project, and the JSON reported for it. */
	private record Outcome(JsonObject json, boolean changed) {
	}

	private static Outcome done(JsonObject entry) {
		return new Outcome(entry.put("changed", Boolean.TRUE).put("skippedBecause", null), true);
	}

	private static Outcome skip(JsonObject entry, String because) {
		return new Outcome(entry.put("changed", Boolean.FALSE).put("skippedBecause", because), false);
	}

	/** Returns {@code null} when the project is not a plug-in at all, or was filtered out. */
	private Outcome act(IBundleProjectService service, IProject project, IExecutionEnvironment environment,
			String currentBree, boolean updateCompliance, boolean dryRun, IProgressMonitor monitor)
			throws McpToolException {
		try {
			if (!project.isAccessible() || !project.hasNature(PLUGIN_NATURE)) {
				return null;
			}
		} catch (CoreException e) {
			return null;
		}
		IBundleProjectDescription description;
		try {
			WorkspaceSync.refresh(project.getFile("META-INF/MANIFEST.MF"), monitor);
			description = service.getDescription(project);
		} catch (CoreException e) {
			throw new McpToolException("Could not read the bundle description of " + project.getName(), e);
		}
		String[] previous = description.getExecutionEnvironments();
		String previousBree = previous == null || previous.length == 0 ? null : previous[0];
		if (currentBree != null && !currentBree.equals(previousBree)) {
			return null;
		}

		IJavaProject javaProject = JavaCore.create(project);
		String previousContainer = jreContainer(javaProject);
		JsonObject entry = new JsonObject().put("name", project.getName())
				.put("previousBree", previousBree)
				.put("bree", environment.getId())
				.put("previousJreContainer", previousContainer);

		Map<String, String> complianceBefore = optionsOf(javaProject);
		Map<String, String> complianceAfter = environment.getComplianceOptions();
		String wantedContainer = JavaRuntime.newJREContainerPath(environment).toString();
		boolean breeDiffers = !environment.getId().equals(previousBree);
		boolean containerDiffers = javaProject.exists() && !wantedContainer.equals(previousContainer);
		boolean complianceDiffers = updateCompliance && complianceAfter != null
				&& !agrees(complianceBefore, complianceAfter);

		if (!breeDiffers && !containerDiffers && !complianceDiffers) {
			return skip(entry, "It already declares %s, its JRE container follows it and its compiler settings agree."
					.formatted(environment.getId()));
		}
		entry.put("compliance", complianceReport(complianceBefore, complianceAfter, updateCompliance));

		if (dryRun) {
			return done(entry.put("jreContainer", javaProject.exists() ? wantedContainer : null));
		}
		try {
			if (breeDiffers) {
				description.setExecutionEnvironments(new String[] { environment.getId() });
				description.apply(monitor);
				// PDE logs a failed save, such as on a read-only file, and returns normally
				String[] written = service.getDescription(project).getExecutionEnvironments();
				if (written == null || written.length == 0 || !environment.getId().equals(written[0])) {
					return skip(entry, "Eclipse did not write the manifest. The file may be read only; the Error Log says why.");
				}
			}
			// apply() writes the manifest header but leaves .classpath alone
			if (containerDiffers) {
				setJreContainer(javaProject, environment, monitor);
			}
			if (updateCompliance && complianceAfter != null) {
				Map<String, String> options = javaProject.getOptions(false);
				options.putAll(complianceAfter);
				javaProject.setOptions(options);
			}
		} catch (CoreException e) {
			return skip(entry, "Eclipse refused: " + e.getMessage());
		}
		return done(entry.put("jreContainer", jreContainer(javaProject)));
	}

	/**
	 * Points the JRE container at {@code environment}, appending one when there is
	 * none, and leaves every other entry as it is.
	 */
	private static void setJreContainer(IJavaProject javaProject, IExecutionEnvironment environment,
			IProgressMonitor monitor) throws CoreException {
		if (javaProject == null || !javaProject.exists()) {
			return;
		}
		IPath wanted = JavaRuntime.newJREContainerPath(environment);
		List<IClasspathEntry> entries = new ArrayList<>(List.of(javaProject.getRawClasspath()));
		boolean found = false;
		for (int i = 0; i < entries.size(); i++) {
			IClasspathEntry entry = entries.get(i);
			if (entry.getEntryKind() == IClasspathEntry.CPE_CONTAINER
					&& JavaRuntime.JRE_CONTAINER.equals(entry.getPath().segment(0))) {
				found = true;
				entries.set(i, JavaCore.newContainerEntry(wanted, entry.getAccessRules(), entry.getExtraAttributes(),
						entry.isExported()));
			}
		}
		if (!found) {
			entries.add(JavaCore.newContainerEntry(wanted));
		}
		javaProject.setRawClasspath(entries.toArray(IClasspathEntry[]::new), monitor);
	}

	/** The JRE container entry, which is the part of {@code .classpath} the BREE drives. */
	private static String jreContainer(IJavaProject javaProject) {
		if (javaProject == null || !javaProject.exists()) {
			return null;
		}
		try {
			for (IClasspathEntry classpathEntry : javaProject.getRawClasspath()) {
				IPath path = classpathEntry.getPath();
				if (classpathEntry.getEntryKind() == IClasspathEntry.CPE_CONTAINER
						&& JavaRuntime.JRE_CONTAINER.equals(path.segment(0))) {
					return path.toString();
				}
			}
		} catch (CoreException e) {
			return null;
		}
		return null;
	}

	private static Map<String, String> optionsOf(IJavaProject javaProject) {
		Map<String, String> options = new LinkedHashMap<>();
		if (javaProject == null || !javaProject.exists()) {
			return options;
		}
		for (String key : COMPLIANCE_KEYS) {
			options.put(key, javaProject.getOption(key, true));
		}
		return options;
	}

	private static boolean agrees(Map<String, String> before, Map<String, String> after) {
		for (String key : COMPLIANCE_KEYS) {
			String wanted = after.get(key);
			if (wanted != null && !wanted.equals(before.get(key))) {
				return false;
			}
		}
		return true;
	}

	private static JsonObject complianceReport(Map<String, String> before, Map<String, String> after,
			boolean updateCompliance) {
		JsonObject report = new JsonObject();
		for (String key : COMPLIANCE_KEYS) {
			String from = before.get(key);
			String to = after == null ? null : after.get(key);
			report.put(shortName(key), new JsonObject().put("from", from)
					.put("to", updateCompliance && to != null ? to : from));
		}
		return report;
	}

	/** The option keys are long and all share a prefix, which reads badly in a result. */
	private static String shortName(String option) {
		return switch (option) {
		case JavaCore.COMPILER_COMPLIANCE -> "compliance";
		case JavaCore.COMPILER_SOURCE -> "source";
		default -> "target";
		};
	}

	private static List<String> knownEnvironments() {
		List<String> ids = new ArrayList<>();
		for (IExecutionEnvironment environment : JavaRuntime.getExecutionEnvironmentsManager()
				.getExecutionEnvironments()) {
			ids.add(environment.getId());
		}
		ids.sort(null);
		return ids;
	}

	private static Set<String> names(Map<String, Object> arguments) {
		Set<String> names = new LinkedHashSet<>();
		if (arguments != null && arguments.get("projects") instanceof List<?> list) {
			for (Object entry : list) {
				String name = String.valueOf(entry).trim();
				if (!name.isEmpty()) {
					names.add(name);
				}
			}
		}
		return names;
	}
}
