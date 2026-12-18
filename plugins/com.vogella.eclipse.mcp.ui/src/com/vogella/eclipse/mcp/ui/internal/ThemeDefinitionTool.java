package com.vogella.eclipse.mcp.ui.internal;

import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import org.eclipse.core.runtime.IProgressMonitor;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;

/**
 * Lists the colour and font definitions registered in the running IDE.
 */
public final class ThemeDefinitionTool implements IMcpTool {

	/** Reading two registries and the extension registry, with no restyling involved. */
	private static final long UI_TIMEOUT_SECONDS = 15;

	@Override
	public String getName() {
		return "eclipse_list_theme_definitions";
	}

	@Override
	public String getDescription() {
		return "Lists registered color and font definitions of the running IDE with declared value, value resolved by the active theme, isEditable and contributing bundle. READ ONLY.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "kind":{"type":"string","enum":["colors","fonts","all"],"default":"all"},
				    "idPattern":{"type":"string","description":"Regex on the id."},
				    "categoryId":{"type":"string"},
				    "bundleFilter":{"type":"string","description":"Regex on the contributing bundle name."},
				    "onlyOverridden":{"type":"boolean","default":false,"description":"Only where resolved differs from a declared literal."},
				    "countOnly":{"type":"boolean","default":false},
				    "maxResults":{"type":"integer","default":200,"minimum":1,"maximum":2000,"description":"Per kind."}
				  },
				  "additionalProperties": false
				}""";
	}

	private static Pattern compile(String pattern) {
		return pattern == null ? null : Pattern.compile(pattern, Pattern.CASE_INSENSITIVE);
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) {
		ToolArguments args = ToolArguments.of(arguments);
		String kind = args.getString("kind", "all");
		if (!"all".equals(kind) && !"colors".equals(kind) && !"fonts".equals(kind)) {
			return McpToolResult.error("'kind' has to be colors, fonts or all, not '%s'.".formatted(kind));
		}
		Pattern id;
		Pattern bundle;
		try {
			id = compile(args.getString("idPattern"));
		} catch (PatternSyntaxException e) {
			return McpToolResult.error("'idPattern' is not a valid regular expression: %s".formatted(e.getMessage()));
		}
		try {
			bundle = compile(args.getString("bundleFilter"));
		} catch (PatternSyntaxException e) {
			return McpToolResult.error("'bundleFilter' is not a valid regular expression: %s".formatted(e.getMessage()));
		}
		ThemeDefinitions.Query query = new ThemeDefinitions.Query(!"fonts".equals(kind), !"colors".equals(kind), id,
				args.getString("categoryId"), bundle, args.getBoolean("onlyOverridden", false),
				args.getBoolean("countOnly", false), args.getInt("maxResults", 200, 1, 2000));
		// the colour and font registries belong to the UI thread, and the extension
		// registry is read alongside them so that one answer describes one moment
		return UiThread.call(UI_TIMEOUT_SECONDS, () -> ThemeDefinitions.list(query));
	}
}
