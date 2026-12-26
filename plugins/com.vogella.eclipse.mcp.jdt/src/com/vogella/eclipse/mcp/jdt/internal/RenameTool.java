package com.vogella.eclipse.mcp.jdt.internal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IField;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IMember;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.IPackageFragment;
import org.eclipse.jdt.core.IPackageFragmentRoot;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.JavaConventions;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.refactoring.IJavaRefactorings;
import org.eclipse.jdt.core.refactoring.descriptors.JavaRefactoringDescriptor;
import org.eclipse.jdt.core.refactoring.descriptors.MoveDescriptor;
import org.eclipse.jdt.core.refactoring.descriptors.RenameJavaElementDescriptor;
import org.eclipse.ltk.core.refactoring.Change;
import org.eclipse.ltk.core.refactoring.CompositeChange;
import org.eclipse.ltk.core.refactoring.PerformChangeOperation;
import org.eclipse.ltk.core.refactoring.Refactoring;
import org.eclipse.ltk.core.refactoring.RefactoringCore;
import org.eclipse.ltk.core.refactoring.RefactoringStatus;
import org.eclipse.ltk.core.refactoring.RefactoringStatusEntry;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Renames a Java element, or moves a type to another package, through the JDT refactoring engine.
 */
public final class RenameTool implements IMcpTool {

	private static final List<String> KINDS = List.of("auto", "type", "method", "field", "package", "compilationUnit");

	@Override
	public String getName() {
		return "eclipse_rename";
	}

	@Override
	public String getDescription() {
		return "Renames a Java type, method, field, package or compilation unit via JDT refactoring, or moves a type to another package with targetPackage, updating references workspace-wide. MODIFIES SOURCE FILES; a dry run unless dryRun is false.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "typeName":    {"type":"string","description":"Fully qualified type (declaring type with memberName), or the package name."},
				    "symbol":         {"type":"string","description":"Instead of typeName, memberName and paramTypes: Foo, com.x.Foo#bar(String), Foo/bar or Foo::bar; an ambiguous name answers candidates."},
				    "memberName":  {"type":"string","description":"Method or field; an overloaded method is refused."},
				    "newName":     {"type":"string","description":"New simple name."},
				    "targetPackage": {"type":"string","description":"Instead of newName: moves the top-level type's file there, in the same source folder; a missing package is created."},
				    "project":     {"type":"string","description":"Resolves and scopes; default workspace."},
				    "kind":        {"type":"string","enum":["auto","type","method","field","package","compilationUnit"],"default":"auto"},
				    "updateReferences":      {"type":"boolean","default":true,"description":"False leaves references as they are, which breaks them unless there are none."},
				    "updateQualifiedNames":  {"type":"boolean","description":"Also textually update qualified names in non-Java files; for a move true by default, in plugin.xml, *.e4xmi and other XML files."},
				    "renameGettersAndSetters": {"type":"boolean","default":false},
				    "dryRun":      {"type":"boolean","default":true}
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
		// the processors read jdt.ui preferences, which are unregistered headless
		OrganizeImportsTool.ensureCodeStylePreferences();
		ToolArguments args = ToolArguments.of(arguments);
		String typeName = args.getString("typeName");
		String newName = args.getString("newName");
		String targetPackage = args.getString("targetPackage");
		if (typeName == null || (newName == null) == (targetPackage == null)) {
			return McpToolResult.error("Give 'typeName' and either 'newName' or 'targetPackage'.");
		}
		String memberName = args.getString("memberName");
		if (targetPackage != null && memberName != null) {
			return McpToolResult.error("'targetPackage' moves a type, not a member.");
		}
		String projectName = args.getString("project");
		boolean dryRun = args.getBoolean("dryRun", true);

		IJavaElement element;
		try {
			List<IJavaProject> projects = JavaModelSupport.javaProjects(projectName);
			if (projects.isEmpty()) {
				return McpToolResult.error("The workspace contains no open Java project.");
			}
			JavaModelSupport.refresh(projectName, monitor);
			element = resolve(typeName, memberName, JavaModelSupport.paramTypes(arguments),
					args.getString("kind", "auto"), projects);
		} catch (ToolInputException e) {
			return McpToolResult.error(e.getMessage());
		}
		// the refactoring engine dereferences a binary type's missing compilation unit
		String binary = binaryReason(element);
		if (binary != null) {
			return McpToolResult.error(binary);
		}
		if (targetPackage != null) {
			return move(element, targetPackage, args, projectName, dryRun, monitor);
		}
		String refactoringId = refactoringIdOf(element);
		if (refactoringId == null) {
			return McpToolResult.error("Renaming %s is not supported.".formatted(element.getClass().getSimpleName()));
		}

		RenameJavaElementDescriptor descriptor = (RenameJavaElementDescriptor) RefactoringCore
				.getRefactoringContribution(refactoringId).createDescriptor();
		descriptor.setJavaElement(element);
		descriptor.setNewName(newName);
		descriptor.setUpdateReferences(args.getBoolean("updateReferences", true));
		descriptor.setUpdateQualifiedNames(args.getBoolean("updateQualifiedNames", false));
		if (element instanceof IField) {
			boolean accessors = args.getBoolean("renameGettersAndSetters", false);
			descriptor.setRenameGetters(accessors);
			descriptor.setRenameSetters(accessors);
		}
		if (projectName != null) {
			descriptor.setProject(projectName);
		}

		return perform(descriptor, element, new JsonObject().put("newName", newName), dryRun, monitor);
	}

