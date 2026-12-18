package com.vogella.eclipse.mcp.ui.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;

import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.IJobChangeEvent;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.core.runtime.jobs.JobChangeAdapter;
import org.eclipse.core.runtime.preferences.DefaultScope;
import org.eclipse.core.runtime.preferences.IEclipsePreferences;
import org.eclipse.core.runtime.preferences.InstanceScope;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.preference.BooleanFieldEditor;
import org.eclipse.jface.preference.FieldEditorPreferencePage;
import org.eclipse.jface.preference.IPreferenceStore;
import org.eclipse.jface.preference.IntegerFieldEditor;
import org.eclipse.jface.preference.StringFieldEditor;
import org.eclipse.swt.SWT;
import org.eclipse.swt.dnd.Clipboard;
import org.eclipse.swt.dnd.TextTransfer;
import org.eclipse.swt.dnd.Transfer;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Group;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;
import org.eclipse.ui.IWorkbench;
import org.eclipse.ui.IWorkbenchPreferencePage;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.preferences.ScopedPreferenceStore;
import org.osgi.service.prefs.BackingStoreException;

import com.vogella.eclipse.mcp.core.McpToolRegistry;
import com.vogella.eclipse.mcp.server.McpEndpoint;
import com.vogella.eclipse.mcp.server.McpPreferences;
import com.vogella.eclipse.mcp.server.McpServerException;
import com.vogella.eclipse.mcp.server.McpServerLifecycle;
import com.vogella.eclipse.mcp.server.McpServerService;

/**
 * Lets the user enable the MCP server, pick the port, and copy the endpoint a client
 * has to be configured with.
 */
public class McpPreferencePage extends FieldEditorPreferencePage implements IWorkbenchPreferencePage {

	private static final int FIELD_WIDTH_HINT = 320;

	private static final String COPY_BUTTON = "copyButton";

	private final List<Button> copyButtons = new ArrayList<>();

	private IntegerFieldEditor portField;

	private StringFieldEditor addressField;

	private boolean addressOverridden;

	private final List<Button> toolSetButtons = new ArrayList<>();

	private static IPreferenceStore serverPreferences;

	private Label status;

	private Text url;

	private Text token;

	private Button tokenCopy;

	public McpPreferencePage() {
		super(GRID);
	}

	@Override
	public void init(IWorkbench workbench) {
		setPreferenceStore(serverPreferenceStore());
		setDescription(
				"Exposes information about this IDE to MCP clients over HTTP, on the loopback interface unless another listen address is set. Most tools only read; a few format a file, run a build, open and close projects or change plug-in and IDE settings.");
	}

	/** The store for the server bundle's preference node, with the defaults applied. */
	private static synchronized IPreferenceStore serverPreferenceStore() {
		if (serverPreferences != null) {
			return serverPreferences;
		}
		IEclipsePreferences defaults = DefaultScope.INSTANCE.getNode(McpPreferences.QUALIFIER);
		defaults.putBoolean(McpPreferences.KEY_ENABLED, McpPreferences.DEFAULT_ENABLED);
		defaults.putInt(McpPreferences.KEY_PORT, McpPreferences.DEFAULT_PORT);
		defaults.put(McpPreferences.KEY_BIND_ADDRESS, McpPreferences.DEFAULT_BIND_ADDRESS);
		defaults.putInt(McpPreferences.KEY_CALL_TIMEOUT_SECONDS, McpPreferences.DEFAULT_CALL_TIMEOUT_SECONDS);
		defaults.putInt(McpPreferences.KEY_UI_WAIT_SECONDS, McpPreferences.DEFAULT_UI_WAIT_SECONDS);
		serverPreferences = new ScopedPreferenceStore(InstanceScope.INSTANCE, McpPreferences.QUALIFIER);
		return serverPreferences;
	}

