package com.vogella.eclipse.mcp.debug.internal;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.variables.VariablesPlugin;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.ILaunchConfiguration;
import org.eclipse.jdt.launching.IJavaLaunchConfigurationConstants;

import com.vogella.eclipse.mcp.core.FileLocations;
import com.vogella.eclipse.mcp.core.PlatformLogFile;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reads the platform log in the workspace of a launched Eclipse application.
 */
final class LaunchedApplicationLog {

	/** PDE's workspace location attributes, the second one from old configurations. */
	private static final String[] PDE_LOCATIONS = { "location", "location0" }; //$NON-NLS-1$ //$NON-NLS-2$

	/** Variables such as ${string_prompt} open a dialog when substituted. */
	private static final Pattern PROMPT = Pattern.compile("\\$\\{\\w*prompt\\b"); //$NON-NLS-1$

	/** The workspace directory, or why there is none. */
	record Workspace(Path path, String problem) {

		static Workspace unknown(String problem) {
			return new Workspace(null, problem);
		}

		Path logFile() {
			return path.resolve(".metadata").resolve(".log"); //$NON-NLS-1$ //$NON-NLS-2$
		}
	}

	private LaunchedApplicationLog() {
	}

	/** A `-data` program argument wins over PDE's location attribute, as it does in the launched application. */
	static Workspace workspaceOf(ILaunch launch) {
		ILaunchConfiguration configuration = launch == null ? null : launch.getLaunchConfiguration();
		if (configuration == null) {
			return Workspace.unknown("The launch has no launch configuration to read the workspace from."); //$NON-NLS-1$
		}
		try {
			String location = dataArgument(
					configuration.getAttribute(IJavaLaunchConfigurationConstants.ATTR_PROGRAM_ARGUMENTS, "")); //$NON-NLS-1$
			for (int i = 0; location == null && i < PDE_LOCATIONS.length; i++) {
				String value = configuration.getAttribute(PDE_LOCATIONS[i], ""); //$NON-NLS-1$
				location = value.isBlank() ? null : substitute(value);
			}
			if (location == null || location.startsWith("@no")) { //$NON-NLS-1$
				return Workspace.unknown(
						"The launch configuration names no workspace, neither as a -data program argument nor as a PDE workspace location."); //$NON-NLS-1$
			}
			for (String property : new String[] { "user.home", "user.dir" }) { //$NON-NLS-1$ //$NON-NLS-2$
				if (location.startsWith("@" + property)) { //$NON-NLS-1$
					location = System.getProperty(property) + location.substring(property.length() + 1);
				}
			}
			Path path = FileLocations.pathOf(location);
			if (location.contains("${")) { //$NON-NLS-1$
				path = null;
			} else if (path != null && !path.isAbsolute()) {
				String directory = configuration
						.getAttribute(IJavaLaunchConfigurationConstants.ATTR_WORKING_DIRECTORY, ""); //$NON-NLS-1$
				path = directory.isBlank() ? null : Path.of(substitute(directory)).resolve(path);
			}
			if (path == null || !path.isAbsolute()) {
				return Workspace.unknown("Cannot resolve the workspace location '%s' to a directory.".formatted(location)); //$NON-NLS-1$
			}
			return new Workspace(path.normalize(), null);
		} catch (CoreException | InvalidPathException e) {
			return Workspace.unknown("Cannot resolve the workspace location: " + e.getMessage()); //$NON-NLS-1$
		}
	}

	private static String dataArgument(String arguments) throws CoreException {
		if (!arguments.contains("-data")) { //$NON-NLS-1$
			return null;
		}
		String[] parsed = DebugPlugin.parseArguments(substitute(arguments));
		String found = null;
		for (int i = 0; i + 1 < parsed.length; i++) {
			if (parsed[i].equalsIgnoreCase("-data")) { //$NON-NLS-1$
				found = parsed[i + 1];
			}
		}
		return found;
	}

	private static String substitute(String value) throws CoreException {
		// left unresolved: a prompt variable must not open its dialog
		String safe = PROMPT.matcher(value).replaceAll("\\$\\{mcp_unanswered"); //$NON-NLS-1$
		return VariablesPlugin.getDefault().getStringVariableManager().performStringSubstitution(safe, false);
	}

