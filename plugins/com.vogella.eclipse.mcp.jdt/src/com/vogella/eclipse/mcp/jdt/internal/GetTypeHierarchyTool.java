package com.vogella.eclipse.mcp.jdt.internal;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.ITypeHierarchy;
import org.eclipse.jdt.core.JavaModelException;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Reports the supertypes and subtypes of a Java type as known to JDT.
 */
public final class GetTypeHierarchyTool implements IMcpTool {

	private static final int DEFAULT_MAX_RESULTS = 200;

	private static final Set<String> DIRECTIONS = Set.of("supertypes", "subtypes", "both");

	@Override
	public String getName() {
		return "eclipse_get_type_hierarchy";
	}

	@Override
	public String getDescription() {
		return "Returns supertypes and subtypes of a Java type, including immediate neighbours.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "typeName":   {"type":"string","description":"Fully qualified type name."},
				    "symbol":         {"type":"string","description":"Instead of typeName: Foo or com.x.Foo; an ambiguous name answers candidates."},
				    "project":    {"type":"string","description":"Resolves and scopes; default workspace."},
				    "direction":  {"type":"string","enum":["supertypes","subtypes","both"],"default":"both"},
				    "maxResults": {"type":"integer","default":200,"minimum":1,"maximum":2000}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		try {
			arguments = Symbols.expand(arguments, false, monitor);
		} catch (ToolInputException e) {
			return McpToolResult.error(e.getMessage());
		}
		ToolArguments args = ToolArguments.of(arguments);
		String typeName = args.getString("typeName");
		if (typeName == null) {
			return ToolErrors.missingArgument("typeName");
		}
		String direction = args.getString("direction", "both");
		if (!DIRECTIONS.contains(direction)) {
			return McpToolResult.error("Unknown direction '%s', expected one of supertypes, subtypes, both."
					.formatted(direction));
		}
		String projectName = args.getString("project");
		int maxResults = args.getInt("maxResults", DEFAULT_MAX_RESULTS, 1, 2000);
		boolean wantSupertypes = !"subtypes".equals(direction);
		boolean wantSubtypes = !"supertypes".equals(direction);

		IType type;
		List<IJavaProject> projects;
		try {
			projects = JavaModelSupport.javaProjects(projectName);
			if (projects.isEmpty()) {
				return McpToolResult.error("The workspace contains no open Java project.");
			}
			type = JavaModelSupport.findType(typeName, projects, monitor);
		} catch (ToolInputException e) {
			return McpToolResult.error(e.getMessage());
		}

		JsonObject result = new JsonObject().put("type", type.getFullyQualifiedName());
		boolean truncated = false;
		try {
			// the subtype direction is the expensive one, so only build it when asked for
			ITypeHierarchy hierarchy = wantSubtypes ? newHierarchy(type, projectName, projects, monitor)
					: type.newSupertypeHierarchy(monitor);
			if (wantSupertypes) {
				IType superclass = hierarchy.getSuperclass(type);
				result.put("superclass", superclass == null ? null : superclass.getFullyQualifiedName());
				List<String> interfaces = names(hierarchy.getSuperInterfaces(type));
				result.put("interfaces", toArray(interfaces, maxResults));
				truncated |= interfaces.size() > maxResults;
				List<String> all = names(hierarchy.getAllSupertypes(type));
				result.put("supertypes", toArray(all, maxResults));
				result.put("supertypeTotal", all.size());
				truncated |= all.size() > maxResults;
			}
			if (wantSubtypes) {
				List<String> direct = names(hierarchy.getSubtypes(type));
				result.put("directSubtypes", toArray(direct, maxResults));
				List<String> all = names(hierarchy.getAllSubtypes(type));
				result.put("subtypes", toArray(all, maxResults));
				result.put("subtypeTotal", all.size());
				truncated |= all.size() > maxResults;
			}
		} catch (JavaModelException e) {
			throw new McpToolException("Could not compute the type hierarchy of " + type.getFullyQualifiedName(), e);
		}
		result.put("truncated", truncated);
		return McpToolResult.of(result.toString());
	}

	private static ITypeHierarchy newHierarchy(IType type, String projectName, List<IJavaProject> projects,
			IProgressMonitor monitor) throws JavaModelException {
		return projectName == null ? type.newTypeHierarchy(monitor) : type.newTypeHierarchy(projects.get(0), monitor);
	}

	private static List<String> names(IType[] types) {
		return Arrays.stream(types).map(IType::getFullyQualifiedName).distinct().sorted().toList();
	}

	private static JsonArray toArray(List<String> names, int maxResults) {
		JsonArray array = new JsonArray();
		names.stream().limit(maxResults).forEach(array::add);
		return array;
	}
}