	@Override
	protected void createFieldEditors() {
		addField(new BooleanFieldEditor(McpPreferences.KEY_ENABLED, "&Enable MCP server", getFieldEditorParent()));
		boolean ephemeral = McpServerService.isEphemeralPortRequested();
		portField = new IntegerFieldEditor(McpPreferences.KEY_PORT,
				ephemeral ? "&Port (not used in ephemeral mode):" : "&Port:", getFieldEditorParent());
		if (!ephemeral) {
			// a disabled field must not fail on a stored value nobody can correct here
			portField.setValidRange(1024, 65535);
		}
		addField(portField);
		portField.setEnabled(!ephemeral, getFieldEditorParent());
		addressOverridden = !System.getProperty(McpPreferences.BIND_ADDRESS_PROPERTY, "").isBlank();
		// the stored value stays editable only when the property does not override it, so the label names the address in use
		addressField = new StringFieldEditor(McpPreferences.KEY_BIND_ADDRESS,
				addressOverridden ? "&Listen address (ignored, -D%s sets %s):".formatted(McpPreferences.BIND_ADDRESS_PROPERTY,
						McpPreferences.getBindAddress())
						: "&Listen address:",
				StringFieldEditor.UNLIMITED, StringFieldEditor.VALIDATE_ON_KEY_STROKE, getFieldEditorParent()) {
			@Override
			protected boolean doCheckState() {
				// a disabled field must not fail on a stored value nobody can correct here; a host name would need a
				// DNS lookup on the UI thread at every key, so it is checked once, by performOk
				String value = getStringValue().strip();
				String error;
				if (addressOverridden) {
					error = null;
				} else if (value.matches("[0-9.]+") && !isIpv4Literal(value)) {
					// InetAddress would look such a value up as a host name
					error = "%s is not an IPv4 address".formatted(value);
				} else {
					error = isAddressLiteral(value) ? McpPreferences.checkBindAddress(value) : null;
				}
				setErrorMessage(error);
				return error == null;
			}
		};
		StringFieldEditor address = addressField;
		// doCheckState refuses an empty value with its own message, which the field's empty check would skip
		address.setEmptyStringAllowed(true);
		address.getLabelControl(getFieldEditorParent()).setToolTipText(
				"127.0.0.1 keeps the server on this machine. Another address, such as a container bridge, lets everything that reaches it call the tools with the token.");
		addField(address);
		address.setEnabled(!addressOverridden, getFieldEditorParent());
		IntegerFieldEditor timeout = new IntegerFieldEditor(McpPreferences.KEY_CALL_TIMEOUT_SECONDS,
				"&Tool call timeout (seconds):", getFieldEditorParent());
		timeout.setValidRange(McpPreferences.MIN_CALL_TIMEOUT_SECONDS, McpPreferences.MAX_CALL_TIMEOUT_SECONDS);
		addField(timeout);
		IntegerFieldEditor uiWait = new IntegerFieldEditor(McpPreferences.KEY_UI_WAIT_SECONDS,
				"UI thread &wait (seconds):", getFieldEditorParent());
		uiWait.setValidRange(McpPreferences.MIN_UI_WAIT_SECONDS, McpPreferences.MAX_CALL_TIMEOUT_SECONDS);
		uiWait.getLabelControl(getFieldEditorParent()).setToolTipText(
				"How long a tool waits for a busy UI thread before it withdraws the request. Capped by the tool call timeout.");
		addField(uiWait);
	}

	@Override
	protected Control createContents(Composite parent) {
		Composite page = new Composite(parent, SWT.NONE);
		GridLayout layout = new GridLayout();
		layout.marginWidth = 0;
		layout.marginHeight = 0;
		page.setLayout(layout);

		Control fields = super.createContents(page);
		fields.setLayoutData(new GridData(SWT.FILL, SWT.BEGINNING, true, false));

		createToolSetGroup(page);
		createEndpointGroup(page);
		refresh();
		return page;
	}

	private void createToolSetGroup(Composite parent) {
		Group group = new Group(parent, SWT.NONE);
		group.setText("Published tool sets");
		group.setLayout(new GridLayout(5, false));
		group.setLayoutData(new GridData(SWT.FILL, SWT.BEGINNING, true, false));
		boolean overridden = System.getProperty(McpPreferences.TOOL_SETS_PROPERTY) != null;
		SortedSet<String> enabled = McpPreferences.getToolSets();
		for (String set : McpToolRegistry.declaredToolSets()) {
			Button button = new Button(group, SWT.CHECK);
			button.setText(set);
			button.setData(set);
			button.setSelection(enabled.isEmpty() || enabled.contains(set));
			button.setEnabled(!overridden);
			toolSetButtons.add(button);
		}
		Label hint = new Label(group, SWT.WRAP);
		hint.setText(overridden
				? "Set by the system property " + McpPreferences.TOOL_SETS_PROPERTY + "."
				: "Publishing fewer tools costs clients fewer tokens. Problems, builds and the Error Log are always published.");
		GridData hintLayout = new GridData(SWT.FILL, SWT.BEGINNING, true, false, 5, 1);
		hintLayout.widthHint = FIELD_WIDTH_HINT;
		hint.setLayoutData(hintLayout);
	}

