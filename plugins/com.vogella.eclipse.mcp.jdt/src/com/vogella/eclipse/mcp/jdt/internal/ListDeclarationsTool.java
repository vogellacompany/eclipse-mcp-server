package com.vogella.eclipse.mcp.jdt.internal;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.core.resources.IContainer;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.Flags;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IField;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IMember;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.IPackageFragment;
import org.eclipse.jdt.core.IPackageFragmentRoot;
import org.eclipse.jdt.core.ISourceRange;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.ITypeHierarchy;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.core.JavaModelException;

import com.vogella.eclipse.mcp.core.IMcpTool;
import com.vogella.eclipse.mcp.core.McpToolException;
import com.vogella.eclipse.mcp.core.McpToolResult;
import com.vogella.eclipse.mcp.core.ToolArguments;
import com.vogella.eclipse.mcp.core.ToolErrors;
import com.vogella.eclipse.mcp.core.json.JsonArray;
import com.vogella.eclipse.mcp.core.json.JsonObject;

/**
 * Lists the declarations of a project and says which of them a registry keeps alive.
 */
public final class ListDeclarationsTool implements IMcpTool {

	private static final String DEAD = "dead";

	private static final String LIVE = "live-via-registry";

	private static final String UNDECIDABLE = "undecidable";

	/** The apiTier of a member no other package can name, whatever its package exports. */
	private static final String NOT_VISIBLE = "not-visible";

	private static final Set<String> KINDS = Set.of("types", "methods", "fields");

	private static final int MAX_REFLECTION_FILES = 4000;

	private static final String EXTENSION_FACTORY = "org.eclipse.core.runtime.IExecutableExtensionFactory";

	@Override
	public String getName() {
		return "eclipse_list_declarations";
	}

	@Override
	public String getDescription() {
		return "Lists types, methods or fields declared in project source, with deprecation marks and a registryStatus: 'dead' means only that no extension registry, e4 model or reflection literal names it, as for most ordinary code; else 'live-via-registry' or 'undecidable'. To find unused or dead code pass unreferenced true with status dead, which keeps the declarations no workspace source refers to; dependency injection and callers outside the workspace are not seen.";
	}

	@Override
	public String getInputSchema() {
		return """
				{
				  "type": "object",
				  "properties": {
				    "project":    {"type":"string","description":"Omit this and 'projects' for all Java projects."},
				    "projects":   {"type":"array","items":{"type":"string"}},
				    "typeNames":  {"type":"array","items":{"type":"string"},"description":"Report only these qualified types."},
				    "kinds":      {"type":"array","items":{"type":"string","enum":["types","methods","fields"]},"default":["types"]},
				    "visibility": {"type":"array","items":{"type":"string","enum":["public","protected","package","private"]},"description":"Omit for all."},
				    "status":     {"type":"string","enum":["dead","live-via-registry","undecidable","all"],"default":"all","description":"Filter by registryStatus."},
				    "unreferenced":{"type":"boolean","default":false,"description":"Only declarations without a source reference in the workspace, apart from overriding methods, grouped by file; those a framework calls (injection annotations, plugin.xml, e4xmi) are only counted, as calledByFrameworks; registryStatus is given only when not dead. Slow; an answer with nextOffset is not complete."},
				    "offset":     {"type":"integer","default":0,"minimum":0,"description":"With unreferenced: the nextOffset of the previous answer, to continue."},
				    "deprecated": {"type":"string","enum":["all","yes","no","forRemoval","annotationOnly","javadocOnly"],"default":"all","description":"'yes' is annotation or Javadoc tag; 'annotationOnly'/'javadocOnly' find mismatches."},
				    "includeTest":{"type":"boolean","default":false,"description":"Include test source folders."},
				    "includeReflection":{"type":"boolean","default":true,"description":"Count Class.forName and loadClass literals as registry positions."},
				    "maxResults": {"type":"integer","default":500,"minimum":1,"maximum":5000},
				    """ + JavaModelSupport.refreshProperty("Refresh external file changes in the whole workspace first.") + """
				  },
				  "additionalProperties": false
				}""";
	}