	/** Moves the file of a top-level type, removing a package it created when the move is refused. */
	private static McpToolResult move(IJavaElement element, String targetPackage, ToolArguments args, String projectName,
			boolean dryRun, IProgressMonitor monitor) throws McpToolException {
		if (!(element instanceof IType type) || type.getDeclaringType() != null) {
			return McpToolResult.error("'targetPackage' needs a top-level type.");
		}
		ICompilationUnit unit = type.getCompilationUnit();
		if (!type.equals(unit.findPrimaryType())) {
			return McpToolResult.error("Refused: %s is declared in %s, and only the whole file could be moved."
					.formatted(type.getElementName(), unit.getElementName()));
		}
		IPackageFragment source = (IPackageFragment) unit.getParent();
		if (source.getElementName().equals(targetPackage)) {
			return McpToolResult.error("%s is already in %s.".formatted(type.getElementName(), targetPackage));
		}
		IPackageFragmentRoot root = (IPackageFragmentRoot) source.getParent();
		IJavaProject project = unit.getJavaProject();
		IStatus valid = JavaConventions.validatePackageName(targetPackage, project.getOption(JavaCore.COMPILER_SOURCE, true),
				project.getOption(JavaCore.COMPILER_COMPLIANCE, true));
		if (!targetPackage.isEmpty() && valid.getSeverity() == IStatus.ERROR) {
			return McpToolResult.error("Refused: '%s' is no valid package name. %s".formatted(targetPackage, valid.getMessage()));
		}
		IPackageFragment target = root.getPackageFragment(targetPackage);
		boolean create = !target.exists();
		// JDT overwrites a file of the same name without a word
		if (target.getCompilationUnit(unit.getElementName()).exists()) {
			return McpToolResult.error("Refused: %s already holds %s.".formatted(targetPackage, unit.getElementName()));
		}
		JsonObject details = new JsonObject().put("targetPackage", targetPackage).put("createsPackage", create);
		try {
			describeMove(type, unit, source, details);
		} catch (JavaModelException e) {
			throw new McpToolException("Could not read " + unit.getElementName(), e);
		}
		if (create && dryRun) {
			return McpToolResult.of(details.put("element", JavaModelSupport.describe(element)).put("dryRun", Boolean.TRUE)
					.put("applied", Boolean.FALSE)
					.put("note", "The package does not exist, and JDT checks a move only against an existing one, so the affected files are not known. With dryRun false the package is created and removed again if JDT refuses.")
					.toString());
		}
		boolean done = false;
		List<IPackageFragment> created = new ArrayList<>();
		try {
			for (String name = targetPackage; !name.isEmpty() && !root.getPackageFragment(name).exists(); name = name
					.substring(0, Math.max(0, name.lastIndexOf('.')))) {
				created.add(root.getPackageFragment(name));
			}
			if (create) {
				root.createPackageFragment(targetPackage, false, monitor);
			}
			MoveDescriptor descriptor = (MoveDescriptor) RefactoringCore
					.getRefactoringContribution(IJavaRefactorings.MOVE).createDescriptor();
			descriptor.setProject(projectName != null ? projectName : unit.getJavaProject().getElementName());
			descriptor.setMoveResources(new IFile[0], new IFolder[0], new ICompilationUnit[] { unit });
			descriptor.setDestination(target);
			descriptor.setUpdateReferences(args.getBoolean("updateReferences", true));
			boolean qualified = args.getBoolean("updateQualifiedNames", true);
			descriptor.setUpdateQualifiedNames(qualified);
			if (qualified) {
				descriptor.setFileNamePatterns("*.xml,*.e4xmi,*.exsd");
			}
			McpToolResult result = perform(descriptor, element, details, dryRun, monitor);
			done = !result.isError();
			return result;
		} catch (JavaModelException e) {
			return McpToolResult.error("The package '%s' could not be created: %s".formatted(targetPackage, e.getMessage()));
		} finally {
			if (!done) {
				created.forEach(each -> removeEmpty(each, monitor));
			}
		}
	}

