package com.vogella.eclipse.mcp.ui.internal;

import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.ImageData;
import org.eclipse.swt.widgets.Control;

import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reads what a captured image says about itself: blank, unpainted filler, or painted at the wrong scale.
 */
final class CapturePixels {

	private CapturePixels() {
	}

	/** Pixels still carrying the fill colour, which is what no print touched. */
	static int countFiller(ImageData data) {
		int fillerPixel = pixelOf(data.palette, FILLER);
		if (fillerPixel < 0) {
			return 0;
		}
		int count = 0;
		int[] row = new int[data.width];
		for (int y = 0; y < data.height; y++) {
			data.getPixels(0, y, data.width, row, 0);
			for (int x = 0; x < data.width; x++) {
				if (row[x] == fillerPixel) {
					count++;
				}
			}
		}
		return count;
	}

	/** A uniform image is what a silently failing capture produces. */
	static boolean isBlank(ImageData data) {
		int first = data.getPixel(0, 0);
		for (int y = 0; y < data.height; y += Math.max(1, data.height / 50)) {
			for (int x = 0; x < data.width; x += Math.max(1, data.width / 50)) {
				if (data.getPixel(x, y) != first) {
					return false;
				}
			}
		}
		return true;
	}

	/** The pre-print fill and what it was replaced with. */
	record Unpainted(int pixels, int width, int height, org.eclipse.swt.graphics.RGB fill) {

		/** Adds what a piece counted in itself before it was drawn onto the canvas. */
		Unpainted plus(int more) {
			return new Unpainted(pixels + more, width, height, fill);
		}

		double fraction() {
			return width * height == 0 ? 0.0 : Math.round(pixels * 1000.0 / (width * height)) / 10.0;
		}

		/**
		 * How much of the requested area the print actually covered, in words.
		 * <p>
		 * The fraction alone leaves the caller to decide what counts as too much
		 * filler, and a capture that is mostly filler is not evidence about the UI
		 * however honestly it is measured. Saying so is what stops a visual check
		 * from being run against a picture of nothing. The sash and margin areas
		 * between parts account for a few percent on any healthy shell capture,
		 * which is why the quiet case says nothing at all.
		 */
		JsonObject coverage() {
			double painted = Math.round((100.0 - fraction()) * 10.0) / 10.0;
			JsonObject json = new JsonObject().put("paintedFraction", Double.valueOf(painted)); //$NON-NLS-1$
			if (fraction() >= 50.0) {
				return json.put("note", //$NON-NLS-1$
						"The print covered only %s%% of the requested area; the rest was never painted. THIS IMAGE IS NOT EVIDENCE ABOUT THE UI: most of it is filler, so do not read a layout or a theme off it. A widget print leaves this much unpainted when the target was not laid out, was not visible, or was printed at a scale the canvas does not match." //$NON-NLS-1$
								.formatted(Double.valueOf(painted)));
			}
			if (fraction() >= 10.0) {
				return json.put("note", //$NON-NLS-1$
						"The print covered %s%% of the requested area. That is more filler than the sashes and margins between parts account for, so treat anything in the unpainted regions as absent from the capture rather than absent from the UI." //$NON-NLS-1$
								.formatted(Double.valueOf(painted)));
			}
			return json;
		}

		String fillDescription() {
			return "%d,%d,%d (the widget's background colour)".formatted(Integer.valueOf(fill().red), //$NON-NLS-1$
					Integer.valueOf(fill().green), Integer.valueOf(fill().blue));
		}
	}

	/**
	 * Whether the paint covered the image it was given, or only a corner of it.
	 * <p>
	 * A print that lands at half the scale of its buffer fills the top left
	 * quarter and leaves the rest as it was filled, which the metadata cannot
	 * show: the sizes agree with each other and only the pixels disagree. Sampling
	 * the far corner catches it, and it has to happen before the filler is
	 * replaced, or the evidence is gone.
	 *
	 * @return the warning, or {@code null} when the far corner holds real content
	 */
	static String paintCoverageWarning(ImageData data) {
		int fillerPixel = pixelOf(data.palette, FILLER);
		if (fillerPixel < 0 || data.width < 8 || data.height < 8) {
			return null;
		}
		int sampled = 0;
		int filler = 0;
		// the bottom right eighth: far enough from the middle that a real widget
		// tree covers it, small enough to stay cheap on a 5000 pixel wide capture
		for (int y = data.height * 7 / 8; y < data.height; y += 4) {
			for (int x = data.width * 7 / 8; x < data.width; x += 4) {
				sampled++;
				if (data.getPixel(x, y) == fillerPixel) {
					filler++;
				}
			}
		}
		if (sampled == 0 || filler < sampled) {
			return null;
		}
		return "The far corner of this capture is entirely unpainted while the answer claims the whole area, which means the widget print landed at a different scale than the image it was given: the picture holds the top left part of the widget, enlarged, and the rest is filler. The filler was NOT replaced here, so the image shows the problem rather than hiding it. Known to happen after the window has been resized; a restart of the IDE clears it."; //$NON-NLS-1$
	}

	static final org.eclipse.swt.graphics.RGB FILLER = new org.eclipse.swt.graphics.RGB(255, 0, 255);

	/**
	 * Replaces the pixels the print left untouched with the widget's background
	 * colour, in the data already fetched at the capture zoom.
	 * <p>
	 * The magenta stays in the image while it is being judged: a uniform one means
	 * nothing painted at all. Only afterwards is it swapped out, so the picture a
	 * human reads is not screaming pink between the parts while the count still
	 * says exactly how much of it was never painted.
	 *
	 * @return {@code null} when either colour cannot be named in this palette,
	 *         which leaves the image as printed
	 */
	static Unpainted replaceFiller(ImageData data, Control painted) {
		org.eclipse.swt.graphics.PaletteData palette = data.palette;
		int fillerPixel = pixelOf(palette, FILLER);
		if (fillerPixel < 0) {
			return null;
		}
		org.eclipse.swt.graphics.RGB background = painted.getBackground() == null ? null
				: painted.getBackground().getRGB();
		if (background == null) {
			background = painted.getDisplay().getSystemColor(SWT.COLOR_WIDGET_BACKGROUND).getRGB();
		}
		int backgroundPixel = pixelOf(palette, background);
		if (backgroundPixel < 0 || backgroundPixel == fillerPixel) {
			return null;
		}
		int count = 0;
		int[] row = new int[data.width];
		for (int y = 0; y < data.height; y++) {
			data.getPixels(0, y, data.width, row, 0);
			boolean touched = false;
			for (int x = 0; x < data.width; x++) {
				if (row[x] == fillerPixel) {
					row[x] = backgroundPixel;
					count++;
					touched = true;
				}
			}
			if (touched) {
				data.setPixels(0, y, data.width, row, 0);
			}
		}
		return new Unpainted(count, data.width, data.height, background);
	}

	/** The palette value for a colour, or -1 when the palette cannot name it. */
	static int pixelOf(org.eclipse.swt.graphics.PaletteData palette, org.eclipse.swt.graphics.RGB rgb) {
		if (palette.isDirect) {
			return palette.getPixel(rgb);
		}
		org.eclipse.swt.graphics.RGB[] colors = palette.colors;
		if (colors == null) {
			return -1;
		}
		for (int i = 0; i < colors.length; i++) {
			if (rgb.equals(colors[i])) {
				return i;
			}
		}
		return -1;
	}
}
