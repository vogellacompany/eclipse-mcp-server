package com.vogella.eclipse.mcp.ai.internal;

import org.eclipse.jface.resource.ImageDescriptor;
import org.eclipse.jface.resource.ResourceLocator;

/**
 * The icons of this bundle.
 */
final class Images {

	static final String NEW_SESSION = "icons/new_session.svg";
	static final String SIDEBAR = "icons/sidebar.svg";
	static final String SEARCH = "icons/search.svg";
	static final String STATUS_BUSY = "icons/status_busy.svg";
	static final String STATUS_IDLE = "icons/status_idle.svg";
	static final String STATUS_WAITING = "icons/status_waiting.svg";
	static final String STATUS_ENDED = "icons/status_ended.svg";
	static final String FOLDER = "icons/folder.svg";
	static final String FOLDER_DARK = "icons/folder_dark.svg";

	private Images() {
	}

	static ImageDescriptor descriptor(String path) {
		return ResourceLocator.imageDescriptorFromBundle(Images.class, path).orElseThrow();
	}
}
