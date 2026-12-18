package com.vogella.eclipse.mcp.ui.internal;

import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Monitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reports the DPI and scaling state of the running IDE.
 */
public final class DisplayInfoTool implements IMcpTool {

	private static final long UI_TIMEOUT_SECONDS = 10;

	/** The environment variables that decide GTK's own scaling, before SWT sees it. */
	private static final String[] SCALING_ENVIRONMENT = { "GDK_SCALE", "GDK_DPI_SCALE", "GDK_BACKEND",
			"WAYLAND_DISPLAY", "XDG_SESSION_TYPE", "DISPLAY" };

	/** The properties that override what the window system reported. */
	private static final String[] SCALING_PROPERTIES = { "swt.autoScale", "swt.autoScale.method",
			"swt.autoScale.updateOnRuntime" };

	@Override
	public String getName() {
		return "eclipse_get_display_info";
	}

	@Override
	public String getDescription() {
		return "Reports the IDE's DPI and scaling state: deviceZoom, native zoom, swt.autoScale (customAutoScale tells whether it was set), DPI, monitors, SWT and GTK versions and display environment variables. Read-only. Use deviceZoom, not a screenshot's zoom, to check that scaling took effect.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {},
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		if (!Workbenches.running()) {
			return McpToolResult.error("There is no running workbench.");
		}
		Display display = Workbenches.display();
		return UiThread.call(UI_TIMEOUT_SECONDS, () -> describe(display));
	}

	private static JsonObject describe(Display display) {
		JsonObject json = new JsonObject();
		json.put("deviceZoom", DisplayScaling.deviceZoom())
				.put("nativeDeviceZoom", DisplayScaling.nativeDeviceZoom())
				.put("effectiveAutoScaleValue", DisplayScaling.effectiveAutoScaleValue())
				.put("customAutoScale", DisplayScaling.customAutoScale());
		Point dpi = display.getDPI();
		json.put("dpi", new JsonObject().put("x", Integer.valueOf(dpi.x)).put("y", Integer.valueOf(dpi.y)));
		json.put("monitors", monitors(display));
		json.put("platform", SWT.getPlatform())
				.put("swtVersion", Integer.valueOf(SWT.getVersion()))
				.put("gtkVersion", DisplayScaling.gtkVersion());
		JsonObject environment = new JsonObject();
		for (String name : SCALING_ENVIRONMENT) {
			environment.put(name, System.getenv(name));
		}
		json.put("environment", environment);
		JsonObject properties = new JsonObject();
		for (String name : SCALING_PROPERTIES) {
			properties.put(name, System.getProperty(name));
		}
		json.put("systemProperties", properties);
		addNotes(json);
		return json;
	}

	private static JsonArray monitors(Display display) {
		JsonArray array = new JsonArray();
		Monitor primary = display.getPrimaryMonitor();
		Monitor[] all = display.getMonitors();
		for (int i = 0; i < all.length; i++) {
			Monitor candidate = all[i];
			array.add(new JsonObject().put("index", Integer.valueOf(i))
					.put("bounds", Bounds.describe(candidate.getBounds()))
					.put("clientArea", Bounds.describe(candidate.getClientArea()))
					.put("zoom", Integer.valueOf(candidate.getZoom()))
					.put("primary", Boolean.valueOf(candidate.equals(primary))));
		}
		return array;
	}

	/**
	 * Says what the numbers mean where reading them wrongly is the usual mistake.
	 * <p>
	 * A scaling override that was set and had no effect looks exactly like one
	 * that worked, unless something points at the pair of numbers that disagree.
	 */
	private static void addNotes(JsonObject json) {
		Integer device = DisplayScaling.deviceZoom();
		Integer nativeZoom = DisplayScaling.nativeDeviceZoom();
		Boolean custom = DisplayScaling.customAutoScale();
		if (device == null) {
			json.put("scalingNote",
					"SWT's internal DPIUtil could not be reached on this IDE, so deviceZoom is unknown and only the monitor zooms and the environment below are evidence about scaling.");
			return;
		}
		if (Boolean.TRUE.equals(custom) && nativeZoom != null && !device.equals(nativeZoom)) {
			json.put("scalingNote",
					"swt.autoScale is set and deviceZoom (%d) differs from what the window system reported (%d), so the override is in force and is pinning the zoom. Anything the display underneath does is hidden while it is set."
							.formatted(device, nativeZoom));
			return;
		}
		if (Boolean.FALSE.equals(custom)) {
			json.put("scalingNote",
					"swt.autoScale was not set, so deviceZoom (%d) is what the window system reported. On GTK this is what GDK_SCALE moves; swt.autoScale on its own rescales images without changing the layout."
							.formatted(device));
		}
	}
}
