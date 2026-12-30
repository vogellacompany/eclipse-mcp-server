package com.vogella.eclipse.mcp.pde.internal;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.Status;
import org.eclipse.osgi.service.resolver.BundleDescription;
import org.eclipse.osgi.service.resolver.ImportPackageSpecification;
import org.eclipse.pde.core.plugin.IPluginModelBase;
import org.eclipse.pde.core.plugin.PluginRegistry;
import org.eclipse.pde.core.project.IBundleProjectDescription;
import org.eclipse.pde.core.project.IBundleProjectService;
import org.eclipse.pde.core.project.IPackageExportDescription;
import org.eclipse.pde.core.project.IPackageImportDescription;
import org.eclipse.pde.core.project.IRequiredBundleDescription;
import org.osgi.framework.Version;
import org.osgi.framework.VersionRange;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.WorkspaceSync;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Edits the OSGi headers of a plug-in project.
 */
public final class EditManifestTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_edit_manifest";
	}

	@Override
	public String getDescription() {
		return "Adds and removes Require-Bundle, Import-Package and Export-Package entries of a plug-in project. MODIFIES MANIFEST.MF; DRY RUN unless dryRun is false. Removing an export or required bundle that workspace bundles consume is refused unless force.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "required": ["project"],
				  "properties": {
				    "project": {"type":"string","description":"Plug-in project."},
				    "addExportPackage": {"type":"array","description":"Packages to export.","items":{"type":"object","properties":{
				        "package":{"type":"string"},"version":{"type":"string"},
				        "internal":{"type":"boolean","description":"x-internal:=true"},
				        "friends":{"type":"array","items":{"type":"string"},"description":"x-friends"}},
				        "required":["package"],"additionalProperties":false}},
				    "removeExportPackage": {"type":"array","items":{"type":"string"}},
				    "addRequireBundle": {"type":"array","description":"Bundles to require.","items":{"type":"object","properties":{
				        "bundle":{"type":"string"},"versionRange":{"type":"string"},
				        "optional":{"type":"boolean"},"reexport":{"type":"boolean"}},
				        "required":["bundle"],"additionalProperties":false}},
				    "removeRequireBundle": {"type":"array","items":{"type":"string"},"description":"Symbolic names."},
				    "addImportPackage": {"type":"array","description":"Packages to import.","items":{"type":"object","properties":{
				        "package":{"type":"string"},"versionRange":{"type":"string"},"optional":{"type":"boolean"}},
				        "required":["package"],"additionalProperties":false}},
				    "removeImportPackage": {"type":"array","items":{"type":"string"}},
				    "dryRun": {"type":"boolean","default":true},
				    "includeFullHeaders": {"type":"boolean","default":false,"description":"Return all entries of the resulting headers."},
				    "force":  {"type":"boolean","default":false,"description":"Remove even if still consumed."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String projectName = args.getString("project");
		if (projectName == null) {
			return ToolErrors.missingArgument("project");
		}
		IProject project = ResourcesPlugin.getWorkspace().getRoot().getProject(projectName);
		if (!project.isAccessible()) {
			return ToolErrors.noOpenProject(projectName);
		}
		boolean dryRun = args.getBoolean("dryRun", true);
		boolean force = args.getBoolean("force", false);

		try {
			return PdeServices.with(IBundleProjectService.class, "bundle project service",
					service -> edit(service, project, arguments, dryRun, force, monitor));
		} catch (CoreException e) {
			throw new McpToolException("Could not edit the manifest of " + projectName, e);
		}
	}

	private McpToolResult edit(IBundleProjectService service, IProject project, Map<String, Object> arguments,
			boolean dryRun, boolean force, IProgressMonitor monitor) throws CoreException {
		WorkspaceSync.refresh(project.getFile("META-INF/MANIFEST.MF"), monitor);
		IBundleProjectDescription description = service.getDescription(project);
		if (description.getSymbolicName() == null) {
			return McpToolResult.error("'%s' is not a plug-in project; it has no bundle manifest."
					.formatted(project.getName()));
		}
		// apply() writes the whole PDE model back and drops any attribute or directive
		// it cannot represent, so a manifest it cannot rewrite faithfully is refused
		String unsupported = unsupported(project);
		if (unsupported != null) {
			return McpToolResult.error(unsupported);
		}
		List<IPackageExportDescription> exportsBefore = List
				.of(description.getPackageExports() == null ? new IPackageExportDescription[0]
						: description.getPackageExports());
		List<IRequiredBundleDescription> requiresBefore = List
				.of(description.getRequiredBundles() == null ? new IRequiredBundleDescription[0]
						: description.getRequiredBundles());
		List<IPackageImportDescription> importsBefore = List
				.of(description.getPackageImports() == null ? new IPackageImportDescription[0]
						: description.getPackageImports());
		List<String> removeExports = strings(arguments, "removeExportPackage");
		List<String> removeRequires = strings(arguments, "removeRequireBundle");
		List<String> removeImports = strings(arguments, "removeImportPackage");

		JsonObject result = new JsonObject().put("project", project.getName())
				.put("bundle", description.getSymbolicName())
				.put("dryRun", Boolean.valueOf(dryRun));

		// who would break, computed before anything is changed
		JsonArray blocked = new JsonArray();
		JsonArray dependents = new JsonArray();
		List<String> requiring = removeExports.isEmpty() ? List.of() : requirersOf(description.getSymbolicName());
		for (String exported : removeExports) {
			List<String> importers = importersOf(exported, description.getSymbolicName());
			if (!importers.isEmpty()) {
				blocked.add(new JsonObject().put("removing", "Export-Package " + exported)
						.put("importedBy", JsonArray.of(importers)));
			}
			if (!requiring.isEmpty()) {
				// Require-Bundle dependents only MIGHT use the package; blocking on them
				// refused almost every removal on a platform bundle
				dependents.add(new JsonObject().put("package", exported)
						.put("requireBundleDependents", JsonArray.of(requiring))
						.put("note",
								"These require this bundle rather than importing the package, so they may or may not use it. Confirm with eclipse_find_references on a type of the package before removing the export; this does not block."));
			}
		}
		if (!dependents.isEmpty()) {
			result.put("mightAlsoUseIt", dependents);
		}
		// removing what THIS bundle requires cannot break anyone else, so only
		// exports are checked for consumers
		if (!blocked.isEmpty()) {
			result.put("wouldBreak", blocked);
			if (!force) {
				return McpToolResult.of(result.put("applied", Boolean.FALSE)
						.put("refusedBecause",
								"Workspace bundles still consume what you are removing. They keep compiling and fail to resolve at runtime, which is why this is refused rather than warned about. Pass force to do it anyway.")
						.toString());
			}
		}

		List<IPackageExportDescription> exports = new ArrayList<>(exportsBefore);
		exports.removeIf(export -> removeExports.contains(export.getName()));
		for (Map<String, Object> entry : objects(arguments, "addExportPackage")) {
			String name = string(entry, "package");
			String version = string(entry, "version");
			List<String> friends = strings(entry, "friends");
			boolean internal = Boolean.TRUE.equals(entry.get("internal"));
			exports.removeIf(export -> export.getName().equals(name));
			// api false is what PDE writes as x-internal, and a friend list is written
			// as x-friends; the two are alternatives rather than independent flags
			// an empty list rather than null: PDE dereferences the collection, and its
			// javadoc says a version may be null but is silent about this one
			exports.add(service.newPackageExport(name, version == null ? null : Version.parseVersion(version),
					!internal, friends));
		}

		List<IRequiredBundleDescription> requires = new ArrayList<>(requiresBefore);
		requires.removeIf(required -> removeRequires.contains(required.getName()));
		for (Map<String, Object> entry : objects(arguments, "addRequireBundle")) {
			String name = string(entry, "bundle");
			String range = string(entry, "versionRange");
			requires.removeIf(required -> required.getName().equals(name));
			requires.add(service.newRequiredBundle(name, range == null ? null : new VersionRange(range),
					Boolean.TRUE.equals(entry.get("optional")), Boolean.TRUE.equals(entry.get("reexport"))));
		}

		List<IPackageImportDescription> imports = new ArrayList<>(importsBefore);
		imports.removeIf(imported -> removeImports.contains(imported.getName()));
		for (Map<String, Object> entry : objects(arguments, "addImportPackage")) {
			String name = string(entry, "package");
			String range = string(entry, "versionRange");
			imports.removeIf(imported -> imported.getName().equals(name));
			imports.add(service.newPackageImport(name, range == null ? null : new VersionRange(range),
					Boolean.TRUE.equals(entry.get("optional"))));
		}

		// the change only: a whole platform manifest is tens of kilobytes of JSON
		JsonObject changes = new JsonObject()
				.put("exportPackage",
						difference(exportsBefore, exports, IPackageExportDescription::getName,
								EditManifestTool::exportJson))
				.put("requireBundle",
						difference(requiresBefore, requires, IRequiredBundleDescription::getName,
								EditManifestTool::requireJson))
				.put("importPackage",
						difference(importsBefore, imports, IPackageImportDescription::getName,
								EditManifestTool::importJson));
		result.put("changes", changes);
		if (ToolArguments.of(arguments).getBoolean("includeFullHeaders", false)) {
			result.put("exportPackage", exportsJson(exports))
					.put("requireBundle", requiresJson(requires))
					.put("importPackage", importsJson(imports));
		}
		if (dryRun) {
			return McpToolResult.of(result.put("applied", Boolean.FALSE)
					.put("note",
							"Nothing was written. 'changes' is what would differ; pass includeFullHeaders to see every entry of the resulting headers, and dryRun false to write it.")
					.toString());
		}
		description.setPackageExports(exports.toArray(IPackageExportDescription[]::new));
		description.setRequiredBundles(requires.toArray(IRequiredBundleDescription[]::new));
		description.setPackageImports(imports.isEmpty() ? null : imports.toArray(IPackageImportDescription[]::new));
		byte[] before = manifestBytes(project);
		description.apply(monitor);
		// PDE logs a failed save, such as on a read-only file, and returns normally
		boolean differs = !exportsJson(exports).toString().equals(exportsJson(exportsBefore).toString())
				|| !requiresJson(requires).toString().equals(requiresJson(requiresBefore).toString())
				|| !importsJson(imports).toString().equals(importsJson(importsBefore).toString());
		if (differs && Arrays.equals(before, manifestBytes(project))) {
			return McpToolResult.error(
					"Eclipse did not write the manifest of '%s'. The file may be read only; the Error Log says why."
							.formatted(project.getName()));
		}
		return McpToolResult.of(result.put("applied", Boolean.TRUE).toString());
	}

	private static byte[] manifestBytes(IProject project) throws CoreException {
		try (InputStream in = project.getFile("META-INF/MANIFEST.MF").getContents(true)) {
			return in.readAllBytes();
		} catch (IOException e) {
			throw new CoreException(Status.error("Could not read the manifest of " + project.getName(), e));
		}
	}

	/** Attributes and directives PDE's project model can carry, per header. */
	private static final Map<String, Set<String>> SUPPORTED = Map.of( //
			"Export-Package", Set.of("version", "x-internal", "x-friends"),
			"Require-Bundle", Set.of("bundle-version", "visibility", "resolution"),
			"Import-Package", Set.of("version", "resolution"));

	/**
	 * The first thing in this manifest that a write would destroy, or {@code null}
	 * when the file only uses what the model can hold.
	 */
	private static String unsupported(IProject project) {
		org.eclipse.core.resources.IFile file = project.getFile("META-INF/MANIFEST.MF");
		String content;
		try (InputStream in = file.getContents(true)) {
			content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (CoreException | IOException e) {
			return "Could not read the manifest of %s: %s".formatted(project.getName(), e.getMessage());
		}
		// continuation lines start with a single space
		String unfolded = content.replace("\r\n", "\n").replace("\n ", "");
		for (Map.Entry<String, Set<String>> header : SUPPORTED.entrySet()) {
			String value = null;
			for (String line : unfolded.split("\n")) {
				if (line.startsWith(header.getKey() + ":")) {
					value = line.substring(header.getKey().length() + 1).trim();
				}
			}
			if (value == null || value.isBlank()) {
				continue;
			}
			org.eclipse.osgi.util.ManifestElement[] elements;
			try {
				elements = org.eclipse.osgi.util.ManifestElement.parseHeader(header.getKey(), value);
			} catch (org.osgi.framework.BundleException e) {
				return "The %s header of %s could not be parsed, so this tool will not rewrite it: %s"
						.formatted(header.getKey(), project.getName(), e.getMessage());
			}
			for (org.eclipse.osgi.util.ManifestElement element : elements == null
					? new org.eclipse.osgi.util.ManifestElement[0]
					: elements) {
				for (String key : Collections.list(element.getKeys() == null
						? Collections.<String>emptyEnumeration()
						: element.getKeys())) {
					if (!header.getValue().contains(key)) {
						return refusal(project, header.getKey(), element.getValue(), key, "attribute");
					}
				}
				for (String key : Collections.list(element.getDirectiveKeys() == null
						? Collections.<String>emptyEnumeration()
						: element.getDirectiveKeys())) {
					if (!header.getValue().contains(key)) {
						return refusal(project, header.getKey(), element.getValue(), key, "directive");
					}
				}
			}
		}
		return null;
	}

	private static String refusal(IProject project, String header, String clause, String key, String kind) {
		return ("Refused, and nothing was changed. %s of %s has '%s' on '%s', and PDE's project model cannot carry it: "
				+ "the model holds only the package or bundle name, a version, x-internal and x-friends, and applying it "
				+ "rewrites the WHOLE header from the model, so every %s it cannot represent would be dropped from every "
				+ "clause. On a bundle with split packages that alone stops it resolving. Edit this header by hand.")
						.formatted(header, project.getName(), key, clause, kind);
	}

	/** The workspace bundles that import a package, which is what an export removal breaks. */
	private static List<String> importersOf(String packageName, String exporter) {
		Set<String> consumers = new LinkedHashSet<>();
		for (IPluginModelBase model : PluginRegistry.getWorkspaceModels()) {
			BundleDescription description = model.getBundleDescription();
			if (description == null || description.getSymbolicName() == null
					|| description.getSymbolicName().equals(exporter)) {
				continue;
			}
			for (ImportPackageSpecification specification : description.getImportPackages()) {
				if (packageName.equals(specification.getName())) {
					consumers.add(description.getSymbolicName());
				}
			}
		}
		return List.copyOf(consumers);
	}

	/** Bundles that require this one, and so see its exports without naming them. */
	private static List<String> requirersOf(String bundle) {
		Set<String> consumers = new LinkedHashSet<>();
		for (IPluginModelBase model : PluginRegistry.getWorkspaceModels()) {
			BundleDescription description = model.getBundleDescription();
			if (description == null || description.getSymbolicName() == null
					|| description.getSymbolicName().equals(bundle)) {
				continue;
			}
			for (org.eclipse.osgi.service.resolver.BundleSpecification specification : description
					.getRequiredBundles()) {
				if (bundle.equals(specification.getName())) {
					consumers.add(description.getSymbolicName());
				}
			}
		}
		return List.copyOf(consumers);
	}

	private static JsonObject exportJson(IPackageExportDescription export) {
		JsonObject entry = new JsonObject().put("package", export.getName())
				.put("version", export.getVersion() == null ? null : export.getVersion().toString())
				.put("visibility", export.isApi() ? "public" : "x-internal");
		if (export.getFriends() != null && export.getFriends().length > 0) {
			entry.put("visibility", "x-friends").put("friends", JsonArray.of(List.of(export.getFriends())));
		}
		return entry;
	}

	private static JsonArray exportsJson(List<IPackageExportDescription> exports) {
		JsonArray array = new JsonArray();
		exports.forEach(export -> array.add(exportJson(export)));
		return array;
	}

	private static JsonObject requireJson(IRequiredBundleDescription required) {
		return new JsonObject().put("bundle", required.getName())
				.put("versionRange",
						required.version() == null ? null : required.version().toString())
				.put("optional", Boolean.valueOf(required.isOptional()))
				.put("reexport", Boolean.valueOf(required.isExported()));
	}

	private static JsonArray requiresJson(List<IRequiredBundleDescription> requires) {
		JsonArray array = new JsonArray();
		requires.forEach(required -> array.add(requireJson(required)));
		return array;
	}

	private static JsonObject importJson(IPackageImportDescription imported) {
		return new JsonObject().put("package", imported.getName())
				.put("versionRange",
						imported.version() == null ? null : imported.version().toString())
				.put("optional", Boolean.valueOf(imported.isOptional()));
	}

	private static JsonArray importsJson(List<IPackageImportDescription> imports) {
		JsonArray array = new JsonArray();
		imports.forEach(imported -> array.add(importJson(imported)));
		return array;
	}

	/**
	 * What differs between two rendered headers, keyed by the entry's name.
	 * <p>
	 * An entry present on both sides with different directives counts as changed
	 * rather than as an addition and a removal, since that is the edit a person
	 * would recognise.
	 */
	private static <T> JsonObject difference(List<T> before, List<T> after,
			Function<T, String> name, Function<T, JsonObject> render) {
		Map<String, T> was = new LinkedHashMap<>();
		before.forEach(entry -> was.put(name.apply(entry), entry));
		Map<String, T> is = new LinkedHashMap<>();
		after.forEach(entry -> is.put(name.apply(entry), entry));
		JsonArray added = new JsonArray();
		JsonArray removed = new JsonArray();
		JsonArray changed = new JsonArray();
		for (Map.Entry<String, T> entry : is.entrySet()) {
			T previous = was.get(entry.getKey());
			JsonObject now = render.apply(entry.getValue());
			if (previous == null) {
				added.add(now);
			} else {
				JsonObject then = render.apply(previous);
				if (!then.toString().equals(now.toString())) {
					changed.add(new JsonObject().put("from", then).put("to", now));
				}
			}
		}
		for (Map.Entry<String, T> entry : was.entrySet()) {
			if (!is.containsKey(entry.getKey())) {
				removed.add(render.apply(entry.getValue()));
			}
		}
		JsonObject difference = new JsonObject();
		if (!added.isEmpty()) {
			difference.put("added", added);
		}
		if (!removed.isEmpty()) {
			difference.put("removed", removed);
		}
		if (!changed.isEmpty()) {
			difference.put("changed", changed);
		}
		return difference;
	}

	private static String string(Map<String, Object> entry, String key) {
		Object value = entry.get(key);
		return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value).trim();
	}

	private static List<String> strings(Map<String, Object> arguments, String name) {
		List<String> values = new ArrayList<>();
		if (arguments != null && arguments.get(name) instanceof List<?> list) {
			for (Object value : list) {
				if (value != null && !String.valueOf(value).isBlank()) {
					values.add(String.valueOf(value).trim());
				}
			}
		}
		return values;
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> objects(Map<String, Object> arguments, String name) {
		List<Map<String, Object>> values = new ArrayList<>();
		if (arguments != null && arguments.get(name) instanceof List<?> list) {
			for (Object value : list) {
				if (value instanceof Map<?, ?> map) {
					values.add((Map<String, Object>) map);
				}
			}
		}
		return values;
	}
}