	/** Notes what moves with the type and an exported package it leaves empty. */
	private static void describeMove(IType type, ICompilationUnit unit, IPackageFragment source, JsonObject details)
			throws JavaModelException {
		List<String> others = Arrays.stream(unit.getTypes()).filter(other -> !other.equals(type))
				.map(IType::getElementName).toList();
		if (!others.isEmpty()) {
			details.put("movesWithIt", JsonArray.of(others));
		}
		String tier = new PackageExports().of(unit.getJavaProject().getProject(), source.getElementName()).tier();
		if (source.getCompilationUnits().length == 1 && !PackageExports.NOT_EXPORTED.equals(tier)
				&& !PackageExports.NOT_A_BUNDLE.equals(tier)) {
			details.put("packageBecomesEmpty",
					"The manifest still exports %s; remove it with eclipse_edit_manifest removeExportPackage, or the next build fails."
							.formatted(source.getElementName()));
		}
	}

	private static void removeEmpty(IPackageFragment target, IProgressMonitor monitor) {
		try {
			if (target.exists() && !target.hasChildren() && !target.hasSubpackages()) {
				target.delete(false, monitor);
			}
		} catch (JavaModelException e) {
			// an empty package left behind must not replace the reason of the refusal
		}
	}

	private static McpToolResult perform(JavaRefactoringDescriptor descriptor, IJavaElement element, JsonObject result,
			boolean dryRun, IProgressMonitor monitor) throws McpToolException {
		try {
			// read before the change, after which the element no longer exists
			result.put("element", JavaModelSupport.describe(element));
			RefactoringStatus status = new RefactoringStatus();
			Refactoring refactoring = descriptor.createRefactoring(status);
			if (refactoring == null) {
				return McpToolResult.error("The refactoring could not be created: " + describe(status));
			}
			// conditions first: a rename that would break compilation must not be applied
			status.merge(refactoring.checkAllConditions(monitor));
			if (status.hasError()) {
				return McpToolResult.error("Refused: %s".formatted(describe(status)));
			}

			Change change = refactoring.createChange(monitor);
			result.put("refactoring", descriptor.getID())
					.put("dryRun", dryRun)
					.put("warnings", warnings(status));
			Set<String> files = new LinkedHashSet<>();
			collectFiles(change, files);
			JsonArray affected = JsonArray.of(files);
			result.put("affectedFiles", affected).put("affectedFileCount", files.size());

			if (dryRun) {
				return McpToolResult.of(result.put("applied", Boolean.FALSE).toString());
			}
			// without this the change refuses with "has not been initialialized"
			IProgressMonitor progress = monitor;
			change.initializeValidationData(progress);
			PerformChangeOperation operation = new PerformChangeOperation(change);
			ResourcesPlugin.getWorkspace().run(operation, progress);
			if (!operation.changeExecuted()) {
				return McpToolResult.error("The refactoring was not applied: %s".formatted(operation.getValidationStatus()));
			}
			return McpToolResult.of(result.put("applied", Boolean.TRUE).toString());
		} catch (CoreException e) {
			throw new McpToolException("The refactoring failed", e);
		}
	}

	/**
	 * Collects the files a change touches, walking composites.
	 */
	private static void collectFiles(Change change, Set<String> into) {
		if (change == null) {
			return;
		}
		Object modified = change.getModifiedElement();
		if (modified instanceof IResource resource) {
			into.add(resource.getFullPath().toString());
		} else if (modified instanceof IJavaElement element && element.getResource() != null) {
			into.add(element.getResource().getFullPath().toString());
		}
		if (change instanceof CompositeChange composite) {
			for (Change child : composite.getChildren()) {
				collectFiles(child, into);
			}
		}
	}