	@Override
	public McpToolResult call(Map<String, Object> arguments, IProgressMonitor monitor) throws McpToolException {
		ToolArguments args = ToolArguments.of(arguments);
		List<String> names = names(arguments, args);
		List<String> kinds = strings(arguments, "kinds");
		if (kinds.isEmpty()) {
			kinds = List.of("types");
		}
		for (String kind : kinds) {
			if (!KINDS.contains(kind)) {
				return McpToolResult.error("Unknown kind '%s', expected types, methods or fields.".formatted(kind));
			}
		}
		Set<String> visibility = new LinkedHashSet<>(strings(arguments, "visibility"));
		String status = args.getString("status", "all");
		String deprecated = args.getString("deprecated", "all");
		boolean includeTest = args.getBoolean("includeTest", false);
		boolean includeReflection = args.getBoolean("includeReflection", true);
		int maxResults = args.getInt("maxResults", 500, 1, 5000);

		List<IJavaProject> projects = new ArrayList<>();
		if (names.isEmpty()) {
			// every open Java project; naming projects is worth it because this walks every unit it is given
			for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
				IJavaProject javaProject = JavaCore.create(project);
				if (project.isAccessible() && javaProject != null && javaProject.exists()) {
					projects.add(javaProject);
				}
			}
		}
		for (String name : names) {
			IProject project = ResourcesPlugin.getWorkspace().getRoot().getProject(name);
			if (!project.isAccessible()) {
				return ToolErrors.noOpenProject(name);
			}
			IJavaProject javaProject = JavaCore.create(project);
			if (javaProject == null || !javaProject.exists()) {
				return McpToolResult.error("'%s' is not a Java project, so it declares nothing to list."
						.formatted(name));
			}
			projects.add(javaProject);
		}

