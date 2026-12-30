# AGENTS.md

Guidance for coding agents working in this repository.
See `README.md` for what the feature does and how a user installs it.

## What this is

An Eclipse plug-in project that turns a running IDE into an MCP server.
Built with Maven and Tycho, pomless: the root `pom.xml` is the only pom in the repository.

## Build and test

```bash
./mvnw clean verify
```

Requires JDK 25; the Maven wrapper brings Maven 3.10.1.
Always run it from the repository root; inside a module directory the sibling bundles are missing from the reactor and the build fails.
`-pl` on one bundle still resolves the whole target platform, so there is no faster partial build.
The first run downloads the Eclipse SDK; later runs reuse `~/.m2/repository/.cache/tycho`.

## Layout

```
plugins/com.vogella.eclipse.mcp.core     provider-independent tool API, registry, extension point, shared infrastructure
plugins/com.vogella.eclipse.mcp.basic    general-purpose workspace, file, build, preference, log, command and related tools
plugins/com.vogella.eclipse.mcp.server   MCP protocol, embedded Jetty, bearer token, startup component
plugins/com.vogella.eclipse.mcp.jdt      Java model tools, declaration sweep and registry index
plugins/com.vogella.eclipse.mcp.ui       editor, view, perspective and layout tools, screenshots, preference page, UI hooks component
plugins/com.vogella.eclipse.mcp.pde      PDE tools
plugins/com.vogella.eclipse.mcp.debug    breakpoint tools, debug session tools, session registry
plugins/com.vogella.eclipse.mcp.git      EGit tools, checkout and pull request fetch
plugins/com.vogella.eclipse.mcp.gradle   Gradle tools through Buildship: refresh, run tasks, task list
plugins/com.vogella.eclipse.mcp.ide      IDE-only tools: open in editor, compare, launch shortcuts, project import
plugins/com.vogella.eclipse.mcp.p2       provisioning tools, repositories, install, update, headless trust
plugins/com.vogella.eclipse.mcp.web      web page tools: a Chromium driven over the DevTools Protocol
plugins/com.vogella.eclipse.mcp.jspecify  fragment of Orbit's com.google.javascript that imports org.jspecify.annotations
plugins/com.vogella.eclipse.mcp.ai       AI perspective: local Claude Code sessions, their terminals and transcripts
plugins/com.vogella.eclipse.mcp.copilot  registers the server with GitHub Copilot for Eclipse
features/com.vogella.eclipse.mcp.feature
features/com.vogella.eclipse.mcp.ai.feature
features/com.vogella.eclipse.mcp.copilot.feature
features/com.vogella.eclipse.mcp.jsdt.feature
tests/com.vogella.eclipse.mcp.core.tests    the tools, headless
tests/com.vogella.eclipse.mcp.server.tests  the HTTP endpoint, driven by a real MCP client
target-platform/com.vogella.eclipse.mcp.target
update-site/com.vogella.eclipse.mcp.repository
releng/update-composite-site.sh
```

## Conventions

Java 25, tabs for indentation, the Eclipse formatter defaults.
Javadoc is concise: a sentence or two on what a class or method does, no `@param` or `@return` for anything obvious from the name.
Inline comments are rare and explain the non-obvious why, never the what.
Strings are not externalized, so there are no `//$NON-NLS-n$` markers; the `nonExternalizedStringLiteral` problem is ignored in every bundle's `.settings`.
Markdown uses one sentence per line.
Commit messages have a short subject and a body of a few sentences saying what changed and why.
PR descriptions are a few sentences of prose on what changed and why, without an implementation plan, test plan or bullet-list changelog.
A workaround for an Eclipse bug is recorded in `docs/platform-bugs.md` with what was observed, the file and line, and whether it is filed upstream, so it can be removed once the platform is fixed.

## Adding a tool

