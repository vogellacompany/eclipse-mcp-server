package com.vogella.eclipse.mcp.debug.internal;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunchManager;
import org.osgi.framework.Bundle;
import org.osgi.framework.FrameworkUtil;

import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * A saved launch configuration whose type no installed plug-in contributes, which the launch
 * manager leaves out of its list.
 */
record MissingType(String name, String typeId, String location, boolean inProject) {

	private static final Pattern TYPE = Pattern.compile("<launchConfiguration[^>]*?\\btype=\"([^\"]+)\"");

	JsonObject json() {
		JsonObject json = new JsonObject().put("name", name)
				.put("launchable", Boolean.FALSE)
				.put("missingType", typeId)
				.put("storage", inProject ? "project file" : "workspace metadata")
				.put(inProject ? "file" : "path", location);
		Bundle bundle = contributor(typeId);
		if (bundle != null) {
			json.put("nearestBundle", bundle.getSymbolicName()).put("nearestBundleState", stateName(bundle.getState()));
		}
		return json;
	}

	/** Every .launch file in open projects and the workspace store whose type the manager does not know. */
	static List<MissingType> scan(ILaunchManager manager) {
		List<MissingType> found = new ArrayList<>();
		for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
			if (!project.isAccessible()) {
				continue;
			}
			try {
				project.accept(resource -> {
					if (resource instanceof IFile file && "launch".equals(file.getFileExtension())) {
						String type = typeOf(file);
						if (type != null && manager.getLaunchConfigurationType(type) == null) {
							found.add(new MissingType(base(file.getName()), type, file.getFullPath().toString(), true));
						}
						return false;
					}
					return !resource.isDerived();
				});
			} catch (CoreException e) {
				// an unreadable project has nothing to list
			}
		}
		File store = DebugPlugin.getDefault().getStateLocation().append(".launches").toFile();
		File[] files = store.listFiles((dir, fileName) -> fileName.endsWith(".launch"));
		if (files != null) {
			for (File file : files) {
				try {
					Matcher matcher = TYPE.matcher(new String(java.nio.file.Files.readAllBytes(file.toPath()),
							StandardCharsets.UTF_8));
					if (matcher.find() && manager.getLaunchConfigurationType(matcher.group(1)) == null) {
						found.add(new MissingType(base(file.getName()), matcher.group(1), file.getAbsolutePath(), false));
					}
				} catch (java.io.IOException e) {
					// an unreadable file is not a configuration anybody can launch either
				}
			}
		}
		return found;
	}

	private static String base(String fileName) {
		return fileName.substring(0, fileName.length() - ".launch".length());
	}

	private static String typeOf(IFile file) {
		try (InputStream in = file.getContents()) {
			Matcher matcher = TYPE.matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
			return matcher.find() ? matcher.group(1) : null;
		} catch (CoreException | java.io.IOException e) {
			return null;
		}
	}

	/** A guess, not evidence: the installed bundle whose symbolic name is the longest prefix of the type id. */
	private static Bundle contributor(String id) {
		Bundle bundle = FrameworkUtil.getBundle(MissingType.class);
		if (bundle == null || bundle.getBundleContext() == null) {
			return null;
		}
		Bundle best = null;
		for (Bundle candidate : bundle.getBundleContext().getBundles()) {
			String symbolic = candidate.getSymbolicName();
			if (symbolic != null && id.startsWith(symbolic + ".")
					&& (best == null || symbolic.length() > best.getSymbolicName().length())) {
				best = candidate;
			}
		}
		return best;
	}

	private static String stateName(int state) {
		return switch (state) {
		case Bundle.INSTALLED -> "installed";
		case Bundle.RESOLVED -> "resolved";
		case Bundle.STARTING -> "starting";
		case Bundle.ACTIVE -> "active";
		default -> "other";
		};
	}
}
