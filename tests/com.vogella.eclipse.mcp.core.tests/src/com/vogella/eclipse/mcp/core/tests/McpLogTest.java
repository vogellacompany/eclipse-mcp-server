package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.eclipse.core.runtime.ILogListener;
import org.eclipse.core.runtime.Platform;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.core.McpLog;

class McpLogTest {

	@Test
	void quietDropsTheInformationalEntries() {
		List<String> logged = new CopyOnWriteArrayList<>();
		ILogListener listener = (status, plugin) -> {
			String message = status.getMessage();
			if (message != null && message.startsWith("McpLogTest ")) { //$NON-NLS-1$
				logged.add(message);
			}
		};
		Platform.addLogListener(listener);
		String previous = System.getProperty(McpLog.QUIET);
		try {
			System.setProperty(McpLog.QUIET, "true"); //$NON-NLS-1$
			McpLog.info(McpLogTest.class, "McpLogTest quiet entry"); //$NON-NLS-1$
			System.setProperty(McpLog.QUIET, "false"); //$NON-NLS-1$
			McpLog.info(McpLogTest.class, "McpLogTest loud entry"); //$NON-NLS-1$
		} finally {
			Platform.removeLogListener(listener);
			if (previous == null) {
				System.clearProperty(McpLog.QUIET);
			} else {
				System.setProperty(McpLog.QUIET, previous);
			}
		}
		assertEquals(List.of("McpLogTest loud entry"), logged); //$NON-NLS-1$
	}
}