1. Implement `com.vogella.eclipse.mcp.core.IMcpTool`.
2. Contribute it through the `com.vogella.eclipse.mcp.core.tools` extension point in the `plugin.xml` of the bundle whose dependencies it needs.
3. To replace a tool another bundle contributes under the same name, for example with a richer version of it, give the contribution a higher `priority`; the highest wins while both are installed.
4. Give it the `toolSet` of its area in the contribution; a tool without one is published even by a server restricted to some tool sets, which is meant for the few every task needs, `eclipse_import_project` and `eclipse_exit` among them because a headless run calls them.
5. Give it the `effect` it has on its environment (`read`, `write` or `destructive`, plus `idempotent` and `openWorld` where they hold), which the server publishes as MCP tool annotations; clients run a `read` tool without asking, so a tool that writes under any argument is not `read`, and a contribution that declares none publishes no annotations.
6. Add a test. `McpToolRegistryTest` already checks that every registered tool has a name, a description, an input schema that parses as JSON and an effect that agrees with the warnings in its description.

## Architecture rules

**`com.vogella.eclipse.mcp.core` stays clean.**
No reference to the MCP SDK, Jetty or any UI bundle, so tools are written and tested against a small stable API, run headless and in RCP applications, and do not change when the protocol library does; that is also why it has its own JSON reader and writer in `com.vogella.eclipse.mcp.core.json`.
When a tool outside the UI bundle needs UI integration, core declares a hook and the immediate DS component `McpUiComponent` registers the implementation; the ui bundle has no activator and no `org.eclipse.ui.startup` extension, as `LogClearedHandlers` and `UiDispatch` do.
A failing handler never turns a completed operation into a failed call.
Core remains provider-independent and must not depend on basic.
Tool sets filter what `McpServerService` publishes, never `McpToolRegistry`, and instruction sentences that name a hidden tool are dropped, so keep tools of different sets in separate sentences.
The server name, version and instructions come from `McpServerDescription`, which reads the `com.vogella.eclipse.mcp.core.server` extension point each time the server starts; `withMissingTools` runs over the composed text, so `eclipse_*` tools named in a product's instructions also get the note on tools that are not installed.

**The server starts through a declarative service, not `org.eclipse.ui.startup`.**
`McpServerComponent` is an immediate DS component that publishes `McpServerService`, so an RCP application runs the same path as the IDE.
The bundle requires the `osgi.component` extender so that an SCR-less framework fails to resolve it loudly instead of never starting the server.
`OSGI-INF/*.xml` is generated by PDE's DS builder and committed; regenerate it in the IDE after changing an annotation, since `tycho-ds-plugin` keeps a stale descriptor. `McpServerComponentTest` guards it.
The `@Reference` to `IExtensionRegistry` is never read and must stay: the tool list is built once at start and would otherwise be short for the session.
The `@Reference` to the instance `Location` targets `url=*`: instance preferences throw until a workspace is chosen, so without it the workspace chooser case never starts the server.
`activate` only schedules the reconciliation job and never touches `Platform` or the preferences: with `-data` it runs nested in SCR creating the `ContentTypeManager`, and loading `Platform` there kills the IDE on start.
Reconciling lives in `McpServerLifecycle`, shared with the preference page and serialized by a lock, not a job scheduling rule, because starting the server can open the workspace and `Workspace.open` fails its `beginRule` inside a foreign rule.

**Writing tools say so.**
Most tools are read-only.
A tool that writes says so in capitals in its own description, the only place the model sees it, and defaults to a dry run where one makes sense.
No tool opens a dialog.

**Threading.**
Tool calls arrive on Jetty worker threads; never call `Display.syncExec` from one.
Queue UI work through `UiThread.exec`, which runs inline when already on the UI thread; a caller that runs a batch of tools inside one Display runnable would deadlock otherwise.
A UI request waits `CallBudget.uiWaitSeconds`: the longer of the tool's own wait and the `uiWaitSeconds` preference, capped by what is left of the call, which `McpToolAdapter` records through `CallBudget.enter` so a tool with several UI hops still answers in time.
It is then withdrawn (`completeFrom` skips cancelled futures), and `Outcome.errorResult` answers a JSON error carrying `withdrawn` so a client can retry.
`UiThread.timed`, which `eclipse_run_workbench_command` uses to keep running and log the outcome, keeps its caller's timeout.
A preference write fires its listeners on the writing thread, and editors touch widgets in them, so the basic preference tool goes through `UiDispatch` for writes that UI listeners react to.
Marker reads and JDT searches are safe off the UI thread and need no workspace lock.

