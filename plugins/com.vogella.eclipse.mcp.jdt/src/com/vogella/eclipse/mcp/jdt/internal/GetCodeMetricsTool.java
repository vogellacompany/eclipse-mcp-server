package com.vogella.eclipse.mcp.jdt.internal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IPackageFragment;
import org.eclipse.jdt.core.IPackageFragmentRoot;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.dom.AST;
import org.eclipse.jdt.core.dom.ASTNode;
import org.eclipse.jdt.core.dom.ASTParser;
import org.eclipse.jdt.core.dom.ASTVisitor;
import org.eclipse.jdt.core.dom.AbstractTypeDeclaration;
import org.eclipse.jdt.core.dom.AnonymousClassDeclaration;
import org.eclipse.jdt.core.dom.CatchClause;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.ConditionalExpression;
import org.eclipse.jdt.core.dom.DoStatement;
import org.eclipse.jdt.core.dom.EnhancedForStatement;
import org.eclipse.jdt.core.dom.ForStatement;
import org.eclipse.jdt.core.dom.IExtendedModifier;
import org.eclipse.jdt.core.dom.IfStatement;
import org.eclipse.jdt.core.dom.InfixExpression;
import org.eclipse.jdt.core.dom.MethodDeclaration;
import org.eclipse.jdt.core.dom.SwitchCase;
import org.eclipse.jdt.core.dom.WhileStatement;

import com.vogella.eclipse.mcp.core.CallBudget;
import com.vogella.eclipse.mcp.core.Globs;
import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.WorkspaceSync;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Measures size and complexity of Java projects from their source: lines, types,
 * methods and test methods per project, and the largest types and the longest and
 * most complex methods.
 */
public final class GetCodeMetricsTool implements IMcpTool {

	private static final Pattern TEST_ANNOTATION = Pattern.compile("(.*\\.)?(Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)"); //$NON-NLS-1$

	@Override
	public String getName() {
		return "eclipse_get_code_metrics"; //$NON-NLS-1$
	}