		try {
			List<String> typeNames = strings(arguments, "typeNames");
			JavaModelSupport.Refreshed refreshed = JavaModelSupport.refreshUnlessSkipped(args, null, monitor);
			RegistryIndex index = RegistryIndex.build(monitor);
			Unreferenced unreferenced = args.getBoolean("unreferenced", false)
					? new Unreferenced(args.getInt("offset", 0, 0, Integer.MAX_VALUE), maxResults, kinds.size() > 1, monitor)
					: null;
			List<IPackageFragmentRoot> roots = sourceRoots(projects, includeTest);
			if (includeReflection) {
				index.indexReflection(containers(roots), MAX_REFLECTION_FILES, monitor);
			}
			if (!typeNames.isEmpty()) {
				return McpToolResult.of(refreshed.report(reportNamed(typeNames, projects, index, kinds, visibility, status,
						deprecated, unreferenced, maxResults, includeReflection, monitor)).toString());
			}
			return McpToolResult.of(refreshed.report(report(roots, index, kinds, visibility, status, deprecated, unreferenced, maxResults,
					includeReflection, monitor)).toString());
		} catch (JavaModelException e) {
			throw new McpToolException("Could not read the Java model", e);
		} catch (CoreException e) {
			throw new McpToolException("Could not read the workspace", e);
		}
	}

	/**
	 * Reports named types directly, sharing one registry index build across all of them.
	 */
	private JsonObject reportNamed(List<String> typeNames, List<IJavaProject> projects, RegistryIndex index,
			List<String> kinds, Set<String> visibility, String status, String deprecated, Unreferenced unreferenced, int maxResults, boolean includeReflection,
			IProgressMonitor monitor) throws CoreException, McpToolException {
		LineIndex lines = new LineIndex();
		PackageExports exports = new PackageExports();
		Set<String> workspaceBundles = workspaceBundles();
		JsonArray declarations = new JsonArray();
		JsonArray unresolved = new JsonArray();
		int total = 0;
		for (String name : typeNames) {
			if (monitor.isCanceled()) {
				return new JsonObject().put("cancelled", Boolean.TRUE);
			}
			if (unreferenced != null && unreferenced.hasStopped()) {
				break;
			}
			IType type;
			try {
				type = JavaModelSupport.findType(name, projects, monitor);
			} catch (ToolInputException e) {
				unresolved.add(name);
				continue;
			}
			if (type.isBinary()) {
				unresolved.add(name);
				continue;
			}
			total += collect(type, index, kinds, visibility, status, deprecated, unreferenced, maxResults, declarations, lines, exports,
					workspaceBundles, monitor);
		}
		JsonObject result = new JsonObject().put("kinds", JsonArray.of(kinds))
				.put("status", status)
				.put("total", Integer.valueOf(total))
				.put("truncated", Boolean.valueOf(total > declarations.size()))
				.put("declarations", declarations);
		if (!unresolved.isEmpty()) {
			result.put("unresolved", unresolved)
					.put("unresolvedNote",
							"These names did not resolve to a source type in this workspace. A binary type is not reported, because this tool is about source a project declares.");
		}
		addSearchLimits(result, unreferenced);
		if (unreferenced == null || !unreferenced.continues()) {
			addCaveats(result, index, includeReflection, List.of());
		}
		return result;
	}

	private JsonObject report(List<IPackageFragmentRoot> roots, RegistryIndex index, List<String> kinds,
			Set<String> visibility, String status, String deprecated, Unreferenced unreferenced, int maxResults, boolean includeReflection, IProgressMonitor monitor)
			throws CoreException {
		LineIndex lines = new LineIndex();
		PackageExports exports = new PackageExports();
		Set<String> workspaceBundles = workspaceBundles();
		JsonArray declarations = new JsonArray();
		int total = 0;
		for (IPackageFragmentRoot root : roots) {
			for (IJavaElement child : root.getChildren()) {
				if (monitor.isCanceled()) {
					return new JsonObject().put("cancelled", Boolean.TRUE);
				}
				if (!(child instanceof IPackageFragment fragment) || unreferenced != null && unreferenced.hasStopped()) {
					continue;
				}
				for (ICompilationUnit unit : fragment.getCompilationUnits()) {
					if (unreferenced != null && unreferenced.hasStopped()) {
						break;
					}
					for (IType type : unit.getTypes()) {
						total += collect(type, index, kinds, visibility, status, deprecated, unreferenced, maxResults, declarations, lines,
								exports, workspaceBundles, monitor);
					}
				}
			}
		}
		List<String> projectNames = projectNames(roots);
		JsonObject result = new JsonObject().put("kinds", JsonArray.of(kinds))
				.put("status", status)
				.put("total", Integer.valueOf(total))
				.put("truncated", Boolean.valueOf(total > declarations.size()))
				.put("projects", JsonArray.of(projectNames))
				.put("declarations", declarations);
		addSearchLimits(result, unreferenced);
		if (unreferenced == null || !unreferenced.continues()) {
			addCaveats(result, index, includeReflection, projectNames);
		}
		return result;
	}

	/** Returns how many declarations matched, which is not how many were reported. */
	private int collect(IType type, RegistryIndex index, List<String> kinds, Set<String> visibility, String status, String deprecated,
			Unreferenced unreferenced, int maxResults, JsonArray into, LineIndex lines, PackageExports exports, Set<String> workspaceBundles,
			IProgressMonitor monitor) throws CoreException {
		int matched = 0;
		String verdict = verdict(type, index, null);
		Api api = api(type, exports, workspaceBundles);
		if (kinds.contains("types")) {
			matched += consider(type, type.getFullyQualifiedName(), "type", verdict, index, visibility, status,
					deprecated, unreferenced, maxResults, into, lines, api, monitor);
		}
		if (kinds.contains("methods")) {
			for (IMethod method : type.getMethods()) {
				matched += consider(method, name(type, method), "method", verdict, index, visibility, status,
						deprecated, unreferenced, maxResults, into, lines, api, monitor);
			}
		}
		if (kinds.contains("fields")) {
			for (IField field : type.getFields()) {
				matched += consider(field, name(type, field), "field", verdict, index, visibility, status,
						deprecated, unreferenced, maxResults, into, lines, api, monitor);
			}
		}
		for (IType nested : type.getTypes()) {
			matched += collect(nested, index, kinds, visibility, status, deprecated, unreferenced, maxResults, into, lines, exports,
					workspaceBundles, monitor);
		}
		return matched;
	}

	/** Whether a registry file names the member, or the type whose constructor it is, which the framework then calls. */
	private static boolean isInRegistry(IMember member, String name, RegistryIndex index) throws JavaModelException {
		return !index.evidenceFor(name).isEmpty() || member instanceof IMethod method && method.isConstructor()
				&& !index.evidenceFor(method.getDeclaringType().getFullyQualifiedName()).isEmpty();
	}

	private int consider(IMember member, String name, String kind, String enclosingVerdict, RegistryIndex index,
			Set<String> visibility, String status, String deprecated, Unreferenced unreferenced, int maxResults, JsonArray into,
			LineIndex lines, Api api,
			IProgressMonitor monitor) throws CoreException {
		String visible = visibility(member);
		if (!visibility.isEmpty() && !visibility.contains(visible)) {
			return 0;
		}
		// before the registry verdict, which is the expensive one
		Deprecation deprecation = Deprecation.of(member);
		if (!deprecation.matches(deprecated)) {
			return 0;
		}
		String verdict = "type".equals(kind) ? enclosingVerdict : verdict(member, index, enclosingVerdict);
		if (!"all".equals(status) && !status.equals(verdict)) {
			return 0;
		}
		if (unreferenced != null && !unreferenced.accepts(member, isInRegistry(member, name, index))) {
			return 0;
		}
		if (into.size() >= maxResults) {
			return 1;
		}
		if (!api.authoritative() && !visibleOutsidePackage(member)) {
			api = new Api(NOT_VISIBLE, true, null);
		}
		IResource resource = member.getResource();
		JsonObject entry = new JsonObject().put("name", name)
				.put("kind", kind)
				.put("file", resource == null ? null : resource.getFullPath().toString())
				.put("line", Integer.valueOf(line(member, resource, lines)))
				.put("visibility", visible)
				.put("registryStatus", verdict)
				.put("apiTier", api.tier())
				.put("searchIsAuthoritative", api.authoritative());
		if (api.friends() != null) {
			JsonArray friends = JsonArray.of(api.friends());
			entry.put("friends", friends);
		}
		Object restrictions = "type".equals(kind) ? apiRestrictions((IType) member) : null;
		if (restrictions != null) {
			entry.put("apiRestrictions", restrictions);
		}
		JsonArray evidence = evidence(member, index, name, monitor);
		if (!evidence.isEmpty()) {
			entry.put("registryEvidence", evidence);
		}
		JsonArray typeTests = new JsonArray();
		for (RegistryIndex.Evidence test : index.typeTestsFor(name)) {
			typeTests.add(new JsonObject().put("file", test.file())
					.put("xpathOrHeader", test.position()));
		}
		if (!typeTests.isEmpty()) {
			entry.put("typeTests", typeTests)
					.put("typeTestNote",
							"Named by an instanceof test in an enablement expression, which is not instantiation and does not make it live. Deleting it breaks the expression silently: it stops matching rather than failing to compile.");
		}
		deprecation.describe(entry);
		if (unreferenced != null) {
			if (DEAD.equals(verdict)) {
				entry.remove("registryStatus");
			}
			unreferenced.report(member, entry);
		} else {
			into.add(entry);
		}
		return 1;
	}

	private record Api(String tier, boolean authoritative, List<String> friends) {
	}

	/**
	 * What the declaring package's export says a workspace search can prove: it is authoritative only
	 * when the package is not exported, is x-internal, or every x-friends bundle is a project here.
	 */
	private static Api api(IType type, PackageExports exports, Set<String> workspaceBundles) {
		PackageExports.Export export = exports.of(type.getJavaProject().getProject(),
				type.getPackageFragment().getElementName());
		// both x-internal and x-friends rest on compile time access rules, not on anything OSGi enforces at runtime
		boolean authoritative = PackageExports.NOT_EXPORTED.equals(export.tier())
				|| PackageExports.INTERNAL.equals(export.tier());
		List<String> friends = null;
		if (PackageExports.FRIENDS.equals(export.tier())) {
			friends = export.friends();
			authoritative = !export.friends().isEmpty() && workspaceBundles.containsAll(export.friends());
		}
		return new Api(export.tier(), authoritative, friends);
	}

	/** The bundle symbolic names this workspace has open, for the x-friends check. */
	private static Set<String> workspaceBundles() {
		Set<String> names = new LinkedHashSet<>();
		for (IProject project : ResourcesPlugin.getWorkspace().getRoot().getProjects()) {
			if (project.isAccessible()) {
				names.add(project.getName());
			}
		}
		return names;
	}

	/**
	 * The PDE API Tools javadoc tags on a type. A type in a public package tagged
	 * {@code @noreference} is documented as not for consumption, so no references
	 * means more there than it does for untagged public API.
	 */
	private static JsonArray apiRestrictions(IType type) {
		try {
			ISourceRange range = type.getJavadocRange();
			if (range == null || type.getCompilationUnit() == null) {
				return null;
			}
			String source = type.getCompilationUnit().getSource();
			if (source == null || range.getOffset() + range.getLength() > source.length()) {
				return null;
			}
			String javadoc = source.substring(range.getOffset(), range.getOffset() + range.getLength());
			JsonArray tags = new JsonArray();
			for (String tag : new String[] { "@noreference", "@noextend", "@noimplement", "@noinstantiate",
					"@nooverride" }) {
				if (javadoc.contains(tag)) {
					tags.add(tag.substring(1));
				}
			}
			return !tags.isEmpty() ? tags : null;
		} catch (JavaModelException e) {
			return null;
		}
	}

	/**
	 * A member of a type some runtime instantiates cannot be called dead here: the
	 * framework holds the instance and calls whatever its contract says, and no
	 * declaration list can see that.
	 */
	private String verdict(IMember member, RegistryIndex index, String enclosingVerdict) {
		String name = member instanceof IType type ? type.getFullyQualifiedName()
				: name(member.getDeclaringType(), member);
		List<RegistryIndex.Evidence> evidence = index.evidenceFor(name);
		boolean unjudgeable = false;
		for (RegistryIndex.Evidence one : evidence) {
			// an unsatisfied basedOn does not demote: it is a single-valued hint some real schemas cannot express
			// (decorators say ILabelDecorator, lightweight ones implement ILightweightLabelDecorator)
			if (one.schemaKnown()) {
				return LIVE;
			}
			unjudgeable = true;
		}
		if (unjudgeable) {
			return UNDECIDABLE;
		}
		if (enclosingVerdict != null && !DEAD.equals(enclosingVerdict)) {
			return UNDECIDABLE;
		}
		return DEAD;
	}

	private JsonArray evidence(IMember member, RegistryIndex index, String name, IProgressMonitor monitor)
			throws CoreException {
		JsonArray array = new JsonArray();
		for (RegistryIndex.Evidence one : index.evidenceFor(name)) {
			JsonObject entry = new JsonObject().put("kind", one.kind())
					.put("file", one.file())
					.put("xpathOrHeader", one.position())
					.put("schemaAttribute", one.schemaAttribute())
					.put("basedOn", one.basedOn())
					.put("basedOnSatisfied", satisfies(named(member, one), one.basedOn(), monitor))
					.put("schemaKnown", Boolean.valueOf(one.schemaKnown()));
			if (one.namedType() != null) {
				entry.put("namedType", one.namedType());
			}
			array.add(entry);
		}
		return array;
	}

	/** The nested type a position names, so basedOn is checked against it rather than the enclosing type. */
	private static IMember named(IMember member, RegistryIndex.Evidence one) {
		if (one.namedType() == null || !(member instanceof IType type)) {
			return member;
		}
		IType nested = type;
		for (String segment : one.namedType().substring(type.getFullyQualifiedName().length() + 1).split("\\$")) {
			nested = nested.getType(segment);
		}
		return nested.exists() ? nested : member;
	}

	/**
	 * Whether the class really is what the schema said it would be, since a stale registry entry keeps nothing alive.
	 */
	private Boolean satisfies(IMember member, String basedOn, IProgressMonitor monitor) throws CoreException {
		if (basedOn == null || !(member instanceof IType type)) {
			return null;
		}
		Set<String> required = new LinkedHashSet<>();
		for (String part : basedOn.split(":")) {
			if (!part.isBlank()) {
				required.add(part.trim());
			}
		}
		if (required.isEmpty()) {
			return null;
		}
		Set<String> supertypes = new LinkedHashSet<>();
		// getAllSupertypes does not report the type itself
		supertypes.add(type.getFullyQualifiedName());
		ITypeHierarchy hierarchy = type.newSupertypeHierarchy(monitor);
		for (IType supertype : hierarchy.getAllSupertypes(type)) {
			supertypes.add(supertype.getFullyQualifiedName());
		}
		if (supertypes.contains(EXTENSION_FACTORY)) {
			// class="a.b.Factory:product": basedOn describes what the factory produces
			return null;
		}
		for (String name : required) {
			if (supertypes.contains(name)) {
				continue;
			}
			// an unresolvable supertype cannot refute anything, and calling live code dead is the one wrong answer
			if (type.getJavaProject().findType(name) == null) {
				return null;
			}
			return Boolean.FALSE;
		}
		return Boolean.TRUE;
	}

	private static void addSearchLimits(JsonObject result, Unreferenced unreferenced) {
		if (unreferenced == null) {
			return;
		}
		result.remove("declarations");
		result.put("truncated", Boolean.valueOf(unreferenced.nextOffset() >= 0)).put("files", unreferenced.files());
		if (unreferenced.nextOffset() >= 0) {
			result.put("nextOffset", Integer.valueOf(unreferenced.nextOffset()));
		}
		if (unreferenced.calledByFrameworks() > 0) {
			result.put("calledByFrameworks", Integer.valueOf(unreferenced.calledByFrameworks()));
		}
		if (unreferenced.continues()) {
			return;
		}
		List<String> closed = unreferenced.closedProjects();
		if (!closed.isEmpty()) {
			result.put("closedProjects", JsonArray.of(closed.stream().limit(20).toList()))
					.put("closedProjectsNote",
							"%d closed projects were not searched and may use these declarations, as the sources of another platform would."
									.formatted(Integer.valueOf(closed.size())));
		}
	}

	private static void addCaveats(JsonObject result, RegistryIndex index, boolean includeReflection,
			List<String> projects) {
		JsonArray caveats = new JsonArray();
		if (!includeReflection) {
			caveats.add("Reflection was not scanned, so a class loaded only through Class.forName is reported dead.");
		} else if (!index.dynamicReflection().isEmpty()) {
			JsonArray sites = new JsonArray();
			for (String site : index.dynamicReflection().subList(0,
					Math.min(20, index.dynamicReflection().size()))) {
				sites.add(site);
			}
			result.put("dynamicReflectionSites", sites);
			caveats.add(
					"%d reflective loads build the class name at runtime, which no static analysis resolves. Every 'dead' verdict here is provisional."
							.formatted(Integer.valueOf(index.dynamicReflection().size())));
		}
		if (index.reflectionCapped()) {
			caveats.add("The reflection scan stopped at %d files, so later files were not read."
					.formatted(Integer.valueOf(index.reflectionFilesScanned())));
		}
		Set<String> unknownPoints = index.pointsWithoutSchema(projects);
		if (!unknownPoints.isEmpty()) {
			JsonArray points = new JsonArray();
			for (String point : List.copyOf(unknownPoints).subList(0, Math.min(20, unknownPoints.size()))) {
				points.add(point);
			}
			result.put("extensionPointsWithoutSchema", points);
			caveats.add(
					"%d extension points these projects contribute to are declared outside this workspace, so their schemas could not be read. Class-looking attribute values under those points are reported as undecidable rather than judged."
							.formatted(Integer.valueOf(unknownPoints.size())));
		}
		caveats.add(
				"searchIsAuthoritative rests on a declared access rule, not on runtime enforcement: x-internal and x-friends are checked by JDT and PDE when consumers compile, and OSGi exports the package either way, so a consumer that ignores the rule is still possible.");
		caveats.add(
				"apiTier qualifies every verdict: 'dead' in a public-api package proves nothing, because consumers may exist outside this workspace entirely, while 'dead' where searchIsAuthoritative is true has nowhere else to hide.");
		caveats.add(
				"'dead' means no registry position this tool understands names it. Confirm with eclipse_find_references before deleting anything, and remember that neither answers whether the code is reachable.");
		result.put("caveats", caveats);
	}

	private static List<String> projectNames(List<IPackageFragmentRoot> roots) {
		Set<String> names = new LinkedHashSet<>();
		for (IPackageFragmentRoot root : roots) {
			names.add(root.getJavaProject().getElementName());
		}
		return List.copyOf(names);
	}

	private static List<IPackageFragmentRoot> sourceRoots(List<IJavaProject> projects, boolean includeTest)
			throws JavaModelException {
		List<IPackageFragmentRoot> roots = new ArrayList<>();
		for (IJavaProject project : projects) {
			for (IPackageFragmentRoot root : project.getPackageFragmentRoots()) {
				// source only keeps copies inside built jars out of the list
				if (root.getKind() != IPackageFragmentRoot.K_SOURCE) {
					continue;
				}
				IClasspathEntry entry = root.getRawClasspathEntry();
				if (!includeTest && entry != null && entry.isTest()) {
					continue;
				}
				roots.add(root);
			}
		}
		return roots;
	}

	private static List<IContainer> containers(List<IPackageFragmentRoot> roots) {
		List<IContainer> containers = new ArrayList<>();
		for (IPackageFragmentRoot root : roots) {
			if (root.getResource() instanceof IContainer container) {
				containers.add(container);
			}
		}
		return containers;
	}

	private static String name(IType type, IMember member) {
		return type == null ? member.getElementName() : type.getFullyQualifiedName() + "#" + member.getElementName();
	}

	private static int line(IMember member, IResource resource, LineIndex lines) {
		try {
			return member.getNameRange() == null ? -1 : lines.lineOf(resource, member.getNameRange().getOffset());
		} catch (JavaModelException e) {
			return -1;
		}
	}

	/** Whether the member and every type around it are public or protected. */
	private static boolean visibleOutsidePackage(IMember member) throws JavaModelException {
		for (IMember current = member; current != null; current = current.getDeclaringType()) {
			String visible = visibility(current);
			if ("private".equals(visible) || "package".equals(visible)) {
				return false;
			}
		}
		return true;
	}

	private static String visibility(IMember member) throws JavaModelException {
		int flags = member.getFlags();
		IType declaring = member.getDeclaringType();
		// public without saying so in the source
		boolean implicit = declaring != null && declaring.isInterface() && !Flags.isPrivate(flags)
				|| member instanceof IField field && field.isEnumConstant();
		if (Flags.isPublic(flags) || implicit) {
			return "public";
		}
		if (Flags.isProtected(flags)) {
			return "protected";
		}
		if (Flags.isPrivate(flags)) {
			return "private";
		}
		return "package";
	}

	private static List<String> names(Map<String, Object> arguments, ToolArguments args) {
		List<String> names = new ArrayList<>(strings(arguments, "projects"));
		String single = args.getString("project");
		if (single != null && !names.contains(single)) {
			names.add(single);
		}
		return names;
	}

	private static List<String> strings(Map<String, Object> arguments, String name) {
		List<String> values = new ArrayList<>();
		if (arguments.get(name) instanceof List<?> list) {
			for (Object value : list) {
				if (value != null && !String.valueOf(value).isBlank()) {
					values.add(String.valueOf(value).trim());
				}
			}
		}
		return values;
	}
}
