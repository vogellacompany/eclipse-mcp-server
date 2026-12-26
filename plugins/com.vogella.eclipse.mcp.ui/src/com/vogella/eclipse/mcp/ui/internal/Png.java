package com.vogella.eclipse.mcp.ui.internal;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.ImageData;
import org.eclipse.swt.graphics.ImageLoader;
import org.eclipse.swt.graphics.PaletteData;

/**
 * Encodes captures as PNG through the JDK's native zlib.
 * <p>
 * SWT's own encoder deflates in Java and takes about two and a half times as long on a full HD
 * capture, which is most of a screenshot call and limits a screencast's frame rate. A capture is
 * opaque true colour, written as 8 bit RGB rows with the Sub filter at the fastest level, which for
 * text and flat UI also comes out smaller than SWT's file. Anything else, indexed or with
 * transparency, still goes through SWT.
 */
public final class Png {

	private static final byte[] SIGNATURE = { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n' };

	private static final int COLOR_TYPE_RGB = 2;

	private static final int FILTER_SUB = 1;

	private Png() {
	}

	/** The image as a PNG file. */
	public static byte[] encode(ImageData data) {
		if (!data.palette.isDirect || data.alphaData != null || data.maskData != null
				|| data.transparentPixel != -1 || data.alpha != -1 && data.alpha != 255) {
			ImageLoader loader = new ImageLoader();
			loader.data = new ImageData[] { data };
			ByteArrayOutputStream bytes = new ByteArrayOutputStream();
			loader.save(bytes, SWT.IMAGE_PNG);
			return bytes.toByteArray();
		}
		try {
			return encodeRgb(data);
		} catch (IOException e) {
			// only ever written to memory
			throw new UncheckedIOException(e);
		}
	}

	private static byte[] encodeRgb(ImageData data) throws IOException {
		int width = data.width;
		int height = data.height;
		ByteArrayOutputStream compressed = new ByteArrayOutputStream(width * height / 2 + 1024);
		Deflater deflater = new Deflater(Deflater.BEST_SPEED);
		try (DeflaterOutputStream zlib = new DeflaterOutputStream(compressed, deflater, 64 * 1024)) {
			PaletteData palette = data.palette;
			int[] pixels = new int[width];
			byte[] row = new byte[1 + width * 3];
			row[0] = FILTER_SUB;
			for (int y = 0; y < height; y++) {
				data.getPixels(0, y, width, pixels, 0);
				int red = 0;
				int green = 0;
				int blue = 0;
				for (int x = 0, at = 1; x < width; x++) {
					int pixel = pixels[x];
					int r = shift(pixel & palette.redMask, palette.redShift);
					int g = shift(pixel & palette.greenMask, palette.greenShift);
					int b = shift(pixel & palette.blueMask, palette.blueShift);
					row[at++] = (byte) (r - red);
					row[at++] = (byte) (g - green);
					row[at++] = (byte) (b - blue);
					red = r;
					green = g;
					blue = b;
				}
				zlib.write(row);
			}
		} finally {
			deflater.end();
		}
		ByteArrayOutputStream header = new ByteArrayOutputStream(13);
		try (DataOutputStream out = new DataOutputStream(header)) {
			out.writeInt(width);
			out.writeInt(height);
			out.writeByte(8);
			out.writeByte(COLOR_TYPE_RGB);
			out.writeByte(0);
			out.writeByte(0);
			out.writeByte(0);
		}
		ByteArrayOutputStream file = new ByteArrayOutputStream(compressed.size() + 64);
		file.write(SIGNATURE);
		chunk(file, "IHDR", header.toByteArray());
		chunk(file, "IDAT", compressed.toByteArray());
		chunk(file, "IEND", new byte[0]);
		return file.toByteArray();
	}

	/** Moves a masked channel to the low byte, as {@link PaletteData#getRGB} does. */
	private static int shift(int value, int shift) {
		return shift < 0 ? value >>> -shift : value << shift;
	}

	private static void chunk(ByteArrayOutputStream file, String type, byte[] body) throws IOException {
		byte[] name = type.getBytes(StandardCharsets.US_ASCII);
		CRC32 crc = new CRC32();
		crc.update(name);
		crc.update(body);
		DataOutputStream out = new DataOutputStream(file);
		out.writeInt(body.length);
		out.write(name);
		out.write(body);
		out.writeInt((int) crc.getValue());
	}
}
