package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Image;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.graphics.RGB;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;

import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;
import com.vogella.eclipse.mcp.ui.internal.ScreenshotTools.Capture;

/**
 * Stands in for a screen read of the display that returned nothing, by painting this IDE's visible shells onto a
 * display sized canvas.
 */
public final class DisplayComposition {

	static final String METHOD = "composedShells"; //$NON-NLS-1$

	static final String NOTE = "Reading the screen returned one colour, as under a Wayland compositor, so this image is composed from the widgets of this IDE's visible windows, painted where SWT places them on a grey ground. ONLY THIS IDE'S WINDOWS ARE IN IT: no other application, panel or desktop, and no window decorations, menu bars or native popups. Native Wayland does not tell a window where it is, so positions and stacking there can differ from the screen."; //$NON-NLS-1$

	private static final RGB GROUND = new RGB(128, 128, 128);

	/** The painted canvas, the zoom it was painted at and the windows in it. */
	record Result(Image image, int zoom, JsonArray windows) {
	}

	private DisplayComposition() {
	}

	/** The composed display, or null when no visible window painted anything. */
	static Result paint(Display display, Rectangle area, Consumer<Shell> beforePaint) {
		List<Shell> shells = stackingOrder(Arrays.stream(display.getShells())
				.filter(shell -> shell.isVisible() && !shell.getMinimized() && shell.getBounds().intersects(area))
				.toList(), shell -> shell.getParent() instanceof Shell parent ? parent : null, display.getActiveShell());
		if (shells.isEmpty()) {
			return null;
		}
		shells.forEach(beforePaint);
		int zoom = DeviceScale.zoomOf(shells.get(0));
		JsonArray windows = new JsonArray();
		boolean[] painted = { false };
		Image image = DeviceScale.paint(display, area.width, area.height, zoom, (gc, width, height) -> {
			gc.setBackground(new org.eclipse.swt.graphics.Color(GROUND));
			gc.fillRectangle(0, 0, width, height);
			for (Shell shell : shells) {
				Point origin = display.map(shell, null, 0, 0);
				origin.x -= area.x;
				origin.y -= area.y;
				Rectangle client = shell.getClientArea();
				gc.setBackground(shell.getBackground());
				gc.fillRectangle(origin.x + client.x, origin.y + client.y, client.width, client.height);
				for (Capture.Paintable child : Capture.paintablesOf(shell)) {
					Rectangle at = new Rectangle(origin.x + child.at().x, origin.y + child.at().y, child.at().width,
							child.at().height);
					int unpainted = new Capture.Paintable(child.control(), at).print(gc, zoom);
					painted[0] |= unpainted < DeviceScale.pixels(at.width, zoom) * DeviceScale.pixels(at.height, zoom);
				}
				windows.add(new JsonObject().put("title", shell.getText()) //$NON-NLS-1$
						.put("bounds", Bounds.describe(shell.getBounds()))); //$NON-NLS-1$
			}
		});
		if (!painted[0]) {
			image.dispose();
			return null;
		}
		return new Result(image, zoom, windows);
	}

	/** Bottom first: every window after its parent, the active one last among its peers. */
	public static <T> List<T> stackingOrder(List<T> windows, UnaryOperator<T> parent, T active) {
		List<T> ordered = new ArrayList<>(windows);
		ordered.sort(Comparator.<T>comparingInt(window -> depth(window, parent))
				.thenComparing(window -> window.equals(active)));
		return ordered;
	}

	private static <T> int depth(T window, UnaryOperator<T> parent) {
		int depth = 0;
		for (T up = parent.apply(window); up != null; up = parent.apply(up)) {
			depth++;
		}
		return depth;
	}
}