	private static IJavaElement resolve(String typeName, String memberName, List<String> paramTypes, String kind,
			List<IJavaProject> projects)
			throws ToolInputException, McpToolException {
		if (!KINDS.contains(kind)) {
			throw new ToolInputException("Unknown kind '%s', expected one of %s.".formatted(kind, String.join(", ", KINDS)));
		}
		if ("package".equals(kind)) {
			for (IJavaProject project : projects) {
				try {
					for (IPackageFragmentRoot root : project.getPackageFragmentRoots()) {
						IPackageFragment fragment = root.getPackageFragment(typeName);
						if (fragment != null && fragment.exists() && !fragment.isReadOnly()) {
							return fragment;
						}
					}
				} catch (CoreException e) {
					throw new McpToolException("Could not read the package fragments of " + project.getElementName(), e);
				}
			}
			throw new ToolInputException("No source package named '%s' in the workspace.".formatted(typeName));
		}
		IType type = JavaModelSupport.findType(typeName, projects);
		if (memberName == null) {
			if ("method".equals(kind) || "field".equals(kind)) {
				throw new ToolInputException("kind '%s' needs a memberName.".formatted(kind));
			}
			return "compilationUnit".equals(kind) ? type.getCompilationUnit() : type;
		}
		List<IMember> members = JavaModelSupport.findMembers(type, memberName);
		if (paramTypes != null) {
			members = JavaModelSupport.withParameters(members, paramTypes, typeName + "#" + memberName);
		}
		if (members.size() > 1) {
			throw new ToolInputException(
					"'%s#%s' is ambiguous, it resolves to %d members. A rename has to name exactly one, so overloaded methods cannot be renamed through this tool."
							.formatted(typeName, memberName, members.size()));
		}
		IMember member = members.get(0);
		if ("method".equals(kind) && !(member instanceof IMethod) || "field".equals(kind) && !(member instanceof IField)
				|| "type".equals(kind)) {
			throw new ToolInputException("'%s#%s' is not a %s.".formatted(typeName, memberName, kind));
		}
		return member;
	}

	/** Returns why the element cannot be renamed because it is compiled, or {@code null}. */
	private static String binaryReason(IJavaElement element) {
		IType type = element instanceof IType declared ? declared
				: (IType) element.getAncestor(IJavaElement.TYPE);
		if (type == null || !type.isBinary()) {
			return null;
		}
		// getElementName, never toString: a package fragment root prints every package it contains
		IJavaElement root = type.getAncestor(IJavaElement.PACKAGE_FRAGMENT_ROOT);
		return "'%s' resolved to a binary type in %s, and renaming or moving needs source. This usually means the name was found in build output rather than in a source project; pass 'project' to scope the resolution."
				.formatted(type.getFullyQualifiedName(), root == null ? "a library" : root.getElementName());
	}

	private static String refactoringIdOf(IJavaElement element) {
		if (element instanceof IType) {
			return IJavaRefactorings.RENAME_TYPE;
		}
		if (element instanceof IMethod) {
			return IJavaRefactorings.RENAME_METHOD;
		}
		if (element instanceof IField) {
			return IJavaRefactorings.RENAME_FIELD;
		}
		if (element instanceof IPackageFragment) {
			return IJavaRefactorings.RENAME_PACKAGE;
		}
		if (element instanceof ICompilationUnit) {
			return IJavaRefactorings.RENAME_COMPILATION_UNIT;
		}
		return null;
	}

	private static JsonArray warnings(RefactoringStatus status) {
		JsonArray warnings = new JsonArray();
		for (RefactoringStatusEntry entry : status.getEntries()) {
			if (entry.isWarning() || entry.isInfo()) {
				warnings.add(entry.getMessage());
			}
		}
		return warnings;
	}

	private static String describe(RefactoringStatus status) {
		StringBuilder text = new StringBuilder();
		for (RefactoringStatusEntry entry : status.getEntries()) {
			if (entry.isFatalError() || entry.isError()) {
				if (text.length() > 0) {
					text.append("; ");
				}
				text.append(entry.getMessage());
			}
		}
		return text.length() == 0 ? status.toString() : text.toString();
	}
}
