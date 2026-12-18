package com.vogella.eclipse.mcp.ui.internal;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.Platform;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.ui.PlatformUI;
import org.osgi.framework.Bundle;

import com.vogella.eclipse.mcp.core.FileLocations;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Forgets the answers wizards and dialogs remembered, in memory and in each
 * bundle's {@code dialog_settings.xml}, so the next one opens with its defaults.
 */
public final class ResetDialogSettingsTool implements IMcpTool {

	private static final String FILE_NAME = "dialog_settings.xml";

	private static final String PROVIDER_BUNDLE = "org.eclipse.e4.ui.workbench.swt";

	private static final String PROVIDER_SERVICE = "org.eclipse.e4.ui.internal.workbench.swt.DialogSettingsProviderService";

	@Override
	public String getName() {
		return "eclipse_reset_dialog_settings";
	}

	@Override
	public String getDescription() {
		return "RESETS remembered wizard and dialog answers (IDialogSettings) by DELETING each bundle's dialog_settings.xml and reloading. Dry run by default. Dialogs listed under openDialogs save the old answers back when they close.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "bundles":{"type":"array","items":{"type":"string"},"description":"Bundle symbolic names. Default: every bundle with dialog settings."},
				    "dryRun":{"type":"boolean","default":true},
				    "maxResults":{"type":"integer","minimum":1,"default":200}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		boolean dryRun = args.getBoolean("dryRun", true);
		int maxResults = args.getInt("maxResults", 200, 1, Integer.MAX_VALUE);
		Path pluginStateArea = pluginStateArea();
		if (pluginStateArea == null) {
			return McpToolResult.error("The IDE has no workspace, so there are no dialog settings to reset.");
		}
		Object requestedBundles = arguments == null ? null : arguments.get("bundles");
		if (requestedBundles != null && !(requestedBundles instanceof List<?>)) {
			return McpToolResult.error("bundles must be an array of bundle symbolic names.");
		}
		Set<Bundle> loaded = loadedBundles();

		Map<String, Bundle> candidates = new TreeMap<>();
		List<String> unknown = new ArrayList<>();
		if (requestedBundles instanceof List<?> requested) {
			for (Object item : requested) {
				if (!(item instanceof String name) || name.isBlank()) {
					return McpToolResult.error("bundles must be an array of bundle symbolic names.");
				}
				name = name.trim();
				Bundle bundle = Platform.getBundle(name);
				if (bundle == null) {
					unknown.add(name);
				} else {
					candidates.put(bundle.getSymbolicName(), bundle);
				}
			}
		} else {
			if (loaded != null) {
				loaded.forEach(b -> candidates.put(b.getSymbolicName(), b));
			}
			try (Stream<Path> dirs = Files.list(pluginStateArea)) {
				dirs.filter(d -> Files.isRegularFile(d.resolve(FILE_NAME))).forEach(d -> {
					Bundle bundle = Platform.getBundle(d.getFileName().toString());
					if (bundle != null) {
						candidates.put(bundle.getSymbolicName(), bundle);
					}
				});
			} catch (IOException e) {
				// no plug-in state yet, so nothing on disk to reset
			}
		}

		JsonArray reset = new JsonArray();
		List<String> nothingToReset = new ArrayList<>();
		List<JsonObject> failures = new ArrayList<>();
		int total = 0;
		for (Bundle bundle : candidates.values()) {
			Path file = pluginStateArea.resolve(bundle.getSymbolicName()).resolve(FILE_NAME);
			boolean onDisk = Files.isRegularFile(file);
			// without the provider map only a file proves the settings were used; reloading creates a provider
			boolean inMemory = loaded == null ? onDisk : loaded.contains(bundle);
			if (!onDisk && !inMemory) {
				nothingToReset.add(bundle.getSymbolicName());
				continue;
			}
			JsonObject entry = new JsonObject().put("bundle", bundle.getSymbolicName()).put("onDisk", onDisk);
			if (loaded != null) {
				entry.put("inMemory", inMemory);
			}
			entry.put("reload", inMemory);
			if (!dryRun) {
				String step = "delete";
				try {
					// the file goes first, or the reload reads the old answers back
					Files.deleteIfExists(file);
					step = "reload";
					if (inMemory) {
						PlatformUI.getDialogSettingsProvider(bundle).loadDialogSettings();
					}
				} catch (IOException | RuntimeException | LinkageError e) {
					// after a failed reload the old answers are still in memory and come back on the next save
					failures.add(entry.put("failedAt", step).put("fileDeleted", !"delete".equals(step))
							.put("error", String.valueOf(e)));
					continue;
				}
			}
			total++;
			if (total <= maxResults) {
				reset.add(entry);
			}
		}

		boolean truncated = total > maxResults || unknown.size() > maxResults || nothingToReset.size() > maxResults
				|| failures.size() > maxResults;
		JsonObject result = new JsonObject().put("dryRun", dryRun).put("bundles", reset)
				.put("total", total).put("truncated", truncated)
				.put("inMemoryKnown", loaded != null);
		if (loaded == null) {
			result.put("note",
					"The platform's list of loaded dialog settings could not be read, so only bundles with a settings file were reset; settings that exist only in memory were left alone.");
		}
		if (!unknown.isEmpty()) {
			result.put("unknownBundles", capped(unknown, maxResults));
		}
		if (!nothingToReset.isEmpty()) {
			result.put("nothingToReset", capped(nothingToReset, maxResults));
		}
		if (!failures.isEmpty()) {
			result.put("failures", capped(failures, maxResults)).put("failuresTotal", failures.size());
		}
		JsonArray openDialogs = openDialogs();
		if (openDialogs.size() > 0) {
			result.put("openDialogs", openDialogs).put("openDialogsNote",
					"These dialogs may have read their settings before the reset and save them when they close, which writes the old answers back. Close them and reset again.");
		}
		return McpToolResult.of(result.toString());
	}

