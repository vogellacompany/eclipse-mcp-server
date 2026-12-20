package com.vogella.eclipse.mcp.jdt.internal;

import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IMember;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.Signature;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Returns the source of a type or member, including from source attachments on the
 * classpath.
 */
public final class GetSourceTool implements IMcpTool {

	private static final int DEFAULT_MAX_LENGTH = 40000;

	@Override
	public String getName() {
		return "eclipse_get_source";
	}

	@Override
	public String getDescription() {
		return "Returns source and Javadoc of a Java type or members, including libraries with attached source.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "typeName":   {"type":"string","description":"Fully qualified; member type as Outer.Inner or Outer$Inner."},
				    "symbol":         {"type":"string","description":"Instead of typeName, memberName and paramTypes: Foo, com.x.Foo#bar(String), Foo/bar or Foo::bar; an ambiguous name answers candidates."},
				    "memberName": {"type":"string","description":"Method, field or member type; omit for the whole type."},
				    "paramTypes": {"type":"array","items":{"type":"string"},"description":"Selects one overload, e.g. [String, int]; [] for none."},
				    "project":    {"type":"string"},
				    "maxLength":  {"type":"integer","default":40000,"minimum":100,"maximum":200000,"description":"Max characters per element."}
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		try {
			arguments = Symbols.expand(arguments, true, monitor);
		} catch (ToolInputException e) {
			return McpToolResult.error(e.getMessage());
		}
		ToolArguments args = ToolArguments.of(arguments);
		String typeName = args.getString("typeName");
		if (typeName == null) {
			return ToolErrors.missingArgument("typeName");
		}
		String memberName = args.getString("memberName");
		String projectName = args.getString("project");
		int maxLength = args.getInt("maxLength", DEFAULT_MAX_LENGTH, 100, 200000);
		List<String> paramTypes;
		try {
			paramTypes = JavaModelSupport.paramTypes(arguments);
		} catch (ToolInputException e) {
			return McpToolResult.error(e.getMessage());
		}
		if (paramTypes != null && memberName == null) {
			return McpToolResult.error("'paramTypes' selects an overload and needs 'memberName'.");
		}

		IType type;
		List<? extends IMember> members;
		try {
			List<IJavaProject> projects = JavaModelSupport.javaProjects(projectName);
			if (projects.isEmpty()) {
				return McpToolResult.error("The workspace contains no open Java project.");
			}
			type = JavaModelSupport.resolveType(typeName, projects, monitor);
			members = memberName == null ? List.of(type) : JavaModelSupport.findMembers(type, memberName);
			if (paramTypes != null) {
				members = overload(type, members, paramTypes);
			}
		} catch (ToolInputException e) {
			return McpToolResult.error(e.getMessage());
		}

		JsonArray elements = new JsonArray();
		boolean anySource = false;
		for (IMember member : members) {
			String source = JavaModelSupport.sourceOf(member);
			anySource |= source != null;
			boolean truncated = source != null && source.length() > maxLength;
			elements.add(new JsonObject().put("element", JavaModelSupport.describe(member))
					.put("line", lineOrNull(member))
					.put("endLine", endLineOrNull(member))
					.put("source", truncated ? source.substring(0, maxLength) : source)
					.put("truncated", truncated));
		}

		JsonObject result = new JsonObject().put("type", type.getFullyQualifiedName())
				.put("binary", type.isBinary())
				.put("path", type.getPath() == null ? null : type.getPath().toString())
				.put("sourceAvailable", anySource)
				.put("elements", elements);
		if (!anySource) {
			result.put("hint",
					"No source is attached for this type. Attach a sources jar to the classpath entry to read it.");
		}
		return McpToolResult.of(result.toString());
	}

	/** The one method among {@code members} whose parameters are exactly {@code wanted}. */
	private static List<IMember> overload(IType type, List<? extends IMember> members, List<String> wanted)
			throws ToolInputException {
		List<IMethod> methods = members.stream().filter(IMethod.class::isInstance).map(IMethod.class::cast).toList();
		List<IMethod> matches = methods.stream().filter(method -> JavaModelSupport.takesParameters(method, wanted))
				.toList();
		if (matches.size() == 1) {
			return List.of(matches.get(0));
		}
		String call = "%s(%s)".formatted(members.get(0).getElementName(), String.join(", ", wanted));
		if (matches.isEmpty()) {
			throw new ToolInputException("%s has no %s. Overloads: %s".formatted(type.getFullyQualifiedName(), call,
					methods.isEmpty() ? "none, it is not a method" : signatures(methods)));
		}
		throw new ToolInputException("%s matches %d overloads of %s, qualify the parameter types: %s".formatted(call,
				Integer.valueOf(matches.size()), type.getFullyQualifiedName(), qualifiedSignatures(matches)));
	}

	/** The overloads by simple parameter names, or qualified where two would read the same. */
	private static String signatures(List<IMethod> methods) {
		List<String> simple = methods.stream().map(JavaModelSupport::signatureOf).toList();
		return simple.stream().distinct().count() == simple.size() ? String.join(", ", simple)
				: qualifiedSignatures(methods);
	}

	private static String qualifiedSignatures(List<IMethod> methods) {
		StringJoiner all = new StringJoiner(", ");
		for (IMethod method : methods) {
			StringJoiner parameters = new StringJoiner(", ", method.getElementName() + '(', ")");
			for (String parameter : method.getParameterTypes()) {
				String erased = Signature.getTypeErasure(parameter);
				String qualified = JavaModelSupport.qualifiedTypeNameOf(method, erased);
				parameters.add(qualified == null ? JavaModelSupport.simpleTypeNameOf(erased) : qualified);
			}
			all.add(parameters.toString());
		}
		return all.toString();
	}

	private static Integer endLineOrNull(IMember member) {
		int[] lines = JavaModelSupport.linesOf(member);
		return lines == null ? null : Integer.valueOf(lines[1]);
	}

	private static Integer lineOrNull(IMember member) {
		int line = JavaModelSupport.lineOf(member);
		return line < 0 ? null : Integer.valueOf(line);
	}
}