	@Override
	public String getDescription() {
		return "Measures Java projects from source: lines, types, methods and test methods per project, test sources apart, and ranks the largest types and the longest and most complex methods (cyclomatic). Read-only."; //$NON-NLS-1$
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "projects":      {"type":"array","items":{"type":"string"}},
				    "namePattern":   {"type":"string","description":"Glob over project names, instead of or with projects."},
				    "includeTests":  {"type":"boolean","default":false,"description":"Rank test sources too; they are always counted apart."},
				    "longMethod":    {"type":"integer","default":50,"minimum":1,"description":"Lines from which a method counts as long."},
				    "complexMethod": {"type":"integer","default":10,"minimum":1,"description":"Cyclomatic complexity from which a method counts as complex."},
				    "maxResults":    {"type":"integer","default":10,"minimum":1,"maximum":500,"description":"Entries per ranking."},
				    %s
				  },
				  "additionalProperties": false
				}""".formatted(JavaModelSupport.refreshProperty("Refresh the measured projects first.")); //$NON-NLS-1$
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		Pattern namePattern = Globs.compile(args.getString("namePattern")); //$NON-NLS-1$
		boolean includeTests = args.getBoolean("includeTests", false); //$NON-NLS-1$
		int longMethod = args.getInt("longMethod", 50, 1, Integer.MAX_VALUE); //$NON-NLS-1$
		int complexMethod = args.getInt("complexMethod", 10, 1, Integer.MAX_VALUE); //$NON-NLS-1$
		int maxResults = args.getInt("maxResults", 10, 1, 500); //$NON-NLS-1$
		List<String> named = new ArrayList<>();
		if (arguments.get("projects") instanceof List<?> list) { //$NON-NLS-1$
			list.forEach(value -> named.add(String.valueOf(value)));
		}
		if (named.isEmpty() && namePattern == null) {
			return McpToolResult.error("Name the projects with 'projects' or 'namePattern'."); //$NON-NLS-1$
		}
		List<IJavaProject> projects = new ArrayList<>();
		for (String name : named) {
			IProject project = ResourcesPlugin.getWorkspace().getRoot().getProject(name);
			if (!project.isAccessible()) {
				return ToolErrors.noOpenProject(name);
			}
			projects.add(JavaCore.create(project));
		}
		if (namePattern != null) {
			for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
				if (project.isAccessible() && namePattern.matcher(project.getName()).matches()
						&& !named.contains(project.getName())) {
					projects.add(JavaCore.create(project));
				}
			}
		}
		projects.removeIf(project -> project == null || !project.exists());
		if (projects.isEmpty()) {
			return McpToolResult.error("No open Java project matches."); //$NON-NLS-1$
		}

		long refreshStart = System.nanoTime();
		String refreshNote = null;
		boolean refresh = args.getBoolean("refresh", true); //$NON-NLS-1$
		if (refresh) {
			try {
				for (IJavaProject project : projects) {
					String note = WorkspaceSync.refreshWithinBudget(project.getProject(), monitor);
					refreshNote = refreshNote == null ? note : refreshNote;
				}
			} catch (CoreException e) {
				throw new McpToolException("Could not refresh the projects", e); //$NON-NLS-1$
			}
		}
		long refreshMillis = (System.nanoTime() - refreshStart) / 1_000_000;

		List<TypeSize> types = new ArrayList<>();
		List<MethodSize> methods = new ArrayList<>();
		JsonArray perProject = new JsonArray();
		Totals all = new Totals();
		boolean incomplete = false;
		int longCount = 0;
		int complexCount = 0;
		try {
			for (IJavaProject project : projects) {
				Totals totals = new Totals();
				for (IPackageFragmentRoot root : project.getPackageFragmentRoots()) {
					if (root.getKind() != IPackageFragmentRoot.K_SOURCE) {
						continue;
					}
					IClasspathEntry entry = root.getRawClasspathEntry();
					boolean testRoot = entry != null && entry.isTest();
					for (IJavaElement child : root.getChildren()) {
						if (!(child instanceof IPackageFragment fragment)) {
							continue;
						}
						for (ICompilationUnit unit : fragment.getCompilationUnits()) {
							if (monitor.isCanceled() || CallBudget.leftMillis() < 1000) {
								incomplete = true;
								break;
							}
							Measured measured = measure(unit);
							// PDE test bundles have no test source folders, so a file with a test method counts as test code
							boolean test = testRoot || measured.methods.stream().anyMatch(method -> method.test);
							totals.add(measured, test);
							boolean ranked = !test || includeTests;
							for (TypeSize type : measured.types) {
								if (ranked) {
									types.add(type);
								}
							}
							for (MethodSize method : measured.methods) {
								if (method.test) {
									totals.testMethods++;
								}
								if (!ranked) {
									continue;
								}
								methods.add(method);
								if (method.lines >= longMethod) {
									longCount++;
								}
								if (method.complexity >= complexMethod) {
									complexCount++;
								}
							}
						}
					}
				}
				all.merge(totals);
				perProject.add(totals.json().put("project", project.getElementName())); //$NON-NLS-1$
			}
		} catch (JavaModelException e) {
			throw new McpToolException("Could not read the Java model", e); //$NON-NLS-1$
		}

		types.sort(Comparator.comparingInt((TypeSize type) -> type.lines).reversed());
		JsonArray largestTypes = new JsonArray();
		types.stream().limit(maxResults).forEach(type -> largestTypes.add(new JsonObject().put("type", type.name) //$NON-NLS-1$
				.put("lines", type.lines).put("methods", type.methods).put("path", type.path).put("line", type.line))); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$
		JsonArray longest = rank(methods, Comparator.comparingInt((MethodSize method) -> method.lines), maxResults);
		JsonArray mostComplex = rank(methods, Comparator.comparingInt((MethodSize method) -> method.complexity),
				maxResults);

		JsonObject result = new JsonObject().put("projects", perProject) //$NON-NLS-1$
				.put("total", all.json()) //$NON-NLS-1$
				.put("ranked", new JsonObject().put("types", types.size()).put("methods", methods.size())) //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				.put("largestTypes", largestTypes) //$NON-NLS-1$
				.put("longestMethods", longest) //$NON-NLS-1$
				.put("mostComplexMethods", mostComplex) //$NON-NLS-1$
				.put("longMethods", new JsonObject().put("threshold", longMethod).put("count", longCount)) //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				.put("complexMethods", new JsonObject().put("threshold", complexMethod).put("count", complexCount)) //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				.put("refreshed", refresh && refreshNote == null); //$NON-NLS-1$
		if (refresh && refreshNote == null) {
			result.put("refreshMillis", refreshMillis); //$NON-NLS-1$
		}
		if (refreshNote != null) {
			result.put("refreshNote", refreshNote); //$NON-NLS-1$
		}
		if (incomplete) {
			result.put("incomplete", true).put("note", //$NON-NLS-1$ //$NON-NLS-2$
					"The call ran out of time and measured only part of the sources; name fewer projects."); //$NON-NLS-1$
		}
		return McpToolResult.of(result.toString());
	}

	private static JsonArray rank(List<MethodSize> methods, Comparator<MethodSize> by, int maxResults) {
		JsonArray ranked = new JsonArray();
		methods.stream().sorted(by.reversed()).limit(maxResults)
				.forEach(method -> ranked.add(new JsonObject().put("method", method.name).put("lines", method.lines) //$NON-NLS-1$ //$NON-NLS-2$
						.put("complexity", method.complexity).put("path", method.path).put("line", method.line))); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
		return ranked;
	}

	/** Parses without bindings, which is all a count needs and keeps large projects affordable. */
	static Measured measure(ICompilationUnit unit) throws JavaModelException {
		String source = unit.getSource();
		Measured measured = new Measured();
		if (source == null) {
			return measured;
		}
		measured.lines = (int) source.lines().count();
		measured.codeLines = (int) source.lines().filter(line -> !line.isBlank()).count();
		ASTParser parser = ASTParser.newParser(AST.getJLSLatest());
		parser.setKind(ASTParser.K_COMPILATION_UNIT);
		parser.setSource(unit);
		parser.setResolveBindings(false);
		CompilationUnit ast = (CompilationUnit) parser.createAST(null);
		String path = unit.getResource() == null ? unit.getPath().toString() : unit.getResource().getFullPath().toString();
		String packageName = ast.getPackage() == null ? "" : ast.getPackage().getName().getFullyQualifiedName() + "."; //$NON-NLS-1$ //$NON-NLS-2$
		ast.accept(new ASTVisitor() {
			private final List<String> enclosing = new ArrayList<>();

			@Override
			public boolean preVisit2(ASTNode node) {
				if (node instanceof AbstractTypeDeclaration type) {
					enclosing.add(type.getName().getIdentifier());
					String name = packageName + String.join("$", enclosing); //$NON-NLS-1$
					int methods = 0;
					for (Object declaration : type.bodyDeclarations()) {
						if (declaration instanceof MethodDeclaration) {
							methods++;
						}
					}
					measured.types.add(new TypeSize(name, lines(ast, node), methods, path, ast.getLineNumber(type.getName().getStartPosition())));
				} else if (node instanceof MethodDeclaration method && method.getBody() != null) {
					String owner = packageName + String.join("$", enclosing); //$NON-NLS-1$
					measured.methods.add(new MethodSize(owner + "#" + method.getName().getIdentifier(), lines(ast, node), //$NON-NLS-1$
							complexity(method), path, ast.getLineNumber(method.getName().getStartPosition()), isTest(method)));
				}
				return true;
			}

			@Override
			public void postVisit(ASTNode node) {
				if (node instanceof AbstractTypeDeclaration) {
					enclosing.remove(enclosing.size() - 1);
				}
			}
		});
		return measured;
	}

	private static int lines(CompilationUnit ast, ASTNode node) {
		return ast.getLineNumber(node.getStartPosition() + node.getLength() - 1) - ast.getLineNumber(node.getStartPosition()) + 1;
	}

	private static boolean isTest(MethodDeclaration method) {
		for (Object modifier : method.modifiers()) {
			if (modifier instanceof IExtendedModifier extended && extended.isAnnotation()
					&& TEST_ANNOTATION.matcher(((org.eclipse.jdt.core.dom.Annotation) modifier).getTypeName()
							.getFullyQualifiedName()).matches()) {
				return true;
			}
		}
		return false;
	}

	/** McCabe's count: one plus each branch, loop, case, catch, conditional and short-circuit operator. */
	static int complexity(MethodDeclaration method) {
		int[] count = { 1 };
		method.getBody().accept(new ASTVisitor() {
			@Override
			public boolean visit(AnonymousClassDeclaration node) {
				return false;
			}

			@Override
			public boolean visit(org.eclipse.jdt.core.dom.TypeDeclarationStatement node) {
				return false;
			}

			@Override
			public boolean visit(IfStatement node) {
				count[0]++;
				return true;
			}

			@Override
			public boolean visit(ForStatement node) {
				count[0]++;
				return true;
			}

			@Override
			public boolean visit(EnhancedForStatement node) {
				count[0]++;
				return true;
			}

			@Override
			public boolean visit(WhileStatement node) {
				count[0]++;
				return true;
			}

			@Override
			public boolean visit(DoStatement node) {
				count[0]++;
				return true;
			}

			@Override
			public boolean visit(SwitchCase node) {
				if (!node.isDefault()) {
					count[0]++;
				}
				return true;
			}

			@Override
			public boolean visit(CatchClause node) {
				count[0]++;
				return true;
			}

			@Override
			public boolean visit(ConditionalExpression node) {
				count[0]++;
				return true;
			}

			@Override
			public boolean visit(InfixExpression node) {
				if (node.getOperator() == InfixExpression.Operator.CONDITIONAL_AND
						|| node.getOperator() == InfixExpression.Operator.CONDITIONAL_OR) {
					count[0] += 1 + node.extendedOperands().size();
				}
				return true;
			}
		});
		return count[0];
	}

	record TypeSize(String name, int lines, int methods, String path, int line) {
	}

	record MethodSize(String name, int lines, int complexity, String path, int line, boolean test) {
	}

	static final class Measured {
		int lines;
		int codeLines;
		final List<TypeSize> types = new ArrayList<>();
		final List<MethodSize> methods = new ArrayList<>();
	}

	private static final class Totals {
		int files;
		int lines;
		int codeLines;
		int types;
		int methods;
		int testFiles;
		int testLines;
		int testMethods;

		void add(Measured measured, boolean test) {
			if (test) {
				testFiles++;
				testLines += measured.lines;
				return;
			}
			files++;
			lines += measured.lines;
			codeLines += measured.codeLines;
			types += measured.types.size();
			methods += measured.methods.size();
		}

		void merge(Totals other) {
			files += other.files;
			lines += other.lines;
			codeLines += other.codeLines;
			types += other.types;
			methods += other.methods;
			testFiles += other.testFiles;
			testLines += other.testLines;
			testMethods += other.testMethods;
		}

		JsonObject json() {
			return new JsonObject().put("files", files).put("lines", lines).put("codeLines", codeLines) //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
					.put("types", types).put("methods", methods).put("testFiles", testFiles) //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
					.put("testLines", testLines).put("testMethods", testMethods); //$NON-NLS-1$ //$NON-NLS-2$
		}
	}
}
