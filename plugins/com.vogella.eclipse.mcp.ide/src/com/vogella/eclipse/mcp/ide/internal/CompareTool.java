package com.vogella.eclipse.mcp.ide.internal;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;

import org.eclipse.compare.CompareConfiguration;
import org.eclipse.compare.CompareEditorInput;
import org.eclipse.compare.CompareUI;
import org.eclipse.compare.ISharedDocumentAdapter;
import org.eclipse.compare.IEncodedStreamContentAccessor;
import org.eclipse.compare.ITypedElement;
import org.eclipse.compare.ResourceNode;
import org.eclipse.compare.SharedDocumentAdapter;
import org.eclipse.compare.structuremergeviewer.DiffNode;
import org.eclipse.compare.structuremergeviewer.Differencer;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IFileState;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IAdaptable;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.Path;
import org.eclipse.core.runtime.Platform;
import org.eclipse.jface.text.IDocument;
import org.eclipse.swt.graphics.Image;
import org.eclipse.ui.IEditorInput;
import org.eclipse.ui.texteditor.IDocumentProvider;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.WorkspaceSync;
import com.vogella.eclipse.mcp.core.json.JsonObject;
import com.vogella.eclipse.mcp.ui.internal.UiThread;

/**
 * Opens Eclipse's compare editor on a workspace file, or the file's own editor with
 * the difference drawn in when the unified diff preference is on.
 */
public final class CompareTool implements IMcpTool {

	private static final long UI_TIMEOUT_SECONDS = 15;

	private static final int MAX_BYTES = 10 * 1024 * 1024;

	private static final String COMPARE_QUALIFIER = "org.eclipse.compare";

	private static final String UNIFIED_DIFF_KEY = "org.eclipse.compare.UnifiedDiff";

	@Override
	public String getName() {
		return "eclipse_open_compare";
	}

