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
			if (message != null && message.startsWith("McpLogTest ")) {
				logged.add(message);
			}
		};
		Platform.addLogListener(listener);
		String previous = System.getProperty(McpLog.QUIET);
		try {
			System.setProperty(McpLog.QUIET, "true");
			McpLog.info(McpLogTest.class, "McpLogTest quiet entry");
			System.setProperty(McpLog.QUIET, "false");
			McpLog.info(McpLogTest.class, "McpLogTest loud entry");
		} finally {
			Platform.removeLogListener(listener);
			if (previous == null) {
				System.clearProperty(McpLog.QUIET);
			} else {
				System.setProperty(McpLog.QUIET, previous);
			}
		}
		assertEquals(List.of("McpLogTest loud entry"), logged);
	}
}
