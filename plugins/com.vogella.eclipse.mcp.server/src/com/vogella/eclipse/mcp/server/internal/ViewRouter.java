package com.vogella.eclipse.mcp.server.internal;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** Sends a request to the {@link ProtocolRouter} of the view its URL asks for. */
public final class ViewRouter extends HttpServlet {

	private static final long serialVersionUID = 1L;

	/** Finds or builds the router of a view, or answers {@code null} when there are too many views. */
	public interface Views {
		ProtocolRouter routerFor(ViewSelection selection) throws ServletException;
	}

	private final transient Views views;

	private final transient Supplier<ViewSelection> defaults;

	private final transient List<ProtocolRouter> started = new CopyOnWriteArrayList<>();

	public ViewRouter(Views views, Supplier<ViewSelection> defaults) {
		this.views = views;
		this.defaults = defaults;
	}

	@Override
	protected void service(HttpServletRequest request, HttpServletResponse response)
			throws ServletException, IOException {
		ProtocolRouter router = views.routerFor(ViewSelection.of(request, defaults.get()));
		if (router == null) {
			response.sendError(HttpServletResponse.SC_BAD_REQUEST,
					"Too many different endpoint variants are in use; reuse the URL of an earlier one."); //$NON-NLS-1$
			return;
		}
		if (!started.contains(router)) {
			synchronized (started) {
				if (!started.contains(router)) {
					router.init(getServletConfig());
					started.add(router);
				}
			}
		}
		router.service(request, response);
	}

	@Override
	public void destroy() {
		started.forEach(ProtocolRouter::destroy);
		started.clear();
		super.destroy();
	}
}