**The call timeout.**
The server aborts a call after `McpPreferences.getCallTimeout()`, 30 seconds by default, read per call by `McpToolAdapter`.
A tool that can outlast it starts a job and returns a handle (`eclipse_build` and `eclipse_get_build_status`); any bounded wait goes through `CallBudget` and answers with the handle plus a `waitNote`.
`eclipse_build` defaults `timeoutSeconds` to 25; the basic provider cannot read the server preference, so the two are kept in step by hand.
On timeout the adapter cancels the monitor first, and `abandon` records calls that keep running and reports them to the next caller, because they hold locks that look like a slow IDE.

**Dialogs.**
Every long running operation a client drives has a dialog on it somewhere: p2's unsigned content prompt, the workspace chooser on restart, `org.eclipse.debug.ui`'s "Errors in Workspace" status handler, the compare "no differences" message.
Do not let it be raised on a client path; answer it and report what was answered.
Before adding a tool that runs project code or touches the installation, look for a prompting `IStatusHandler` on that path.
A launch tool reports a dialog that keeps its launch from coming up through core's `LaunchDialogs`, whose probe `McpUiComponent` registers; a launch is registered before its delegate runs, so only a process, a debug target or the returned launch call means it came up.
`eclipse_run_workbench_command` probes the Display while it waits, which a modal dialog's nested event loop answers, and returns `dialogOpen` with the title once a new dialog (`Shells.newDialog`: modal, or a titled JFace window, which a product can block on without it being modal) other than a `ProgressMonitorDialog` shows on two probes in a row; otherwise it caps its wait and answers `timedOut`.
A handler that returned is watched for `LATE_DIALOG_MILLIS` more and a dialog then is added to its answer, because work the command left running can ask the user after it, as Organize Imports does, and the client would otherwise not learn why the next call waits.
That probe is `DialogWatch`, which `eclipse_press_key` (synthetic keys), `eclipse_press_widget` and `eclipse_click` (where it delivers inside the call: synthetic, or a headless backend refusing posted buttons) share for a listener that opens a dialog, so they answer `dialogOpen` too instead of timing out.
Either way the future keeps running and a late result goes to the Error Log; its `IExecutionListener` is what makes `handlerFinished` trustworthy.

**IDE-only tools live in `com.vogella.eclipse.mcp.ide`.**
`com.vogella.eclipse.mcp.ui` does not require `org.eclipse.ui.ide`, `org.eclipse.compare`, `org.eclipse.debug.ui` or `org.eclipse.jgit`, because an RCP product that adds it would otherwise pull them and the Debug perspective in.
A tool that needs one of them goes into the ide bundle, which reaches `UiThread`, `Workbenches` and the other helpers through the `x-friends` export of `com.vogella.eclipse.mcp.ui.internal`.

**Workbench access goes through `Workbenches`, not `PlatformUI`.**
`PlatformUI` only knows the 3.x workbench; `Workbenches` falls back to the E4 workbench, and before either has started to the Display of a visible dialog, such as a login in `@PostContextCreate`.
The ui bundle requires `org.eclipse.ui` optionally, because its model processors drop the key bindings of a pure E4 application, so every class except the preference page has to link without it: ask `Workbenches.ide()` instead of `PlatformUI.isWorkbenchRunning()`, catch `CoreException` instead of `PartInitException`, pass no `org.eclipse.ui` type where another one is declared, and guard an `instanceof` or a call with `Workbenches.ide()`, since those only fail when they run (`UiToolsWithoutWorkbenchTest`).
A tool that needs editors, views, perspectives or commands refuses with `Workbenches.noIde()`.

