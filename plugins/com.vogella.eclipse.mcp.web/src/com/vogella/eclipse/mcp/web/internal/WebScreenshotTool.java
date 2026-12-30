package com.vogella.eclipse.mcp.web.internal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Captures the open web page, the whole page or one element of it as a PNG.
 */
public final class WebScreenshotTool implements IMcpTool {

	/** Chromium refuses captures much taller than this, and a model gains nothing from them. */
	private static final double MAX_FULL_PAGE_HEIGHT = 16_384;

	/** The widest capture. */
	private static final double MAX_WIDTH = 8_192;

	/** The most pixels of one capture, so a page both wide and long cannot fill the IDE's heap with one image. */
	private static final double MAX_PIXELS = 8_192 * 2_048;

	/** The tallest capture at that width: the height limit, lowered for a wide capture to stay within the pixels. */
	private static double maxHeight(double width) {
		return Math.min(MAX_FULL_PAGE_HEIGHT, Math.floor(MAX_PIXELS / Math.max(1, width)));
	}

	@Override
	public String getName() {
		return "eclipse_web_screenshot";
	}

	@Override
	public String getDescription() {
		return "Captures the open web page as PNG: viewport, fullPage, or one element by ref, selector or role and name (scrolls to it). Attaches the picture, or with outputPath WRITES it to that file, replacing one that exists.";
	}

	@Override
	public String getInputSchema() {
		return inputSchema("");
	}

	/** The schema with more members of {@code properties}, each followed by a comma, for a tool that builds on this one. */
	static String inputSchema(String extraProperties) {
		return """
				{
				  "type": "object",
				  "properties": {
				%s,
				%s    "fullPage": {"type":"boolean","default":false,"description":"Whole page; very large pages are cut (cutAtHeight, cutAtWidth)."},
				    "outputPath": {"type":"string","description":"Absolute file to write the PNG to instead of attaching it."}
				  },
				  "additionalProperties": false
				}""".formatted(WebPage.TARGET_PROPERTIES.indent(4).stripTrailing(), extraProperties);
	}

	/**
	 * Draws onto a capture before it is answered, for a tool that builds on this one. {@code originX} and
	 * {@code originY} are the document coordinates, in CSS pixels, of the image's top left pixel; {@code width} and
	 * {@code height} are the size the capture covers in CSS pixels. Runs while the page is held, so what it asks the
	 * page is what was captured.
	 */
	@FunctionalInterface
	interface Marker {

		byte[] mark(WebBrowser browser, byte[] png, double originX, double originY, double width, double height,
				JsonObject answer) throws IOException;
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		return WebPage.exclusive(() -> run(arguments, null));
	}