	/**
	 * The `log` object of an answer, newest entries first; unless `allRuns`, only those written between the
	 * start and the end of this launch.
	 */
	static JsonObject describe(ILaunch launch, boolean allRuns, Pattern pattern, int maxResults,
			boolean includeStackTraces) {
		Workspace workspace = workspaceOf(launch);
		if (workspace.path() == null) {
			return new JsonObject().put("note", workspace.problem()); //$NON-NLS-1$
		}
		Path logFile = workspace.logFile();
		JsonObject json = new JsonObject().put("workspace", workspace.path().toString()) //$NON-NLS-1$
				.put("logFile", logFile.toString()); //$NON-NLS-1$
		LocalDateTime from = null;
		LocalDateTime to = null;
		if (!allRuns) {
			from = time(launch, DebugPlugin.ATTR_LAUNCH_TIMESTAMP);
			if (from == null) {
				return json.put("note", //$NON-NLS-1$
						"The launch records no start time, so its entries cannot be told from earlier runs. Pass logAllRuns to read the whole log."); //$NON-NLS-1$
			}
			to = time(launch, DebugPlugin.ATTR_TERMINATE_TIMESTAMP);
			json.put("since", from.toString()); //$NON-NLS-1$
		}
		List<PlatformLogFile.Entry> matching = new ArrayList<>();
		try {
			for (Path file : logFiles(logFile)) {
				for (PlatformLogFile.Entry entry : PlatformLogFile.read(file)) {
					if (within(entry.time(), from, to) && (pattern == null || matches(entry, pattern))) {
						matching.add(entry);
					}
				}
			}
		} catch (IOException e) {
			return json.put("note", "Could not read the log: " + e); //$NON-NLS-1$ //$NON-NLS-2$
		}
		Collections.reverse(matching);
		JsonArray entries = new JsonArray();
		for (PlatformLogFile.Entry entry : matching.subList(0, Math.min(maxResults, matching.size()))) {
			entries.add(PlatformLogFile.toJson(entry, includeStackTraces));
		}
		json.put("total", Integer.valueOf(matching.size())) //$NON-NLS-1$
				.put("truncated", Boolean.valueOf(matching.size() > entries.size())) //$NON-NLS-1$
				.put("entries", entries); //$NON-NLS-1$
		if (!Files.exists(logFile)) {
			json.put("note", //$NON-NLS-1$
					"There is no log file: nothing was logged yet, or the application failed before it opened the workspace, which is logged in its configuration area instead."); //$NON-NLS-1$
		}
		return json;
	}

	/** The rotated backups, oldest first, then the log itself, as far as they exist. */
	private static List<Path> logFiles(Path logFile) throws IOException {
		List<Path> files = new ArrayList<>();
		if (Files.isDirectory(logFile.getParent())) {
			try (DirectoryStream<Path> backups = Files.newDirectoryStream(logFile.getParent(), ".bak_*.log")) { //$NON-NLS-1$
				backups.forEach(files::add);
			}
		}
		files.sort(Comparator.comparingLong(path -> path.toFile().lastModified()));
		if (Files.exists(logFile)) {
			files.add(logFile);
		}
		return files;
	}

	private static LocalDateTime time(ILaunch launch, String attribute) {
		String millis = launch.getAttribute(attribute);
		if (millis == null) {
			return null;
		}
		try {
			return LocalDateTime.ofInstant(Instant.ofEpochMilli(Long.parseLong(millis)), ZoneId.systemDefault());
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private static boolean within(LocalDateTime time, LocalDateTime from, LocalDateTime to) {
		if (from == null) {
			return true;
		}
		return time != null && !time.isBefore(from) && (to == null || !time.isAfter(to));
	}

	private static boolean matches(PlatformLogFile.Entry entry, Pattern pattern) {
		return pattern.matcher(entry.message()).find()
				|| entry.stackTrace() != null && pattern.matcher(entry.stackTrace()).find()
				|| entry.children().stream().anyMatch(child -> matches(child, pattern));
	}
}