**Optional dependencies live in one class each.**
`CssStyling` (e4 CSS engine) and `GitContent` (jgit, in the ide bundle) are imported optionally and callers catch `LinkageError`; never let one of their types into a signature a tool touches.
`CocoaKeys`, `DisplayScaling`, `NativeAppKit`, `NativeComboList`, `NativeDialogs`, `NativeForeground`, `NativeScreen`, `NativeStacking`, `NativeWindowState` and `HeadlessInput` reach SWT internals (`DPIUtil`, `cocoa.NSApplication`, `gtk.GTK`, `win32.OS`, `headless.RecordingInput`) by name, so the bundle stays cross platform.

**Answers.**
A client pays for every character of a description, schema and answer, so descriptions are a few sentences and parameter descriptions one line, answers are compact JSON with long detail only on request, and a note appears only where something is unusual.
Every list-returning tool honours `maxResults` and reports `total` and `truncated`.
A picture is attached with `McpToolResult.withImage`, never as base64 inside the JSON.
Encode a capture with `Png.encode` in the ui bundle rather than SWT's `ImageLoader`, whose Java deflater takes about two and a half times as long on a full HD image.
Anything derived from files refreshes first through `WorkspaceSync.refresh`, since clients edit through their own shell; stale markers are worse than none.
`eclipse_find_references`, `eclipse_get_call_hierarchy`, `eclipse_find_implementations` and `eclipse_list_declarations` pay that refresh on every call, which in a workspace of hundreds of projects is most of the call, so they take `refresh` (default true, reported as `refreshed` and `refreshMillis`) to let a client that already refreshed skip it; the default stays on.
Read what the answer needs off a widget before the action that may dispose it, and report disposal as a fact (`shellClosed`); a completed operation must never come back as a failed call.
Never put a Java element's `toString()` into a message; use `getElementName()`, `getFullyQualifiedName()` or `JavaModelSupport.describe`.
Build a lookup key in one helper, as `FindReferencesTool.locationOf` does; two spellings silently match nothing.

**"The most recent" is ambiguous with more than one client.**
The build, test run, provisioning and command registries are per IDE, so those tools consult `ClientSessions` and refuse the implicit default when a second client is connected.
`ActiveSessions` counts `Mcp-Session-Id` headers and drops a session on its DELETE, and counts a client on 2026-07-28 twice, since it has no session and two copies of one client cannot be told apart, so such a client always has to pass the id; with no provider (headless, tests) the count is one.

**The web bundle has no third party dependency.**
`com.vogella.eclipse.mcp.web` speaks the Chrome DevTools Protocol over `java.net.http.WebSocket` and never downloads a browser; Playwright for Java would need a Node.js driver per platform inside the bundle and a browser download on first use.
`CdpConnection.HTTP` bypasses any proxy, because the browser listens on loopback and an IDE's system proxy would not reach it.
A started browser picks its own port (`--remote-debugging-port=0`) and writes it to `DevToolsActivePort` in its temporary profile, which is the only race-free way to learn it.
Refs from `eclipse_web_snapshot` live in `window.__mcpRefs` in the page rather than in DOM attributes, so the page is never changed; `window.__mcpIds` keeps an element's ref across snapshots, and each snapshot starts numbering at a block `WebBrowser.reserveRefs` set aside beforehand for every element of the page and reports how far it went, so a ref is not reused, even after a navigation, a browser restart or a snapshot that never answered (unless the page grew by more than the 200 spare refs between the count and that snapshot), and an old one is refused rather than landing on another element.
The started browser keeps Chromium's DevTools origin check (no `--remote-allow-origins`), since the JDK WebSocket sends no `Origin`; `--no-sandbox` is added only when running as root, where Chromium refuses to start otherwise.
An element is scrolled into view only through containers a person can scroll (`reveal` in `PageScripts.LOCATE`), never with `scrollIntoView` on an attached page: that also shifts `overflow: hidden` containers, which VS Code either keeps shifted or resets before the press arrives.
Elements are found by role and name with the same page code that prints them in the snapshot (`PageScripts.ELEMENTS`); a second copy would let a printed name find nothing.
The tools run one at a time through `WebPage.exclusive`: a call locates its element and acts on it in separate commands, and the page, its refs and `acceptDialogs` are shared by every client.
Starting a browser is bounded by `CallBudget` as well as the settle wait, so a slow first start answers before the call timeout.
JavaScript dialogs block the page until answered, so `WebBrowser` answers each at once and the acting tool reports it under `dialogs`; a confirm or prompt is dismissed unless the call passes `acceptDialogs`, and a leave-page prompt is accepted, which the descriptions say because it discards unsaved input.
Every DevTools command waits at most what is left of the call, and the settle wait leaves `ANSWER_SECONDS` for reading the page afterwards, so the answer is never what the call timeout kills.
`WebToolsTest` drives a real headless browser and is skipped where none is installed or the one found cannot start; the surefire `argLine` sets `com.vogella.eclipse.mcp.web.noSandbox` because CI agents and containers often cannot set up Chromium's sandbox. Install Chrome or Chromium on the Jenkins agent, or the web tools go untested there.