	/** Writes the checked tool sets, keeping enabled ones that no installed tool declares. */
	private void storeToolSets() {
		if (toolSetButtons.stream().anyMatch(button -> !button.isEnabled())) {
			return;
		}
		IEclipsePreferences node = InstanceScope.INSTANCE.getNode(McpPreferences.QUALIFIER);
		if (toolSetButtons.stream().allMatch(Button::getSelection)) {
			node.remove(McpPreferences.KEY_TOOL_SETS);
		} else {
			SortedSet<String> enabled = new TreeSet<>(McpPreferences.getToolSets());
			enabled.remove(McpPreferences.CORE_TOOL_SET);
			for (Button button : toolSetButtons) {
				if (button.getSelection()) {
					enabled.add((String) button.getData());
				} else {
					enabled.remove(button.getData());
				}
			}
			node.put(McpPreferences.KEY_TOOL_SETS,
					enabled.isEmpty() ? McpPreferences.CORE_TOOL_SET : String.join(",", enabled));
		}
		try {
			node.flush();
		} catch (BackingStoreException e) {
			ILog.get().error("Could not save the MCP server tool sets", e);
		}
	}

	@Override
	protected void performDefaults() {
		toolSetButtons.stream().filter(Button::isEnabled).forEach(button -> button.setSelection(true));
		super.performDefaults();
	}

	private void createEndpointGroup(Composite parent) {
		Group group = new Group(parent, SWT.NONE);
		group.setText("Endpoint");
		group.setLayout(new GridLayout(3, false));
		group.setLayoutData(new GridData(SWT.FILL, SWT.BEGINNING, true, false));

		status = new Label(group, SWT.NONE);
		status.setLayoutData(new GridData(SWT.FILL, SWT.BEGINNING, true, false, 3, 1));

		url = addCopyableField(group, "&URL:", true);
		token = addCopyableField(group, "&Token:", false);
		tokenCopy = (Button) token.getData(COPY_BUTTON);
		addCopyableField(group, "&File:", false).setText(McpServerService.getEndpointFile().toString());

		Button regenerate = new Button(group, SWT.PUSH);
		regenerate.setText("&Regenerate token");
		regenerate.setLayoutData(new GridData(SWT.END, SWT.BEGINNING, true, false, 3, 1));
		regenerate.addListener(SWT.Selection, event -> regenerateToken());

		Label hint = new Label(group, SWT.WRAP);
		hint.setText("Send the token as an Authorization: Bearer header. It is kept across IDE restarts; in ephemeral-port mode the endpoint URL can still change. Regenerating the token invalidates every configured client.");
		GridData hintLayout = new GridData(SWT.FILL, SWT.BEGINNING, true, false, 3, 1);
		hintLayout.widthHint = FIELD_WIDTH_HINT;
		hint.setLayoutData(hintLayout);
	}

	private void regenerateToken() {
		McpServerService service = McpServerService.getInstance();
		String message = "Every MCP client configured with the current token will be rejected until it is updated.";
		if (service.isRunning()) {
			message += " The server will restart with the new token.";
			if (McpServerService.isEphemeralPortRequested()) {
				message += " In ephemeral mode it tries to reuse its previous port, but may come back on a different port;"
						+ " rediscover the URL from endpoint.json.";
			}
		} else {
			message += " The server is stopped and will remain stopped.";
		}

		if (!MessageDialog.openConfirm(getShell(), "Regenerate token", message + " Continue?")) {
			return;
		}
		Job job = Job.create("Regenerating the MCP token", monitor -> {
			try {
				service.regenerateToken();
			} catch (McpServerException e) {
				ILog.get().error(e.getMessage(), e.getCause() == null ? e : e.getCause());
			}
			return Status.OK_STATUS;
		});
		job.addJobChangeListener(new JobChangeAdapter() {
			@Override
			public void done(IJobChangeEvent event) {
				refreshLater();
			}
		});
		job.schedule();
	}

	/**
	 * @param onlyWhenRunning whether the copy button is greyed out while the server is stopped
	 */
	private Text addCopyableField(Composite parent, String label, boolean onlyWhenRunning) {
		new Label(parent, SWT.NONE).setText(label);

		Text text = new Text(parent, SWT.READ_ONLY | SWT.BORDER);
		GridData textLayout = new GridData(SWT.FILL, SWT.CENTER, true, false);
		textLayout.widthHint = FIELD_WIDTH_HINT;
		text.setLayoutData(textLayout);

		Button copy = new Button(parent, SWT.PUSH);
		copy.setText("Cop&y");
		copy.addListener(SWT.Selection, event -> copyToClipboard(text.getText()));
		if (onlyWhenRunning) {
			copyButtons.add(copy);
		}
		text.setData(COPY_BUTTON, copy);
		return text;
	}

	private static void copyToClipboard(String value) {
		Clipboard clipboard = new Clipboard(Workbenches.display());
		try {
			clipboard.setContents(new Object[] { value }, new Transfer[] { TextTransfer.getInstance() });
		} finally {
			clipboard.dispose();
		}
	}