	static McpToolResult run(Map<String, Object> arguments, Marker marker) {
		ToolArguments args = ToolArguments.of(arguments);
		WebBrowser browser = WebBrowser.current();
		if (browser == null) {
			return McpToolResult.error(WebPage.NO_PAGE);
		}
		String outputPath = args.getString("outputPath");
		if (outputPath != null && !Path.of(outputPath).isAbsolute()) {
			return McpToolResult.error("outputPath must be absolute, not " + outputPath + ".");
		}
		try {
			JsonObject params = new JsonObject().put("format", "png");
			double originX = 0;
			double originY = 0;
			double sizeX;
			double sizeY;
			JsonObject answer = browser.describe();
			boolean element = args.has("ref") || args.has("selector") || args.has("role") || args.has("name");
			if (element) {
				WebPage.Target target = WebPage.locate(browser, args, true);
				if (target.error() != null) {
					return WebPage.refused(target.error());
				}
				double left = target.x() - target.width() / 2 + target.scrollX();
				double top = target.y() - target.height() / 2 + target.scrollY();
				double wide = Math.min(target.width(), MAX_WIDTH);
				double captured = Math.min(target.height(), maxHeight(wide));
				originX = left;
				originY = top;
				params.put("clip", clip(left, top, wide, captured));
				params.put("captureBeyondViewport", Boolean.TRUE);
				answer.put("element", target.tag());
				if (target.matches() > 1) {
					answer.put("matches", Integer.valueOf(target.matches()));
				}
				size(answer, wide, captured);
				sizeX = wide;
				sizeY = captured;
				if (captured < target.height()) {
					answer.put("cutAtHeight", Double.valueOf(captured)).put("elementHeight", Double.valueOf(target.height()));
				}
				if (wide < target.width()) {
					answer.put("cutAtWidth", Double.valueOf(wide)).put("elementWidth", Double.valueOf(target.width()));
				}
			} else if (args.getBoolean("fullPage", false)) {
				Map<String, Object> metrics = browser.send("Page.getLayoutMetrics", null);
				// contentSize is the older name of the same value
				Map<?, ?> content = metrics.get("cssContentSize") instanceof Map<?, ?> map ? map
						: metrics.get("contentSize") instanceof Map<?, ?> old ? old : Map.of();
				if (content.isEmpty()) {
					return WebPage.refused("The browser did not report the size of the page, so a full-page capture is not possible; capture the viewport instead.");
				}
				double width = WebPage.number(content.get("width"));
				double height = WebPage.number(content.get("height"));
				double wide = Math.min(width, MAX_WIDTH);
				double captured = Math.min(height, maxHeight(wide));
				params.put("clip", clip(0, 0, wide, captured));
				params.put("captureBeyondViewport", Boolean.TRUE);
				size(answer, wide, captured);
				sizeX = wide;
				sizeY = captured;
				if (captured < height) {
					answer.put("cutAtHeight", Double.valueOf(captured)).put("pageHeight", Double.valueOf(height));
				}
				if (wide < width) {
					answer.put("cutAtWidth", Double.valueOf(wide)).put("pageWidth", Double.valueOf(width));
				}
			} else {
				Object viewport = browser.evaluate(
						"JSON.stringify({width: innerWidth, height: innerHeight, x: scrollX, y: scrollY})");
				Map<String, Object> view = WebPage.parse(viewport);
				double width = WebPage.number(view.get("width"));
				double height = WebPage.number(view.get("height"));
				// a clip at scale 1, so a window on a HiDPI display answers the CSS pixels the answer reports
				originX = WebPage.number(view.get("x"));
				originY = WebPage.number(view.get("y"));
				params.put("clip", clip(originX, originY, width, height));
				size(answer, width, height);
				sizeX = width;
				sizeY = height;
			}
			if (element) {
				answer.put("hiddenOverlays", Long.valueOf(Math.round(WebPage.number(browser.evaluate(PageScripts.HIDE_OVERLAYS)))));
			}
			Map<String, Object> shot;
			byte[] image = null;
			try {
				shot = browser.send("Page.captureScreenshot", params);
				if (marker != null && shot.get("data") instanceof String data) {
					image = marker.mark(browser, Base64.getDecoder().decode(data), originX, originY, sizeX, sizeY,
							answer);
				}
			} finally {
				if (element) {
					try {
						browser.evaluate(PageScripts.RESTORE_OVERLAYS);
					} catch (IOException e) {
						// the capture is still good; say the page may keep its overlays hidden rather than fail
						answer.put("overlaysRestored", Boolean.FALSE);
					}
				}
			}
			if (!(shot.get("data") instanceof String data)) {
				return WebPage.refused("The browser answered no image.");
			}
			WebPage.addDialogs(browser, answer);
			byte[] png = image != null ? image : Base64.getDecoder().decode(data);
			if (outputPath != null) {
				try {
					Files.write(Path.of(outputPath), png);
				} catch (IOException e) {
					return McpToolResult.error("Could not write " + outputPath + ": " + e);
				}
				return McpToolResult.of(answer.put("path", outputPath).toString());
			}
			return McpToolResult.of(answer.toString()).withImage(png, "image/png");
		} catch (IOException e) {
			return WebPage.failure(e);
		}
	}

	private static JsonObject clip(double x, double y, double width, double height) {
		return new JsonObject().put("x", Double.valueOf(x)).put("y", Double.valueOf(y))
				.put("width", Double.valueOf(Math.max(1, width))).put("height", Double.valueOf(Math.max(1, height)))
				.put("scale", Integer.valueOf(1));
	}

	private static void size(JsonObject answer, double width, double height) {
		answer.put("width", Long.valueOf(Math.round(width))).put("height", Long.valueOf(Math.round(height)));
	}
}