`eclipse_web_attach` attaches to a page that is already open, which is how an Electron app such as VS Code is driven: Electron answers `/json/new` with "Could not create new page", so `connectUrl` of `eclipse_web_open` cannot reach it. An attached page is never navigated or closed by the tools; `WebBrowser.start` treats it as a different kind and lets it go, and `dispose` only closes the connection.
On an attached page the settle wait skips requests made before the action (`WebBrowser.beginAction`) and lets a later one hold it for two seconds at most, because such an application keeps requests open for good and every action would otherwise use up its whole timeout.
A fragment of the web bundle reaches its package-private classes, and the bundle keeps small hooks for such add-ons: `WebScreenshotTool.Marker` and `inputSchema` to draw on a capture, `WebPage.boundsOf` to locate an element without scrolling, `WebBrowser.addListener` for DevTools events and `WebBrowser.start` with a device scale factor, which only a browser launched with `--force-device-scale-factor` honours in a screencast.

**The AI perspective is not part of the MCP server.**
`com.vogella.eclipse.mcp.ai` has its own feature, because it requires the Eclipse terminal and `org.eclipse.jface.notifications`, which an RCP product with the server need not have; it uses core only for its JSON reader.
It reads Claude Code's files (`~/.claude/sessions/<pid>.json`, the transcripts under `~/.claude/projects`) and never its messaging socket, which is internal to Claude Code.
A session it starts is matched to its sessions file by pid or by the `--session-id` it was started with, since `/clear` changes the id and the file appears only once Claude Code is up.
`Commands.environment` drops the variables a Claude Code session gives its children, or a session started from an IDE that was itself started from a session keeps no transcript and writes no sessions file.
The perspective holds the one `AiView`: its terminals live in a `StackLayout` inside it rather than in views of their own, because the session drawer has to lie over them, and a terminal keeps running while another is on top.
Its view and perspective are 3.x contributions whose registry is read at startup, so a hot install shows nothing until a restart.
While the AI perspective is active, `WindowChrome` hides the top trim and moves the `PerspectiveSwitcher` into the bottom trim, and records both in the window's persisted state, so leaving the perspective restores them even after a restart in between; without the move the switcher would disappear with the toolbar.

**GitHub Copilot registration is its own feature.**
`com.vogella.eclipse.mcp.copilot` implements Copilot's `IMcpRegistrationProvider` and has its own feature, so the server installs without Copilot; the target names Copilot only to compile against, and the feature sits in the compatibility category because its mandatory import of Copilot's package cannot resolve where Copilot is missing, which would fail "select all" on the main category.
It registers the endpoint with `toolsets=java,workspace,git,debug&compact=1`, because Copilot refuses more than 128 tools, narrowed to the configured tool sets and never less compact than configured, and with the current token, which Copilot reads again on each of its registration events.
Copilot passes neither the server instructions nor skills to its model, so whatever a Copilot user's model must know belongs in a tool description or schema.

## Tests and CI

