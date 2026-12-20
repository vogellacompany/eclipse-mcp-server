package com.vogella.eclipse.mcp.pde.internal;

import java.io.File;
import java.nio.file.Path;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.pde.core.target.ITargetDefinition;
import org.eclipse.pde.core.target.ITargetHandle;
import org.eclipse.pde.core.target.ITargetLocation;
import org.eclipse.pde.core.target.ITargetPlatformService;
import org.eclipse.pde.core.target.TargetBundle;
import org.eclipse.pde.core.target.TargetFeature;

import com.vogella.eclipse.mcp.core.FileLocations;
import com.vogella.eclipse.mcp.core.JreUsability;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Shared plumbing for the target platform tools: the PDE service, the handle a
 * caller names, and the JSON view of a target definition.
 */
final class TargetPlatforms {
	private static final Pattern REPOSITORY_LOCATION = Pattern.compile("<repository[^>]*location=\"([^\"]*)\"");

	private TargetPlatforms() {
	}

	/** Runs {@code body} with PDE's target platform service, releasing it afterwards. */
	static McpToolResult with(Function<ITargetPlatformService, McpToolResult> body) {
		return PdeServices.with(ITargetPlatformService.class, "target platform service", body::apply);
	}

	/**
	 * Resolves a workspace path, a file system path or a memento to a target handle.
	 *
	 * @return {@code null} when nothing of that name exists
	 */
	static ITargetHandle handle(ITargetPlatformService service, String file, String memento) throws CoreException {
		if (memento != null) {
			return service.getTarget(memento);
		}
		IResource resource = ResourcesPlugin.getWorkspace().getRoot().findMember(file);
		if (resource instanceof IFile target) {
			return service.getTarget(target);
		}
		File onDisk = new File(file);
		return onDisk.isFile() ? service.getTarget(onDisk.toURI()) : null;
	}

	/** The JRE a target binds, resolved to the install it names, so a JDK that cannot serve {@code --release} is caught before activation. */
	static JsonObject jre(ITargetDefinition definition) {
		org.eclipse.core.runtime.IPath container = definition.getJREContainer();
		if (container == null) {
			return new JsonObject().put("container", null)
					.put("note",
							"This target names no JRE, so activating it leaves the projects on the JRE they already have.");
		}
		JsonObject json = new JsonObject().put("container", container.toString());
		org.eclipse.jdt.launching.IVMInstall vm = org.eclipse.jdt.launching.JavaRuntime.getVMInstall(container);
		if (vm == null) {
			return json.put("resolved", Boolean.FALSE)
					.put("warning",
							"The JRE container resolves to no installed VM, so activating this target binds the projects to a JRE that is not there.");
		}
		File location = vm.getInstallLocation();
		json.put("resolved", Boolean.TRUE).put("vmName", vm.getName())
				.put("installLocation", location == null ? null : location.getAbsolutePath());
		String unusable = JreUsability.reason(location);
		if (unusable != null) {
			json.put("usable", Boolean.FALSE).put("warning", unusable);
		} else {
			json.put("usable", Boolean.TRUE);
		}
		return json;
	}

