package com.vogella.eclipse.mcp.basic.internal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.eclipse.core.resources.IMarker;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IConfigurationElement;
import org.eclipse.core.runtime.IExtension;
import org.eclipse.core.runtime.IExtensionRegistry;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.OperationCanceledException;
import org.eclipse.core.runtime.Platform;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.WorkspaceSync;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reports the problem markers the incremental builder produced.
 */
public final class GetProblemsTool implements IMcpTool {

	private static final int DEFAULT_MAX_RESULTS = 200;

	/** The end of JDT's access restriction messages, with the classpath entry they name. */
	private static final Pattern RESTRICTION = Pattern
			.compile("\\(restriction on (classpath entry|required project|required library) '([^']*)'\\)$");

	private static final Pattern MEMBER = Pattern.compile("'([^']*)'");

	/** Locations listed per group. */
	private static final int SAMPLES = 3;

	private static final Set<String> SEVERITIES = Set.of("error", "warning", "info", "all");

	private record Problem(String path, String project, int line, int severity, String message, String type) {
	}

	@Override
	public String getName() {
		return "eclipse_get_problems";
	}

	@Override
	public String getDescription() {
		return "Returns workspace compile errors and warnings; no project listing or build needed first. Refreshes and waits for a running build but never starts one; upToDate says whether markers are current. With a marker, reports only new and gone problems; buildsSinceMarker 0 means the change was not built yet.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "severity":   {"type":"string","enum":["error","warning","info","all"],"description":"Exact severity. Default error, or all with a marker."},
				    "project":    {"type":"string"},
				    "pathPrefix": {"type":"string","description":"Workspace path prefix."},
				    "maxResults": {"type":"integer","default":200,"minimum":1,"maximum":2000},
				    "groupBy":    {"type":"string","enum":["message"],"description":"Answer 'groups' instead of 'problems': one per project, severity, type and message, with count and up to 3 locations. maxResults limits the groups; total still counts problems, groupTotal the groups."},
				    "marker":     {"type":"string","description":"From eclipse_mark_problems."},
				    "messageFilter": {"type":"string","description":"Message substring, case insensitive."},
				    "types":        {"type":"array","items":{"type":"string"},"description":"Only these marker types, subtypes included."},
				    "excludeTypes": {"type":"array","items":{"type":"string"},"description":"Marker types to drop."},
				    "refresh":    {"type":"boolean","default":true,"description":"Read outside changes first; slow in large workspaces without project."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String problemMarker = args.getString("marker");
		String severity = args.getString("severity", problemMarker == null ? "error" : "all");
		if (!SEVERITIES.contains(severity)) {
			return McpToolResult.error("Unknown severity '%s', expected one of error, warning, info, all."
					.formatted(severity));
		}
		String projectName = args.getString("project");
		String pathPrefix = args.getString("pathPrefix");
		String groupBy = args.getString("groupBy");
		if (groupBy != null && !"message".equals(groupBy)) {
			return McpToolResult.error("Unknown groupBy '%s', expected message.".formatted(groupBy));
		}
		int maxResults = args.getInt("maxResults", DEFAULT_MAX_RESULTS, 1, 2000);
		boolean refresh = args.getBoolean("refresh", true);
		String messageFilter = args.getString("messageFilter");
		ProblemBaselines.Baseline baseline = null;
		if (problemMarker != null) {
			baseline = ProblemBaselines.of(problemMarker);
			if (baseline == null) {
				return McpToolResult.error(
						"'%s' is not a problem marker this server still holds. Take one with eclipse_mark_problems; only the last few are kept. Known: %s"
								.formatted(problemMarker, ProblemBaselines.ids()));
			}
		}

		IProject project = null;
		if (projectName != null) {
			project = ResourcesPlugin.getWorkspace().getRoot().getProject(projectName);
			if (!project.isAccessible()) {
				return ToolErrors.noOpenProject(projectName);
			}
		}
		IResource scope = project == null ? ResourcesPlugin.getWorkspace().getRoot() : project;
		String notRefreshed = null;
		if (refresh) {
			try {
				notRefreshed = WorkspaceSync.refreshWithinBudget(scope, monitor);
			} catch (CoreException e) {
				throw new McpToolException("Could not refresh the workspace", e);
			} catch (OperationCanceledException e) {
				notRefreshed = "Not refreshed: the call was cancelled.";
			}
		}
		// waits for a build already running, and never starts one. Asking for markers
		// used to trigger an incremental build that JDT turned into a batch compile of
		// every open project, so a read took thirty seconds; starting a build is
		// eclipse_build's job, where the caller asked for it. It comes before the read,
		// or the markers would predate the build the answer claims to have waited for
		boolean waited = BuildCounter.waitForBuilds(WorkspaceSync.untilBudget(monitor));
		// read before the markers, so a build finishing during the read is not counted
		long buildsNow = BuildCounter.finished();
		boolean upToDate = refresh && notRefreshed == null && waited && WorkspaceSync.isAutoBuilding();

		IMarker[] markers;
		try {
			markers = scope.findMarkers(IMarker.PROBLEM, true, IResource.DEPTH_INFINITE);
		} catch (CoreException e) {
			throw new McpToolException("Could not read the problem markers of the workspace", e);
		}

		List<String> types = stringList(arguments, "types");
		List<String> excludeTypes = stringList(arguments, "excludeTypes");
		String lowerFilter = messageFilter == null ? null : messageFilter.toLowerCase(Locale.ROOT);
		List<Problem> problems = new ArrayList<>();
		for (IMarker marker : markers) {
			if (monitor.isCanceled()) {
				return McpToolResult.error("The request was cancelled.");
			}
			if (!typeWanted(marker, types, excludeTypes)) {
				continue;
			}
			Problem problem = toProblem(marker, severity, projectName, pathPrefix);
			if (problem != null && (lowerFilter == null || saysAnyOf(problem.message(), lowerFilter))) {
				problems.add(problem);
			}
		}
		JsonArray resolved = new JsonArray();
		int resolvedTotal = 0;
		int moved = 0;
		if (baseline != null) {
			Set<String> now = new LinkedHashSet<>();
			problems.forEach(problem -> now.add(key(problem)));
			Set<String> was = baseline.problems();
			problems.removeIf(problem -> was.contains(key(problem)));
			// an edit above a problem only moves its line, which makes it neither new nor resolved
			Map<String, Integer> appeared = new HashMap<>();
			problems.forEach(problem -> appeared.merge(withoutLine(key(problem)), Integer.valueOf(1), Integer::sum));
			Map<String, Integer> kept = new HashMap<>();
			for (String gone : was) {
				// the diff has to be taken over the scope the caller asked about, not
				// over the whole workspace the marker recorded
				if (!inScope(gone, projectName, pathPrefix, severity, messageFilter, types, excludeTypes)
						|| now.contains(gone)) {
					continue;
				}
				String what = withoutLine(gone);
				if (kept.getOrDefault(what, Integer.valueOf(0)) < appeared.getOrDefault(what, Integer.valueOf(0))) {
					kept.merge(what, Integer.valueOf(1), Integer::sum);
					moved++;
					continue;
				}
				resolvedTotal++;
				if (resolved.size() < maxResults) {
					resolved.add(shorten(gone));
				}
			}
			problems.removeIf(problem -> {
				String what = withoutLine(key(problem));
				int left = kept.getOrDefault(what, Integer.valueOf(0));
				kept.put(what, left - 1);
				return left > 0;
			});
		}
		problems.sort(Comparator.comparingInt(Problem::severity).reversed().thenComparing(Problem::path)
				.thenComparingInt(Problem::line));

		List<List<Problem>> groups = groupBy == null ? List.of() : groups(problems);
		JsonArray reported = new JsonArray();
		for (List<Problem> group : groups.subList(0, Math.min(maxResults, groups.size()))) {
			reported.add(describe(group));
		}
		for (Problem problem : groupBy != null ? List.<Problem>of()
				: problems.subList(0, Math.min(maxResults, problems.size()))) {
			reported.add(new JsonObject().put("path", problem.path())
					.put("project", problem.project())
					.put("line", problem.line() < 0 ? null : Integer.valueOf(problem.line()))
					.put("severity", severityName(problem.severity()))
					.put("message", shorten(problem.message()))
					.put("type", problem.type()));
		}
		// which builders contribute, so that a set flickering across rebuilds can be
		// narrowed without a second call to find out what to exclude
		Map<String, Integer> perType = new TreeMap<>();
		problems.forEach(problem -> perType.merge(problem.type(), Integer.valueOf(1),
				(left, right) -> Integer.valueOf(left.intValue() + right.intValue())));
		JsonObject byType = new JsonObject();
		perType.forEach(byType::put);
		JsonObject result = new JsonObject().put("total", problems.size())
				.put("byType", byType)
				.put("truncated", (groupBy == null ? problems.size() : groups.size()) > reported.size())
				.put("refreshed", Boolean.valueOf(refresh && notRefreshed == null))
				.put("waitedForBuild", Boolean.valueOf(waited))
				.put("upToDate", upToDate)
				.put("autoBuild", WorkspaceSync.isAutoBuilding())
				.put(groupBy == null ? "problems" : "groups", reported);
		if (groupBy != null) {
			result.put("groupTotal", Integer.valueOf(groups.size()));
		}
		List<String> staleness = new ArrayList<>();
		if (!WorkspaceSync.isAutoBuilding()) {
			staleness.add(
					"Auto-build is off and this tool never starts a build, so these markers are from the last build and may predate recent edits. Run eclipse_build first when that matters.");
		}
		if (notRefreshed != null) {
			staleness.add(notRefreshed);
		}
		if (!waited && !monitor.isCanceled()) {
			staleness.add("A build was still pending when the call's time ran out, so the markers may predate it.");
		}
		if (baseline != null) {
			result.put("marker", problemMarker)
					.put("sinceMarker", Boolean.TRUE)
					.put("severity", severity);
			if (buildsNow != BuildCounter.UNKNOWN && baseline.builds() != BuildCounter.UNKNOWN) {
				long builds = buildsNow - baseline.builds();
				result.put("buildsSinceMarker", Long.valueOf(builds));
				if (builds == 0) {
					staleness.add(
							"Nothing was built anywhere in the workspace since the marker was taken, so this compares the marker with itself and cannot show what the change broke. Run eclipse_build after the change, then ask again.");
				}
			}
			result.put("resolvedCount", Integer.valueOf(resolvedTotal))
					.put("resolvedTruncated", Boolean.valueOf(resolvedTotal > resolved.size()))
					.put("resolved", resolved)
					.put("movedCount", Integer.valueOf(moved))
					.put("note",
							(groupBy == null ? "'problems'" : "'groups'") + " are the ones that appeared since the marker and 'resolved' the ones that went away. Everything unchanged is omitted, which is the point.");
		}
		if (!staleness.isEmpty()) {
			result.put("staleness", String.join(" ", staleness));
		}
		return McpToolResult.of(result.toString());
	}

	/** The problems that differ only in their location, the most severe and then the largest groups first. */
	private static List<List<Problem>> groups(List<Problem> problems) {
		record Kind(String project, int severity, String type, String message) {
		}
		Map<Kind, List<Problem>> groups = new LinkedHashMap<>();
		for (Problem problem : problems) {
			groups.computeIfAbsent(
					new Kind(problem.project(), problem.severity(), problem.type(), groupMessage(problem.message())),
					kind -> new ArrayList<>()).add(problem);
		}
		List<List<Problem>> sorted = new ArrayList<>(groups.values());
		sorted.sort(Comparator.comparingInt((List<Problem> group) -> group.get(0).severity())
				.thenComparingInt(List::size).reversed());
		return sorted;
	}

	/** An access restriction names its library by an absolute path, of which the file name says enough. */
	private static String shorten(String message) {
		Matcher restriction = RESTRICTION.matcher(message);
		if (!restriction.find()) {
			return message;
		}
		String entry = restriction.group(2);
		String name = entry.substring(Math.max(entry.lastIndexOf('/'), entry.lastIndexOf('\\')) + 1);
		return message.substring(0, restriction.start(2)) + name + message.substring(restriction.end(2));
	}

	/** The message without the member of an access restriction, which is what differs within a group. */
	private static String groupMessage(String message) {
		return RESTRICTION.matcher(message).find() ? MEMBER.matcher(shorten(message)).replaceFirst("'...'") : message;
	}

	/** Whether the filter matches the marker's message or one of the forms an answer shows it in. */
	private static boolean saysAnyOf(String message, String lowerFilter) {
		return Stream.of(message, shorten(message), groupMessage(message))
				.anyMatch(form -> form.toLowerCase(Locale.ROOT).contains(lowerFilter));
	}

	/** The location, and for an access restriction the member, which the group's message leaves out. */
	private static String sample(Problem problem) {
		String location = problem.line() < 0 ? problem.path() : problem.path() + ":" + problem.line();
		Matcher member = MEMBER.matcher(problem.message());
		return RESTRICTION.matcher(problem.message()).find() && member.find() ? location + " " + member.group(1)
				: location;
	}

	private static JsonObject describe(List<Problem> group) {
		Problem first = group.get(0);
		return new JsonObject().put("project", first.project())
				.put("severity", severityName(first.severity()))
				.put("message", groupMessage(first.message()))
				.put("type", first.type())
				.put("count", Integer.valueOf(group.size()))
				.put("samples", JsonArray.of(group.stream().limit(SAMPLES)
						.map(GetProblemsTool::sample).toList()));
	}

	/**
	 * Identity of a problem across two builds: where it is and what it says.
	 * <p>
	 * The five fields are parsed back out when a baseline is narrowed to a query's
	 * scope, so the order matters: a workspace path and a marker type never contain
	 * a colon and the message may, which is why the message is last and the split is
	 * bounded.
	 */
	static String key(Problem problem) {
		return "%s:%d:%d:%s:%s".formatted(problem.path(), Integer.valueOf(problem.line()),
				Integer.valueOf(problem.severity()), problem.type(), problem.message());
	}

	private static String withoutLine(String key) {
		String[] parts = key.split(":", 5);
		return parts[0] + ":" + parts[2] + ":" + parts[3] + ":" + parts[4];
	}

	/**
	 * Whether a baseline entry is inside the scope this call is asking about.
	 * <p>
	 * A marker is taken workspace wide and a query is usually not. Diffing the two
	 * as they stand reports every problem outside the scope as resolved: one
	 * project-scoped call answered with three thousand problems it had never been
	 * asked about, all of them still present.
	 */
	private static boolean inScope(String key, String projectName, String pathPrefix, String severity,
			String messageFilter, List<String> types, List<String> excludeTypes) {
		String[] parts = key.split(":", 5);
		if (!typeWanted(parts[3], types, excludeTypes)) {
			return false;
		}
		String path = parts[0];
		if (projectName != null && !(path + "/").startsWith("/" + projectName + "/")) {
			return false;
		}
		if (pathPrefix != null && !path.startsWith(pathPrefix)) {
			return false;
		}
		Integer wanted = severityOf(severity);
		if (wanted != null && !String.valueOf(wanted).equals(parts[2])) {
			return false;
		}
		return messageFilter == null || saysAnyOf(parts[4], messageFilter.toLowerCase(Locale.ROOT));
	}

	/** The type filters applied to a type name alone, for a problem that no longer has a marker. */
	private static boolean typeWanted(String type, List<String> types, List<String> excludeTypes) {
		for (String excluded : excludeTypes) {
			if (isSubtype(type, excluded)) {
				return false;
			}
		}
		return types.isEmpty() || types.stream().anyMatch(wanted -> isSubtype(type, wanted));
	}

	/** Whether {@code type} is {@code ancestor} or declares it as a super type, transitively. */
	private static boolean isSubtype(String type, String ancestor) {
		return isSubtype(type, ancestor, new HashSet<>());
	}

	private static boolean isSubtype(String type, String ancestor, Set<String> visited) {
		if (type == null || !visited.add(type)) {
			return false;
		}
		if (type.equals(ancestor)) {
			return true;
		}
		IExtensionRegistry registry = Platform.getExtensionRegistry();
		if (registry == null) {
			return false;
		}
		IExtension extension = registry.getExtension("org.eclipse.core.resources.markers", type);
		if (extension == null) {
			return false;
		}
		for (IConfigurationElement element : extension.getConfigurationElements()) {
			if ("super".equals(element.getName()) && isSubtype(element.getAttribute("type"), ancestor, visited)) {
				return true;
			}
		}
		return false;
	}

	/** Every problem in the workspace, as keys, for a baseline. */
	static Set<String> allProblemKeys() {
		Set<String> keys = new LinkedHashSet<>();
		try {
			for (IMarker marker : ResourcesPlugin.getWorkspace().getRoot().findMarkers(IMarker.PROBLEM, true,
					IResource.DEPTH_INFINITE)) {
				Problem problem = toProblem(marker, "all", null, null);
				if (problem != null) {
					keys.add(key(problem));
				}
			}
		} catch (CoreException e) {
			// an unreadable marker set yields an empty baseline, which reports
			// everything as new rather than silently reporting nothing
		}
		return keys;
	}

	/**
	 * Whether a marker survives the type filters, subtypes included.
	 * <p>
	 * {@code IMarker.isSubtypeOf} rather than a string comparison, because the type
	 * a builder reports is usually a subtype of the one a caller knows the name of.
	 */
	private static boolean typeWanted(IMarker marker, List<String> types, List<String> excludeTypes) {
		try {
			for (String excluded : excludeTypes) {
				if (marker.isSubtypeOf(excluded)) {
					return false;
				}
			}
			if (types.isEmpty()) {
				return true;
			}
			for (String wanted : types) {
				if (marker.isSubtypeOf(wanted)) {
					return true;
				}
			}
			return false;
		} catch (CoreException e) {
			// the marker disappeared between findMarkers and this read
			return false;
		}
	}

	private static List<String> stringList(Map<String, Object> arguments, String name) {
		if (arguments == null || !(arguments.get(name) instanceof List<?> list)) {
			return List.of();
		}
		return list.stream().map(String::valueOf).map(String::strip).filter(value -> !value.isEmpty()).toList();
	}

	private static Problem toProblem(IMarker marker, String severity, String projectName, String pathPrefix) {
		IResource resource = marker.getResource();
		if (resource == null || !resource.exists()) {
			return null;
		}
		IProject project = resource.getProject();
		if (projectName != null && (project == null || !projectName.equals(project.getName()))) {
			return null;
		}
		String path = resource.getFullPath().toString();
		if (pathPrefix != null && !path.startsWith(pathPrefix)) {
			return null;
		}
		int markerSeverity = marker.getAttribute(IMarker.SEVERITY, IMarker.SEVERITY_INFO);
		Integer wanted = severityOf(severity);
		if (wanted != null && wanted.intValue() != markerSeverity) {
			return null;
		}
		String type;
		try {
			type = marker.getType();
		} catch (CoreException e) {
			// the marker disappeared between findMarkers and this read
			return null;
		}
		int line = marker.getAttribute(IMarker.LINE_NUMBER, -1);
		String message = marker.getAttribute(IMarker.MESSAGE, "");
		return new Problem(path, project == null ? null : project.getName(), line, markerSeverity, message, type);
	}

	/** Returns the marker severity to match, {@code null} for {@code all} and for unknown names. */
	private static Integer severityOf(String severity) {
		return switch (severity) {
		case "error" -> Integer.valueOf(IMarker.SEVERITY_ERROR);
		case "warning" -> Integer.valueOf(IMarker.SEVERITY_WARNING);
		case "info" -> Integer.valueOf(IMarker.SEVERITY_INFO);
		default -> null;
		};
	}

	private static String severityName(int severity) {
		return switch (severity) {
		case IMarker.SEVERITY_ERROR -> "error";
		case IMarker.SEVERITY_WARNING -> "warning";
		default -> "info";
		};
	}
}
