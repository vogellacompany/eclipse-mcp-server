package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;

import org.eclipse.swt.graphics.ImageData;
import org.eclipse.swt.graphics.ImageLoader;
import org.eclipse.swt.graphics.PaletteData;
import org.eclipse.swt.graphics.RGB;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.ui.internal.Png;

/**
 * Every screenshot goes through this encoder, so a channel in the wrong place
 * would turn every capture a client looks at into the wrong colours.
 */
class PngTest {

	@Test
	void directPalettesOfEveryByteOrderReadBackAsTheyWere() {
		// GTK captures RGB, Windows and macOS BGR, some with 32 bits per pixel
		assertRoundTrip(image(24, new PaletteData(0xFF0000, 0xFF00, 0xFF)));
		assertRoundTrip(image(24, new PaletteData(0xFF, 0xFF00, 0xFF0000)));
		assertRoundTrip(image(32, new PaletteData(0xFF00, 0xFF0000, 0xFF000000)));
		assertRoundTrip(image(32, new PaletteData(0xFF0000, 0xFF00, 0xFF)));
	}

	@Test
	void indexedImagesStillEncode() {
		PaletteData palette = new PaletteData(new RGB(0, 0, 0), new RGB(255, 0, 0), new RGB(0, 0, 255));
		ImageData indexed = new ImageData(7, 5, 8, palette);
		for (int y = 0; y < 5; y++) {
			for (int x = 0; x < 7; x++) {
				indexed.setPixel(x, y, (x + y) % 3);
			}
		}
		assertRoundTrip(indexed);
	}

	private static ImageData image(int depth, PaletteData palette) {
		ImageData data = new ImageData(37, 11, depth, palette);
		for (int y = 0; y < data.height; y++) {
			for (int x = 0; x < data.width; x++) {
				data.setPixel(x, y, palette.getPixel(new RGB(x * 7 % 256, y * 23 % 256, (x * y) % 256)));
			}
		}
		return data;
	}

	private static void assertRoundTrip(ImageData original) {
		ImageData read = new ImageLoader().load(new ByteArrayInputStream(Png.encode(original)))[0];
		assertEquals(original.width, read.width);
		assertEquals(original.height, read.height);
		for (int y = 0; y < original.height; y++) {
			for (int x = 0; x < original.width; x++) {
				assertEquals(original.palette.getRGB(original.getPixel(x, y)), read.palette.getRGB(read.getPixel(x, y)),
						"pixel " + x + "," + y);
			}
		}
	}
}
