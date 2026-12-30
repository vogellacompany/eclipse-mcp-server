package com.vogella.eclipse.mcp.jdt.internal;

import java.util.Map;

import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.ToolFactory;
import org.eclipse.jdt.core.formatter.CodeFormatter;
import org.eclipse.text.edits.MalformedTreeException;
import org.eclipse.text.edits.TextEdit;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.WorkspaceSync;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Formats a source file with the project's formatter settings. Modifies the file.
 */
public final class FormatTool implements IMcpTool {

	@Override
	public String getName() {
		return "eclipse_format";
	}

	@Override
	public String getDescription() {
		return "Formats a Java file with its project's formatter settings. MODIFIES AND SAVES the file. A file that does not parse is reported unchanged.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "required": ["path"],
				  "properties": {
				    "path": {"type":"string","description":"Workspace path of the Java file."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		String path = args.getString("path");
		if (path == null) {
			return ToolErrors.missingArgument("path");
		}

		ICompilationUnit unit;
		String source;
		try {
			unit = JavaModelSupport.compilationUnit(path, monitor);
			WorkspaceSync.refresh(unit.getResource(), monitor);
			source = unit.getSource();
		} catch (ToolInputException e) {
			return McpToolResult.error(e.getMessage());
		} catch (CoreException e) {
			throw new McpToolException("Could not read " + path, e);
		}
		if (source == null) {
			return McpToolResult.error("Could not read the source of '%s'.".formatted(path));
		}

		CodeFormatter formatter = ToolFactory.createCodeFormatter(unit.getJavaProject().getOptions(true),
				ToolFactory.M_FORMAT_EXISTING);
		TextEdit edit = formatter.format(CodeFormatter.K_COMPILATION_UNIT | CodeFormatter.F_INCLUDE_COMMENTS, source, 0,
				source.length(), 0, source.contains("\r\n") ? "\r\n" : "\n");
		if (edit == null) {
			return McpToolResult.error(
					"The formatter could not process '%s'. The file probably does not parse; check eclipse_get_problems."
							.formatted(path));
		}
		if (!edit.hasChildren()) {
			return McpToolResult.of(new JsonObject().put("path", path).put("changed", false).toString());
		}
		boolean saved;
		try {
			boolean unsaved = JavaModelSupport.hasUnsavedEdits(unit);
			unit.applyTextEdit(edit, monitor);
			saved = JavaModelSupport.save(unit, unsaved, monitor);
		} catch (JavaModelException | MalformedTreeException e) {
			throw new McpToolException("Could not format " + path, e);
		}
		return McpToolResult.of(
				JavaModelSupport.reportSaved(new JsonObject().put("path", path).put("changed", true), saved).toString());
	}
}
