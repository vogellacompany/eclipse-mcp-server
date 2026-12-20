# Architecture review, December 2026

A review of this repository done only with the Eclipse MCP tools, first in a desktop IDE and then in a headless IDE running the tools this review added.
The workspace held the 16 Java projects of the server (91,619 lines of Java, 751 types, 5,118 methods, 1,200 test methods).
The findings below are not fixed here; each comes with a proposed fix.

## Tool gaps

| Question | Before | After |
|---|---|---|
| Which projects belong to the product? | `eclipse_list_projects` had no name filter, so every call listed all 565 projects of the workspace | `namePattern` filters the list and the counts |
| How do the bundles depend on each other, are there cycles, what are the layers? | `eclipse_get_project_dependencies` reports resolved classpath entries, transitive ones included, not the declared manifest dependencies | `eclipse_get_bundle_graph`: Require-Bundle, Import-Package and Fragment-Host edges, cycles, layers, exports and x-friends grants |
| What is registered through the extension registry, and does every registered class exist? | Text search in `plugin.xml` files | `eclipse_list_extensions`: points, contributions per point and bundle, and `missingClasses` |
| Where are the large and complex parts, and how much test code is there? | Nothing | `eclipse_get_code_metrics`: sizes per project, largest types, longest and most complex methods, test code counted apart |
| Where is a forbidden API called from our own code? | `eclipse_find_references` across the workspace timed out after 30 seconds | `within` limits the search and its refresh to matching projects; the `Display#syncExec` check answers in about 3 seconds |
| Which code is unused? | `eclipse_list_declarations` reports types as `dead` when no registry names them, `ToolArguments` among them, although most are referenced from Java | Unchanged: needs a reference count or an `unreferenced` filter |
| Which compile problems dominate? | `eclipse_get_problems` lists markers one by one | Unchanged: grouping by message and project would help |
| How well is each bundle covered by tests? | No coverage tool | Unchanged |

## Findings

### Bundle structure

`eclipse_get_bundle_graph` finds no cycle between bundles.
Core is layer 0; basic, jdt, pde, debug, git, gradle, p2, web, server and ai sit on it in layer 1; ui is layer 2 because it requires server; ide is layer 3.
The ui bundle requiring server is the one dependency that runs against the layout in AGENTS.md, where server is the protocol layer and ui a tool provider.
Proposed fix: move what ui uses from server (the preference page's access to `McpServerService` and the lifecycle) behind a core service, so ui and server are siblings.

The only package cycle is `com.vogella.eclipse.mcp.server` with `com.vogella.eclipse.mcp.server.internal` (`EndpointFile.java:32`, `McpServerComponent.java:38` and `:47`).
Proposed fix: move the types the public package needs from `internal` into it, or the other way around.

Every `*.internal` package is `x-friends` to the test bundles, and `com.vogella.eclipse.mcp.ui.internal` also to ide, as intended.

### Tool registration

`eclipse_list_extensions` finds no contributed tool class that is missing.
13 tools have no `toolSet`, all meant to be in every set (`eclipse_list_projects`, `eclipse_get_problems`, `eclipse_build`, `eclipse_import_project`, `eclipse_exit` and their helpers).
A tool that overrides another one with a higher `priority` is not required to carry the same tool set, so an override without one is published even where the tool it replaces would be hidden.
Proposed fix: let `McpToolRegistryTest` check that an override has the tool set and `effect` of the tool it replaces.

### Threading

`eclipse_find_references` with `within: com.vogella.eclipse.mcp*` finds two calls of `Display.syncExec` in this repository.
`CssStyling.dropIfApplied` (line 669) and `VisibilityTool.restoreIfHidden` (line 183, on the deactivation path) both block on the UI thread without `CallBudget`.
Proposed fix: check that neither can run on a Jetty thread, or route them through `UiThread.exec`.

`PlatformUI.getWorkbench()` appears about 45 times in the ui bundle although AGENTS.md asks for `Workbenches`.
Proposed fix: replace them where an E4 application can reach the code.

### Size and complexity

The largest bundles are ui (20,802 lines) and jdt (12,276), and core.tests holds 23,185 lines of tests.
The largest types are `McpServerServiceTest` (1,181 lines), `ScreenshotTools` (955, of which 894 in `ScreenshotTools$Capture`), `SubProcessors` (794) and `WidgetTools` (782).
The most complex methods are `QuickFixProcessor#process` (cyclomatic complexity 258, 535 lines), `ScreenshotTools$Capture#capture` (119, 384 lines), `RunTestsTool#call` (89, 274 lines), `ApplyQuickFixTool#call` (57), `WidgetTools$Click#call` (55), `PullTool$Pull#update` (53) and `FindReferencesTool#call` (53).
Proposed fix: split the tools that keep several modes in one `call` into one method per mode, starting with `ScreenshotTools$Capture#capture` and `RunTestsTool#call`; `QuickFixProcessor` mirrors JDT's own processor and is best left in its shape.

### Tests

Tests live in two bundles: core.tests covers the tools of every bundle headless, server.tests drives the endpoint with a real client.
`callsEveryRegisteredTool` only sees basic, server and jdt tools, so the other bundles get no protocol smoke test.
Proposed fix: let the server tests require the remaining tool bundles that run headless, so the smoke test reaches their tools.