	@Override
	public boolean performOk() {
		// the field checks only IP literals while typing, and Enter or OK can store a value it never checked
		String address = addressField.getStringValue().strip();
		// an unchanged value needs no lookup, so a stored host name with an unreachable resolver can still be saved
		boolean unchanged = address.equals(getPreferenceStore().getString(McpPreferences.KEY_BIND_ADDRESS).strip());
		String addressError = addressOverridden || unchanged ? null : McpPreferences.checkBindAddress(address);
		if (addressError != null) {
			// the page stays valid: the field would not report its correction, and the page would stay blocked
			setErrorMessage(addressError);
			return false;
		}
		boolean result = super.performOk();
		storeToolSets();
		reconcile(McpPreferences.isEnabled());
		return result;
	}

	/** Whether the value needs no name lookup to check: an IPv4 or IPv6 literal, or no value at all. */
	private static boolean isAddressLiteral(String value) {
		return value.isEmpty() || isIpv6Literal(value) || isIpv4Literal(value);
	}

	/** Whether the value is spelled like an IPv6 literal; anything else with a colon would go to the resolver. */
	private static boolean isIpv6Literal(String value) {
		return value.matches("\\[?[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*(%[\\w.-]+)?\\]?");
	}

	private static boolean isIpv4Literal(String value) {
		if (!value.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
			return false;
		}
		for (String part : value.split("\\.")) {
			if (Integer.parseInt(part) > 255) {
				return false;
			}
		}
		return true;
	}

	private void reconcile(boolean reportFailure) {
		McpServerLifecycle.reconcile().addJobChangeListener(new JobChangeAdapter() {
			@Override
			public void done(IJobChangeEvent event) {
				refreshLater();
				if (reportFailure) {
					reportStartFailure();
				}
			}
		});
	}

	/**
	 * Tells the user when the server they just enabled did not come up.
	 * <p>
	 * The status label says the same, but OK closes the page before the job has
	 * finished, so without a dialog an occupied port looks like a server that
	 * started. The startup hook stays silent on purpose; this is the one path where
	 * a person is known to be sitting in front of the IDE.
	 */
	private void reportStartFailure() {
		Workbenches.display().asyncExec(() -> {
			McpServerService service = McpServerService.getInstance();
			String error = service.getLastError();
			if (service.isRunning() || error == null) {
				return;
			}
			IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
			Shell shell = window != null ? window.getShell() : Workbenches.display().getActiveShell();
			if (!service.isLastErrorPortFailure()) {
				MessageDialog.openError(shell, "MCP server not started", error);
				return;
			}
			String message = error
					+ "\n\nThe port is probably held by another process, often a second Eclipse instance with the MCP server enabled on the same port.";
			int free = McpServerService.findFreePort(McpPreferences.getPort());
			if (free < 0) {
				MessageDialog.openError(shell, "MCP server not started", message
						+ " Choose a different port on the MCP preference page, or stop the other process, and press Apply again.");
				return;
			}
			MessageDialog dialog = new MessageDialog(shell, "MCP server not started", null, message
					+ "\n\nPort %d is free. Using it means every configured client has to be pointed to the new URL.".formatted(free),
					MessageDialog.ERROR, 1, "&Use Port %d".formatted(free), "&Close");
			if (dialog.open() == 0) {
				usePort(free);
			}
		});
	}

	private void usePort(int port) {
		IEclipsePreferences node = InstanceScope.INSTANCE.getNode(McpPreferences.QUALIFIER);
		node.putInt(McpPreferences.KEY_PORT, port);
		try {
			node.flush();
		} catch (BackingStoreException e) {
			ILog.get().error("Could not save the MCP server port", e);
		}
		// otherwise OK on a still open page writes the occupied port back
		if (portField != null && url != null && !url.isDisposed()) {
			portField.load();
		}
		reconcile(true);
	}

	private void refreshLater() {
		Workbenches.display().asyncExec(() -> {
			if (url != null && !url.isDisposed()) {
				refresh();
			}
		});
	}

	private void refresh() {
		McpEndpoint endpoint = McpServerService.getInstance().getEndpoint();
		boolean running = endpoint != null;
		String error = McpServerService.getInstance().getLastError();
		// the persisted token is shown even while stopped, or "Regenerate token" looks like a no-op
		String persisted = running ? endpoint.token() : McpServerService.getToken();
		status.setText(running ? "The server is listening."
				: error != null ? error
						: persisted == null ? "The server is not running. Enable it above and press Apply."
								: "The server is not running. Enable it above and press Apply. The token below is already generated and will be used when it starts.");
		url.setText(running ? endpoint.url() : "");
		token.setText(persisted == null ? "" : persisted);
		copyButtons.forEach(button -> button.setEnabled(running));
		if (tokenCopy != null) {
			tokenCopy.setEnabled(persisted != null);
		}
	}
}