- `com.vogella.eclipse.mcp.core.tests` requires the ui bundle and runs headless: nothing there may call a ui tool that needs a workbench, and never `eclipse_restart` or `eclipse_exit` (the latter ends the test JVM). `ShutdownGuardsTest` checks them by declaration.
- No test may run `eclipse_update` or `eclipse_install`. `ProvisioningGuardsTest` asserts their registration, that `eclipse_update` defaults to a dry run and has `acknowledgeSelfUpdate`, and that the descriptions announce what they do. `eclipse_install` has a dry run but does not default to it.
- `callsEveryRegisteredTool` in the server tests only sees basic, server and jdt tools; a green run is not protocol coverage of the other bundles.
- Tests never write the real token: the surefire `argLine` sets `-Dcom.vogella.eclipse.mcp.tokenDirectory` to `target/mcp-token`, and a test fails if that redirect is lost.
- JUnit comes from the Eclipse SDK; test bundles require `junit-jupiter-api` `[5.14.0,6.0.0)`, since the target also ships JUnit 6, which the junit5 provider cannot launch. Do not add a Maven location for it.
- Generated output that carries semantics, `OSGI-INF` descriptors above all, can diverge from source silently, which is why `eclipse_run_tests` reports `descriptorGeneration` and `buildBeforeLaunch` for every plug-in test run. A never-read `@Reference` field can be an ordering guarantee, not dead code.
- GitHub Actions do not build branches or PRs; run `./mvnw clean verify` locally before pushing.
- `Jenkinsfile` runs `./mvnw clean verify` for every branch and PR on a Jenkins with the tool `Java 25 Temurin` on the `built-in` agent, without `xvnc` because the suite needs no display and one would mask a tool that started needing a workbench, and without `-Dmaven.test.failure.ignore=true`. The agent still needs the GTK 3 libraries, because SWT loads them without a display and the ui tool tests fail with `libgtk-3.so.0` missing.

## Gotchas

Many decisions in this code look odd and are deliberate.
Before changing code in an area, read its section in `docs/gotchas.md` (Build and packaging; Server; Workspace, build and log tools; JDT; PDE; UI; Debug; Git; Gradle; p2; Portability), and do not undo anything listed there without understanding why it is there.
Eclipse bugs that the code works around are in `docs/platform-bugs.md`.

## Verifying UI work

A UI change is not verified by reading the JSON.
Capture the image and look at it, and crop to bounds from `eclipse_get_widget_tree` rather than by eye, so you know which widget you are looking at before the first fix.
A capture downscaled by a fraction is blurry and looks like a rendering bug.

## Releasing

Every push to `main` publishes through `.github/workflows/update-site.yml`, the only GitHub workflow; `gh workflow run update-site.yml` republishes by hand.
It builds `main` with the tests, so a red build publishes nothing, copies the p2 repository into `releases/<built version>/` on `gh-pages`, regenerates the composite with `releng/update-composite-site.sh --only "$version"`, adding `--retain` with the build the live composite lists, and force-pushes a single orphan commit.
`--retain` keeps the build the live composite listed on disk, unlisted, for one more publish: GitHub Pages and its CDN switch files one at a time, so an install that read the old composite would otherwise get 404 for every jar.
Use `--only`, not `--keep 1`: `sort -V` does not sort qualifiers as p2 does.
Its `concurrency` group lets a newer pending run replace an older one.

Leave versions alone for ordinary changes; the `yyyyMMddHHmm` qualifier makes each build an update.
Bump `Bundle-Version`, `feature.xml` and `pom.xml` together when something worth naming lands.

The site is `https://vogellacompany.github.io/eclipse-mcp-server/`.
Never edit `compositeContent.xml`, `compositeArtifacts.xml`, `p2.index` or `index.html` on `gh-pages` by hand, and never overwrite an existing `releases/<version>/` with different content, since p2 caches aggressively.
Pushing under `.github/workflows/` needs a token with the `workflow` scope or an SSH remote.
Self updating through the running server needs a human reachable to close a modal dialog, since `eclipse_restart` refuses while one is open.
Tycho caches remote p2 repositories for 60 minutes under `~/.m2/repository/.cache/tycho`; to see a fresh release, delete the cache directory for the host, since `-Dtycho.p2.transport.min-cache-minutes=0` is not enough.