	/** The full JSON view of a definition, as far as it has been resolved. */
	static JsonObject describe(ITargetDefinition definition, boolean includeLocations, int maxProblems,
			int maxResults) {
		JsonObject json = new JsonObject().put("name", definition.getName())
				.put("memento", memento(definition.getHandle()))
				.put("resolved", definition.isResolved())
				.put("status", status(definition.getStatus()))
				.put("jreContainer",
						definition.getJREContainer() == null ? null : definition.getJREContainer().toString())
				.put("jre", jre(definition))
				.put("environment", new JsonObject().put("os", definition.getOS())
						.put("ws", definition.getWS())
						.put("arch", definition.getArch())
						.put("nl", definition.getNL()));
		if (!definition.isResolved()) {
			return json;
		}

		TargetBundle[] bundles = definition.getBundles();
		TargetFeature[] features = definition.getAllFeatures();
		json.put("bundleCount", bundles == null ? 0 : bundles.length);
		json.put("featureCount", features == null ? 0 : features.length);

		JsonArray problems = new JsonArray();
		int broken = 0;
		if (bundles != null) {
			for (TargetBundle bundle : bundles) {
				IStatus bundleStatus = bundle.getStatus();
				if (bundleStatus == null || bundleStatus.isOK()) {
					continue;
				}
				broken++;
				if (problems.size() < maxProblems) {
					// toString rather than getBundleInfo(): PDE returns that from API, but
					// the type itself is internal and the compiler refuses it
					problems.add(new JsonObject().put("bundle", String.valueOf(bundle))
							.put("severity", severity(bundleStatus.getSeverity()))
							.put("message", bundleStatus.getMessage()));
				}
			}
		}
		json.put("bundleProblems", problems)
				.put("bundleProblemCount", broken)
				.put("bundleProblemsTruncated", broken > problems.size());

		if (includeLocations) {
			JsonArray locations = new JsonArray();
			ITargetLocation[] all = definition.getTargetLocations() == null ? new ITargetLocation[0]
					: definition.getTargetLocations();
			for (ITargetLocation location : all) {
				if (locations.size() >= maxResults) {
					break;
				}
				TargetBundle[] fromLocation = location.getBundles();
				String xml = serialize(location);
				locations.add(new JsonObject().put("type", location.getType())
						.put("location", location(location))
						.put("label", attribute(xml, "label"))
						.put("repositories", repositories(xml))
						.put("resolved", location.isResolved())
						.put("bundleCount", fromLocation == null ? 0 : fromLocation.length)
						.put("status", status(location.getStatus())));
			}
			json.put("locations", locations).put("locationCount", all.length)
					.put("locationsTruncated", all.length > locations.size());
		}
		return json;
	}

	/** A status with its children, which is where a failed location says what it could not reach. */
	static JsonObject status(IStatus status) {
		if (status == null) {
			return null;
		}
		JsonObject json = new JsonObject().put("severity", severity(status.getSeverity()))
				.put("message", status.getMessage());
		if (status.getException() != null) {
			json.put("exception", String.valueOf(status.getException()));
		}
		if (status.isMultiStatus() && status.getChildren().length > 0) {
			JsonArray children = new JsonArray();
			for (IStatus child : status.getChildren()) {
				children.add(status(child));
			}
			json.put("children", children);
		}
		return json;
	}

	static String severity(int severity) {
		return switch (severity) {
		case IStatus.OK -> "OK";
		case IStatus.INFO -> "INFO";
		case IStatus.WARNING -> "WARNING";
		case IStatus.ERROR -> "ERROR";
		case IStatus.CANCEL -> "CANCEL";
		default -> String.valueOf(severity);
		};
	}

	static String memento(ITargetHandle handle) {
		try {
			return handle == null ? null : handle.getMemento();
		} catch (CoreException e) {
			return null;
		}
	}

	/** The path a location reads from, where it has one; a Maven location has none and PDE answers with the temp directory. */
	private static String location(ITargetLocation location) {
		try {
			String path = location.getLocation(false);
			if (path == null) {
				return null;
			}
			return isTemporaryDirectory(path) ? null : path;
		} catch (CoreException | RuntimeException e) {
			return null;
		}
	}

	// compared as paths: java.io.tmpdir's trailing separator and case differ per platform

	private static boolean isTemporaryDirectory(String path) {
		Path candidate = FileLocations.pathOf(path);
		Path temporary = FileLocations.pathOf(System.getProperty("java.io.tmpdir"));
		return candidate != null && temporary != null
				&& candidate.toAbsolutePath().normalize().equals(temporary.toAbsolutePath().normalize());
	}

	/** The location's own XML, which carries what the API does not expose. */
	private static String serialize(ITargetLocation location) {
		try {
			return location.serialize();
		} catch (RuntimeException e) {
			return null;
		}
	}

	private static String attribute(String xml, String name) {
		if (xml == null) {
			return null;
		}
		var matcher = Pattern.compile(name + "=\"([^\"]*)\"").matcher(xml);
		return matcher.find() ? matcher.group(1) : null;
	}

	/** The p2 repositories an installable unit location resolves against, which its path never names. */
	private static JsonArray repositories(String xml) {
		if (xml == null) {
			return null;
		}
		JsonArray urls = new JsonArray();
		var matcher = REPOSITORY_LOCATION.matcher(xml);
		while (matcher.find()) {
			urls.add(matcher.group(1));
		}
		return urls.size() == 0 ? null : urls;
	}
}