	@Override
	public String getDescription() {
		return "Opens the compare editor for a workspace file against another file, supplied content (e.g. a proposed edit), a Git revision or a local history version. CHANGES WHAT THE IDE SHOWS but never modifies a file.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "required": ["left"],
				  "properties": {
				    "left":       {"type":"string","description":"Workspace path of the file."},
				    "right":      {"type":"string","description":"Workspace path to compare against."},
				    "content":    {"type":"string","description":"Text to compare against."},
				    "revision":   {"type":"string","description":"Git revision, e.g. HEAD, a branch or commit id."},
				    "historyTimestamp": {"type":"integer","description":"Local history timestamp, as reported by eclipse_get_local_history."},
				    "leftLabel":  {"type":"string"},
				    "rightLabel": {"type":"string"},
				    "activate":   {"type":"boolean","default":true}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String leftPath = args.getString("left");
		if (leftPath == null) {
			return ToolErrors.missingArgument("left");
		}
		String rightPath = args.getString("right");
		String content = args.getText("content");
		String revision = args.getString("revision");
		Object historyTimestamp = arguments.get("historyTimestamp");
		int given = (rightPath == null ? 0 : 1) + (content == null ? 0 : 1) + (revision == null ? 0 : 1)
				+ (historyTimestamp == null ? 0 : 1);
		if (given != 1) {
			return McpToolResult.error(
					"Give exactly one of 'right', 'content', 'revision' or 'historyTimestamp' to compare '%s' against."
							.formatted(leftPath));
		}

		IFile left = file(leftPath);
		if (left == null) {
			return ToolErrors.noFile(leftPath);
		}
		refresh(left, monitor);
		byte[] leftBytes;
		try {
			leftBytes = read(left);
		} catch (CoreException | IOException e) {
			return McpToolResult.error("Could not read '%s': %s".formatted(leftPath, e.getMessage()));
		}

		JsonObject report = new JsonObject().put("left", left.getFullPath().toString());
		ITypedElement rightElement;
		byte[] rightBytes;
		String rightDescription;
		if (rightPath != null) {
			IFile right = file(rightPath);
			if (right == null) {
				return ToolErrors.noFile(rightPath);
			}
			refresh(right, monitor);
			try {
				rightBytes = read(right);
			} catch (CoreException | IOException e) {
				return McpToolResult.error("Could not read '%s': %s".formatted(rightPath, e.getMessage()));
			}
			rightElement = new FileNode(right);
			rightDescription = right.getFullPath().toString();
		} else if (content != null) {
			rightBytes = encoded(content, left);
			rightElement = new TextElement(left.getName(), left, rightBytes);
			rightDescription = "supplied content";
		} else if (historyTimestamp instanceof Number timestamp) {
			IFileState state = historyState(left, timestamp.longValue(), monitor);
			if (state == null) {
				return McpToolResult.error(
						"'%s' has no local history version with timestamp %d. List the versions with eclipse_get_local_history."
								.formatted(leftPath, Long.valueOf(timestamp.longValue())));
			}
			try (InputStream stream = state.getContents()) {
				rightBytes = stream.readAllBytes();
			} catch (CoreException | IOException e) {
				return McpToolResult.error("Could not read the local history of '%s': %s".formatted(leftPath,
						e.getMessage()));
			}
			String when = Instant.ofEpochMilli(state.getModificationTime()).toString();
			rightElement = new TextElement(left.getName() + " " + when, left, rightBytes);
			rightDescription = "local history %s".formatted(when);
		} else if (historyTimestamp != null) {
			return McpToolResult.error("'historyTimestamp' has to be a number.");
		} else {
			GitContent.Blob blob;
			try {
				blob = GitContent.read(left, revision, MAX_BYTES);
			} catch (LinkageError e) {
				return McpToolResult.error(
						"Comparing against a Git revision needs the org.eclipse.jgit bundle in version 7.0.0 or newer, which this IDE does not provide. Install EGit, or pass 'content' with the text to compare against.");
			} catch (IOException | RuntimeException e) {
				return McpToolResult.error("Could not read '%s' at '%s': %s".formatted(leftPath, revision,
						e.getMessage() == null ? e.toString() : e.getMessage()));
			}
			rightBytes = blob.content();
			rightElement = new TextElement(left.getName() + " " + revision, left, rightBytes);
			rightDescription = "%s:%s".formatted(revision, blob.path());
			report.put("repository", blob.repository()).put("commit", blob.commit());
		}
		report.put("right", rightDescription);

		String leftLabel = args.getString("leftLabel", left.getFullPath().toString());
		String rightLabel = args.getString("rightLabel", rightDescription);
		boolean activate = args.getBoolean("activate", true);
		boolean identical = Arrays.equals(leftBytes, rightBytes);
		report.put("identical", Boolean.valueOf(identical))
				.put("leftBytes", Integer.valueOf(leftBytes.length))
				.put("rightBytes", Integer.valueOf(rightBytes.length));
		if (identical) {
			// the editor opens anyway and shows nothing; saying so is cheaper than
			// having the caller wonder why the person reports an empty compare
			report.put("note", "The two sides are byte for byte identical, so the compare editor shows no differences.");
		}

		ITypedElement rightSide = rightElement;
		return UiThread.call(UI_TIMEOUT_SECONDS,
				() -> open(new FileNode(left), rightSide, leftLabel, rightLabel, activate, report));
	}

	private static JsonObject open(ITypedElement left, ITypedElement right, String leftLabel, String rightLabel,
			boolean activate, JsonObject report) {
		CompareConfiguration configuration = new CompareConfiguration();
		configuration.setLeftLabel(leftLabel);
		configuration.setRightLabel(rightLabel);
		configuration.setLeftEditable(false);
		configuration.setRightEditable(false);
		Input input = new Input(configuration, left, right);
		input.setTitle("Compare %s and %s".formatted(left.getName(), rightLabel));
		// the compare framework decides between the two presentations from this
		// preference, and the answer says which one the caller is going to find
		boolean unifiedDiff = Platform.getPreferencesService().getBoolean(COMPARE_QUALIFIER, UNIFIED_DIFF_KEY, false,
				null);
		CompareUI.openCompareEditor(input, activate);
		return report.put("opened", Boolean.TRUE).put("editor", input.getTitle())
				.put("unifiedDiff", Boolean.valueOf(unifiedDiff));
	}

	private static IFileState historyState(IFile file, long timestamp, IProgressMonitor monitor) {
		try {
			for (IFileState state : file.getHistory(monitor)) {
				if (state.getModificationTime() == timestamp) {
					return state;
				}
			}
		} catch (CoreException e) {
			// reported as a missing version
		}
		return null;
	}

	private static IFile file(String path) {
		IFile file = ResourcesPlugin.getWorkspace().getRoot().getFile(new Path(path));
		return file.exists() ? file : null;
	}

	/** A client edits through its own shell, so the resource tree may not have the edit yet. */
	private static void refresh(IFile file, IProgressMonitor monitor) {
		try {
			WorkspaceSync.refresh(file, monitor);
		} catch (CoreException e) {
			// a file that cannot be refreshed is still readable, and comparing stale
			// content is better than refusing to show anything
		}
	}

	private static Charset charset(IFile file) {
		try {
			return Charset.forName(file.getCharset());
		} catch (CoreException | IllegalArgumentException e) {
			return StandardCharsets.UTF_8;
		}
	}

	/** The text as the file would hold it, so that equal text is equal bytes. */
	private static byte[] encoded(String content, IFile file) {
		return content.getBytes(charset(file));
	}

	private static byte[] read(IFile file) throws CoreException, IOException {
		try (InputStream stream = file.getContents(true)) {
			byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
			if (bytes.length > MAX_BYTES) {
				throw new IOException("the file is larger than the " + MAX_BYTES + " bytes this tool reads");
			}
			return bytes;
		}
	}

	/**
	 * The compare framework's own input. Its result is always a {@link DiffNode},
	 * including when the sides are equal: a null result makes CompareUI raise a
	 * modal "no differences" dialog, which on this path nobody is there to close.
	 */
	private static final class Input extends CompareEditorInput {

		private final ITypedElement left;
		private final ITypedElement right;

		Input(CompareConfiguration configuration, ITypedElement left, ITypedElement right) {
			super(configuration);
			this.left = left;
			this.right = right;
		}

		@Override
		protected Object prepareInput(IProgressMonitor monitor) {
			return new DiffNode(Differencer.CHANGE, null, left, right);
		}
	}

	/**
	 * A workspace file that shares its editor's document. Without the adapter the
	 * compare framework has no document key for the file, and the unified diff,
	 * which is drawn into the file's own editor, silently falls back to the compare
	 * editor.
	 */
	public static final class FileNode extends ResourceNode implements IAdaptable {

		public FileNode(IFile file) {
			super(file);
		}

		@Override
		public <T> T getAdapter(Class<T> adapter) {
			if (adapter == ISharedDocumentAdapter.class) {
				return adapter.cast(new SharedDocumentAdapter() {
					@Override
					public void flushDocument(IDocumentProvider provider, IEditorInput documentKey, IDocument document,
							boolean overwrite) {
						// both sides are read only, so there is never anything to write back
					}
				});
			}
			return Platform.getAdapterManager().getAdapter(this, adapter);
		}
	}

	/** Content that is not a file: supplied text, or a blob out of a Git revision. */
	private static final class TextElement implements ITypedElement, IEncodedStreamContentAccessor {

		private final String name;
		private final String type;
		private final String charset;
		private final byte[] content;

		TextElement(String name, IFile comparedWith, byte[] content) {
			this.name = name;
			String extension = comparedWith.getFileExtension();
			this.type = extension == null ? ITypedElement.TEXT_TYPE : extension;
			this.charset = charset(comparedWith).name();
			this.content = content;
		}

		@Override
		public String getCharset() {
			return charset;
		}

		@Override
		public String getName() {
			return name;
		}

		@Override
		public String getType() {
			// the extension, so that compare picks the Java or XML viewer rather than plain text
			return type;
		}

		@Override
		public Image getImage() {
			return null;
		}

		@Override
		public InputStream getContents() {
			return new ByteArrayInputStream(content);
		}
	}
}
