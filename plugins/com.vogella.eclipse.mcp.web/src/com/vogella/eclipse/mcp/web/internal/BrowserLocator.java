package com.vogella.eclipse.mcp.web.internal;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds a Chromium based browser that is already installed, because this bundle never downloads one.
 */
final class BrowserLocator {

	/** System property naming the browser executable, which wins over everything found on the machine. */
	static final String BROWSER_PROPERTY = "com.vogella.eclipse.mcp.web.browser";

	private static final List<String> PATH_NAMES = List.of("google-chrome", "google-chrome-stable", "chromium",
			"chromium-browser", "microsoft-edge", "microsoft-edge-stable", "chrome");

	private static final Pattern BUNDLE_EXECUTABLE = Pattern
			.compile("<key>CFBundleExecutable</key>\\s*<string>([^<]+)</string>");

	private BrowserLocator() {
	}

	/** The browser to start: {@code requested} when given, else the system property, else the first one found. */
	static Path locate(String requested) throws IOException {
		if (requested != null) {
			return executable(Path.of(requested), "browserPath");
		}
		String configured = System.getProperty(BROWSER_PROPERTY);
		if (configured != null && !configured.isBlank()) {
			return executable(Path.of(configured.trim()), "-D" + BROWSER_PROPERTY);
		}
		List<Path> candidates = candidates();
		for (Path candidate : candidates) {
			if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
				return candidate;
			}
		}
		throw new IOException(
				"No Chrome, Chromium or Edge was found. Install one, pass browserPath, or start the IDE with -D"
						+ BROWSER_PROPERTY + "=<path to the browser executable>. Looked in: " + candidates);
	}

	private static Path executable(Path path, String source) throws IOException {
		Path resolved = path;
		if (Files.isDirectory(path) && path.toString().endsWith(".app")) {
			resolved = bundleExecutable(path);
		}
		if (!Files.isRegularFile(resolved) || !Files.isExecutable(resolved)) {
			throw new IOException(source + " names " + path + ", which is not an executable file.");
		}
		return resolved;
	}

	/** The executable a macOS bundle names in its Info.plist, else the one called like the bundle, else the first one. */
	private static Path bundleExecutable(Path app) throws IOException {
		Path macOs = app.resolve("Contents/MacOS");
		Path plist = app.resolve("Contents/Info.plist");
		if (Files.isRegularFile(plist)) {
			Matcher matcher = BUNDLE_EXECUTABLE.matcher(Files.readString(plist, StandardCharsets.UTF_8));
			if (matcher.find() && Files.isRegularFile(macOs.resolve(matcher.group(1).trim()))) {
				return macOs.resolve(matcher.group(1).trim());
			}
		}
		String name = app.getFileName().toString();
		Path byName = macOs.resolve(name.substring(0, name.length() - ".app".length()));
		if (Files.isRegularFile(byName)) {
			return byName;
		}
		if (Files.isDirectory(macOs)) {
			try (DirectoryStream<Path> stream = Files.newDirectoryStream(macOs)) {
				for (Path inner : stream) {
					return inner;
				}
			}
		}
		throw new IOException(app + " has no executable in Contents/MacOS.");
	}

	/** Every place looked at, in order, for the error message and the tests. */
	static List<Path> candidates() {
		List<Path> result = new ArrayList<>();
		String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		if (os.contains("mac")) {
			for (String app : List.of("Google Chrome.app/Contents/MacOS/Google Chrome",
					"Chromium.app/Contents/MacOS/Chromium", "Microsoft Edge.app/Contents/MacOS/Microsoft Edge",
					"Google Chrome for Testing.app/Contents/MacOS/Google Chrome for Testing")) {
				result.add(Path.of("/Applications", app));
				result.add(Path.of(System.getProperty("user.home"), "Applications", app));
			}
		} else if (os.contains("win")) {
			for (String base : new String[] { System.getenv("ProgramFiles"), System.getenv("ProgramFiles(x86)"),
					System.getenv("LOCALAPPDATA") }) {
				if (base != null) {
					result.add(Path.of(base, "Google", "Chrome", "Application", "chrome.exe"));
					result.add(Path.of(base, "Microsoft", "Edge", "Application", "msedge.exe"));
					result.add(Path.of(base, "Chromium", "Application", "chrome.exe"));
				}
			}
		} else {
			result.add(Path.of("/opt/google/chrome/chrome"));
			result.add(Path.of("/opt/microsoft/msedge/msedge"));
			// also without them on PATH, as in an IDE started from a desktop file or a container with a minimal PATH
			for (String directory : List.of("/usr/bin", "/usr/local/bin", "/snap/bin")) {
				for (String name : PATH_NAMES) {
					result.add(Path.of(directory, name));
				}
			}
		}
		String path = System.getenv("PATH");
		if (path != null) {
			for (String directory : path.split(File.pathSeparator)) {
				if (directory.isBlank()) {
					continue;
				}
				try {
					// Windows allows quotes around an entry, which a path must not contain
					Path folder = Path.of(directory.replace("\"", ""));
					for (String name : PATH_NAMES) {
						result.add(folder.resolve(os.contains("win") ? name + ".exe" : name));
					}
				} catch (InvalidPathException e) {
					// one broken entry must not hide the browsers in the usual places
				}
			}
		}
		result.addAll(playwrightBrowsers(os));
		return result;
	}

	/** The number in a Playwright directory such as {@code chromium-1243}, compared as a number so 1243 beats 999. */
	private static long buildNumber(Path build) {
		String name = build.getFileName().toString();
		try {
			return Long.parseLong(name.substring(name.lastIndexOf('-') + 1));
		} catch (NumberFormatException e) {
			return -1;
		}
	}

	/** Chromium builds a Playwright install already downloaded, newest first, so a machine set up for Playwright works too. */
	private static List<Path> playwrightBrowsers(String os) {
		List<Path> roots = new ArrayList<>();
		String configured = System.getenv("PLAYWRIGHT_BROWSERS_PATH");
		if (configured != null && !configured.isBlank() && !"0".equals(configured)) {
			roots.add(Path.of(configured));
		}
		String home = System.getProperty("user.home");
		if (os.contains("mac")) {
			roots.add(Path.of(home, "Library", "Caches", "ms-playwright"));
		} else if (os.contains("win")) {
			String local = System.getenv("LOCALAPPDATA");
			if (local != null) {
				roots.add(Path.of(local, "ms-playwright"));
			}
		} else {
			roots.add(Path.of(home, ".cache", "ms-playwright"));
		}
		List<Path> result = new ArrayList<>();
		for (Path root : roots) {
			if (!Files.isDirectory(root)) {
				continue;
			}
			List<Path> builds = new ArrayList<>();
			try (DirectoryStream<Path> stream = Files.newDirectoryStream(root, "chromium-*")) {
				stream.forEach(builds::add);
			} catch (IOException e) {
				continue;
			}
			builds.sort(Comparator.comparingLong(BrowserLocator::buildNumber).reversed());
			for (Path build : builds) {
				if (os.contains("mac")) {
					result.add(build.resolve("chrome-mac/Chromium.app/Contents/MacOS/Chromium"));
					result.add(build.resolve(
							"chrome-mac/Google Chrome for Testing.app/Contents/MacOS/Google Chrome for Testing"));
					result.add(build.resolve(
							"chrome-mac-arm64/Google Chrome for Testing.app/Contents/MacOS/Google Chrome for Testing"));
				} else if (os.contains("win")) {
					result.add(build.resolve("chrome-win/chrome.exe"));
					result.add(build.resolve("chrome-win64/chrome.exe"));
				} else {
					result.add(build.resolve("chrome-linux64/chrome"));
					result.add(build.resolve("chrome-linux/chrome"));
				}
			}
		}
		return result;
	}
}