	private static JsonArray capped(List<?> all, int max) {
		JsonArray part = new JsonArray();
		all.stream().limit(max).forEach(part::add);
		return part;
	}

	/**
	 * Titles of the visible modal dialogs, empty without a workbench or when the
	 * UI thread does not answer in time.
	 */
	private static JsonArray openDialogs() {
		UiThread.TimedOutcome outcome = UiThread.timed(5, () -> {
			JsonArray titles = new JsonArray();
			for (Shell shell : Workbenches.display().getShells()) {
				if (!shell.isDisposed() && shell.isVisible() && Shells.isModal(shell)) {
					titles.add(shell.getText());
				}
			}
			return new JsonObject().put("titles", titles);
		});
		return outcome.value() != null && outcome.value().remove("titles") instanceof JsonArray titles ? titles
				: new JsonArray();
	}

	private static Path pluginStateArea() {
		var location = Platform.getInstanceLocation();
		if (location == null || !location.isSet() || location.getURL() == null) {
			return null;
		}
		Path workspace = FileLocations.pathOf(location.getURL());
		return workspace == null ? null : workspace.resolve(".metadata").resolve(".plugins");
	}

	/**
	 * The bundles whose dialog settings provider exists, read from the platform's
	 * provider map, or {@code null} when the map cannot be read.
	 */
	private static Set<Bundle> loadedBundles() {
		try {
			Bundle owner = Platform.getBundle(PROVIDER_BUNDLE);
			if (owner == null) {
				return null;
			}
			Field field = owner.loadClass(PROVIDER_SERVICE).getDeclaredField("fTrackedBundles");
			field.setAccessible(true);
			Map<?, ?> tracked = (Map<?, ?>) field.get(null);
			synchronized (tracked) {
				Set<Bundle> bundles = new HashSet<>();
				for (Object key : tracked.keySet()) {
					if (key instanceof Bundle bundle) {
						bundles.add(bundle);
					}
				}
				return bundles;
			}
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			return null;
		}
	}
}
