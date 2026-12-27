# Eclipse platform bugs and API gaps

Defects and gaps in Eclipse itself that this project ran into, so that they are
not rediscovered or quietly worked around forever.
Each entry says what was observed, where it is, and whether anything is filed.

Add an entry whenever a workaround here exists because the platform is wrong,
rather than because we are.

## Open

### Orbit `com.google.javascript` exports `org.jspecify.annotations` without importing it

Orbit wraps the Closure Compiler with `-noimport:=true`, so versions from 0.0.20250407 on carry their own copy of the jspecify classes and list `org.jspecify.annotations` in the `Export-Package` header of their `META-INF/MANIFEST.MF` without a matching `Import-Package`, and no other bundle can replace it.
`org.eclipse.wst.jsdt.core` requires both that bundle and Guava, and Guava imports `org.jspecify.annotations` `[1.0,2)` optionally, so once the feature installs `org.jspecify.jspecify` 1.0.1 (which the MCP SDK and reactor-core need) Guava wires to it and JSDT is exposed to two copies: a uses constraint violation that leaves JSDT and JBoss Tools unresolved (#150).
A plain EPP install ships `com.google.javascript` 0.0.20160315, which exports no jspecify, so only JSDT combined with an Orbit repository from 2025 on is affected.
`com.vogella.eclipse.mcp.jspecify` is a fragment of `com.google.javascript` that imports the package, which makes the host drop its own copy; it is installed by the opt-in `com.vogella.eclipse.mcp.jsdt.feature`, because an unresolved fragment fails PDE's launch validation; its `p2.inf` makes the host requirement optional and not greedy, and the target platform names the host only so that Tycho can resolve the fragment.
Not filed upstream yet; reactor-core and the MCP SDK importing `org.jspecify.annotations` optionally would let the feature drop jspecify and this fragment.

### JGit 7.8.1: a fetch into an explicit `FETCH_HEAD` destination skips the objects once `FETCH_HEAD` exists

With the refspec `refs/pull/7/head:FETCH_HEAD`, a second fetch after the remote ref moved advertises the new commit but downloads nothing and leaves `FETCH_HEAD` at the old one, so a following `RefUpdate` answers `REJECTED_MISSING_OBJECT`.
7.2.0, 7.8.0 and a 7.9.0 nightly from 2026-10-04 fetch it; 7.8.1.202611041320-r does not, and a refspec without a destination works on all of them.
`FetchPullRequestTool` fetches `refs/pull/N/head` without a destination, which writes `FETCH_HEAD` anyway, so nothing needs to change back once JGit is fixed.
Not filed upstream yet.

### SWT GTK: `GC.copyArea` on a display GC returns a stale root read at GDK scale 2

At `GDK_SCALE=2` the first `copyArea(Image, x, y)` of a display GC for an area is returned again for every later read of that area, while a read of a different area is current and `gdk_pixbuf_get_from_window` on the same area is current too.
A dialog opened after a first capture was photographed as the workbench under it, and a closed dialog stayed in the picture.
`GC.java` `copyArea(Image, int, int)` sets `gdk_cairo_set_source_window` on the root window and paints through a group.
`ScreenPixels` reads through the pixbuf call instead, and `ScreenshotTools` falls back to `copyArea` where that is unavailable.
Filed as https://github.com/eclipse-platform/eclipse.platform.swt/issues/3685.

### p2: a failed resolution reports only "Operation details"

`ProfileChangeOperation.resolveModal` returns, for every planner failure, a
status whose top level message is the literal string `Operation details`; the
actual conflicts, one per unit, live only in the children of that multi status.
p2 also logs nothing itself, so the failure does not reach the platform log and
`eclipse_get_log_entries` shows nothing.

Observed when a feature installed at `1.0.0.202608261121` was rebuilt as
`1.0.0.202608261142`: every later install and update failed with no usable
diagnosis, and the pin was found by unzipping the installed feature by hand.

Worked around in `ResolutionStatuses`, which flattens the status tree into the
tool answer and logs the whole status once at warning level.
Not filed upstream as of 2026-08-26.

### PDE: `NullPointerException` in `DependencyManager.findRequirementsClosure`

`ui/org.eclipse.pde.core/.../DependencyManager.java:266`

```java
: namespaces.stream().map(wiring::getRequiredWires).flatMap(List::stream)::iterator;
```

`BundleWiring.getRequiredWires(String)` returns `null` when the wiring is no
longer in use, and `flatMap(List::stream)` over that null throws.
Line 254 has the same exposure for `HOST_NAMESPACE`, and the
`namespaces.isEmpty()` branch would fail at the loop instead of in the stream.

Reached from `IProject.getReferencedProjects()` through
`DynamicPluginProjectReferences`, so it fires from the IDE's own
`ProjectReferenceGraph` job and, more seriously, from build order computation.
Observed after a p2 update plus bulk project close and open in a 755 project
workspace.

Not filed upstream as of 2026-08-21; no matching issue in `eclipse-pde/eclipse.pde`.
Worked around in `GetProjectDependenciesTool` by catching and skipping, which
protects our call only.
`DynamicPluginProjectReferences` is registered unconditionally in `plugin.xml`,
so there is no preference to disable it.

### SWT: `Control.print` paints at the monitor's device scale

On a 200% monitor, `print` draws the widget at device resolution whatever the
target image is sized in, so drawing into an image created from the widget's
size in points writes a 2x picture into a 1x canvas and keeps the top left
quarter. Nothing reports it: the image is exactly the size a correct capture
would be.

Correcting it with a `GC` transform of `1/zoom` does not work either. It scales
the paint down into a canvas that is still device sized, so three quarters of
the image is then empty rather than three quarters of the widget missing. Both
states were shipped from here before the right one was found.

What works is `new Image(Device, ImageGcDrawer, int, int)` and reading the
result with `getImageData(zoom)`: the drawer receives a `GC` SWT has already set
up for the target zoom. Used by `DeviceScale.paint` where no device scale
applies; for GTK above 100% see "SWT GTK: captures lose pixels at a device
scale" below.

Not filed. Arguably intended behaviour of a low level API, but the combination
of "no way to ask what scale it will paint at" and "silent clipping" is what
makes it a trap.

### SWT GTK: captures lose pixels at a device scale

On GTK the GDK scale factor separates the pixels on screen from the points SWT measures widgets in, and nothing about a capture says which it got: an image of the right size at zoom 100 is what a 200% display produced while three quarters of its pixels were thrown away.
A screen read fills an `Image` whose surface carries the device scale it was created with; the plain width and height constructor makes a 1:1 surface, so the copy is downsampled on the way in, while an image built from `ImageData` is scaled up to the device zoom by SWT and takes the real pixels.
A widget print goes through `gtk_widget_draw`, which paints in logical coordinates, so a 1:1 canvas of device size leaves the picture at 1x in a corner; painting into a surface that carries the device scale makes GTK rasterise at device resolution, glyphs included.
A scale transform on a 1:1 canvas does not replace that surface: `GC.fillGradientRectangle` (`bundles/org.eclipse.swt/Eclipse SWT/gtk/org/eclipse/swt/graphics/GC.java`) sets the target surface's device scale to the device zoom and never restores it, so everything painted after the first gradient, which the Light theme's tabs draw, lands at twice the scale.
`DeviceScale.paint` still keeps the transform for a zoom other than the screen's, since no surface of this display carries that scale, and the gradient write breaks such a capture either way.
At zoom 100, and off GTK, it uses the `ImageGcDrawer` image of the `Control.print` entry above; the scaled surface is only for a zoom equal to the screen's.
SWT scales its own drawing on Windows and macOS, where `Image` sizes are in points, so `DeviceScale` leaves those platforms alone and derives the reported zoom from the pixels that came back.
Not filed.

### SWT: window capture silently returns a blank image

`bundles/org.eclipse.swt/Eclipse SWT/gtk/.../GC.java`, around line 489

```java
} else if (data.drawable != 0) {
    if (!GTK.GTK4) GDK.gdk_cairo_set_source_window(cairo, data.drawable, 0, 0);
}
```

On GTK4 the branch does nothing, so the caller gets a valid but empty image with
no error at all. Separately, under a compositing window manager the window
contents live in an offscreen pixmap, so reading the X11 root drawable through
XWayland also yields uniform pixels.

The failure is silent in both cases, which makes it the worst shape of bug for a
screenshot tool. `ScreenshotTools` detects it by rejecting a uniform capture and
falls back to `Control.print`.

### p2: `ColocatedRepositoryTracker` refreshes the artifact manager too

`ColocatedRepositoryTracker.java:96-97` refreshes both the metadata and the
artifact repository manager. An update check never reads artifact metadata, so
a check through that path costs twice what it needs to.

Not filed. **This entry led this project astray and the conclusion below has
been corrected.** Refreshing metadata alone was adopted here on the strength of
it, and that is wrong for a composite whose release replaces the child rather
than adding one: see the next entry. The waste is real for a plain update check
and the saving is not worth having for an install.

### p2: a composite artifact repository is not refreshed with its metadata

**Observed, twice, self updating this server against its own update site.**
`eclipse_check_for_updates` refreshed only `IMetadataRepositoryManager`, saw the
newly published version and resolved against it. The install then failed in the
download phase:

```
No repository found containing: osgi.bundle,com.vogella.eclipse.mcp.core,0.2.0.202608231851
```

The cached composite ARTIFACT repository still pointed at `releases/<previous>/`,
which the publish had deleted, so no repository could supply the bundles. The
message names neither the cache nor the site, and the resolution succeeding
first makes it read as a broken publish.

Fixed here in `Provisioning.describe`, which refreshes the artifact manager through `refreshArtifacts` after the metadata one. This
is the concrete case behind the entry above: skipping the artifact side is only
a saving for a check that never installs.

### p2: suspected stale child metadata after a composite refresh

Reported by the p2 session, **still unverified**, and distinct from the entry
above, which was the artifact side rather than the metadata side: a parent
composite may keep child instances loaded during its own construction and serve
the previous generation of child metadata.

Not seen here once both managers are refreshed.

### SWT Cocoa: `Shell.forceActive` no longer activates the application

Found 2026-12-10 on macOS 27 while a harness run left Terminal in front of the IDE.
`Shell.forceActive` (`org.eclipse.swt.widgets.Shell`, Cocoa) calls `NSApplication.activateIgnoringOtherApps(true)`, which macOS 14 and later ignore, so the window is ordered front while the application stays inactive and posted keys go to the application in front.
`NSRunningApplication.currentApplication` with `activateWithOptions:` still activates it.
`NativeForeground.raise` calls that through `NativeAppKit.activate`, which `eclipse_press_key` with `activate` and `eclipse_set_ide_visibility` use.
Not filed upstream yet.

### SWT Cocoa: `Display.post` of a shifted character presses the unshifted key

Found 2026-11-18 while making `eclipse_press_key` type `H`, `!` and the like on macOS.
`Display.post` (`org.eclipse.swt.widgets.Display`, Cocoa, `case SWT.KeyDown`) looks the character up in the current keyboard layout with `UCKeyTranslate`, first without and then with Shift, so it finds the right key for `!`, but it then builds the event with `CGEventCreateKeyboardEvent` for that key code alone and never adds Shift, so `!` arrives as `1` and `H` as `h`.
`CocoaKeys.needsShift` repeats the layout lookup by name and `KeyboardTools.PressKey` posts Shift around such a character itself, reporting `shiftAdded`; when the layout cannot be read it only shifts upper case letters and says `keyboardLayoutUnread`.
Nothing filed upstream yet.

### E4: a bundle that brings `org.eclipse.ui.workbench` takes the key bindings of an E4 application

Found 2026-12-27 when a pure E4 application lost its own shortcuts, such as Ctrl+Q, after the ui bundle was added to it.
`BindingToModelProcessor.removeBindings` (`org.eclipse.ui.workbench`, `BindingToModelProcessor.java:133` at `e4d4451610`) runs when the application model is assembled, whether or not the 3.x workbench is used, and removes every key binding that no `org.eclipse.ui.bindings` extension declares, except those tagged `type:user`.
The ui bundle therefore requires `org.eclipse.ui` and `org.eclipse.ui.workbench.texteditor` optionally, so an E4 application can leave them out.
Not filed.

## API gaps rather than defects

### JDT: quick fixes are headless only through internal API

The subprocessors behind Ctrl+1 live in `org.eclipse.jdt.core.manipulation` as
`*BaseSubProcessor<T>` and `*ProposalCore` classes in
`org.eclipse.jdt.internal.ui.text.correction`, exported
`x-friends:="org.eclipse.jdt.ui,..."`, so using them is discouraged access that may
change between releases. The dispatcher that maps a problem id to them,
`QuickFixProcessor`, stays in JDT UI, so JDT LS and this project each keep a copy.

`corrections.QuickFixProcessor` is based on JDT LS's copy, but does not cover
every problem id JDT UI handles. Not ported, because JDT UI implements them as
wizards or dialogs with no core counterpart: creating a new type for an
unresolved name, adding a library or project to the build path, self
encapsulate field, generating `hashCode`/`equals`, and the catch clause quick
assists JDT LS takes from its own `QuickAssistProcessor`. Also not offered:
enabling preview features (JDT UI's `PreviewFeaturesSubProcessor` has no core
counterpart), changing the workspace compliance (only the project's is
offered), the fixes for unreachable or misordered catch blocks, missing
packages and modules, and enum switch expressions with a default, one of the
sealed type fixes (`SealedSealedTypeMissingPermits`; the other sealed fixes
are ported), and the
module Javadoc tags (`JavadocMissingUsesTag`, `JavadocMissingProvidesTag`),
whose subprocessor methods are bound but not dispatched.

JDT UI ranks the types offered for an unresolved name by the ones the user
picked before (`getQualifiedTypeNameHistoryBoost`). That history is kept in JDT UI.
Like JDT LS, the port answers no boost. So where two types share a simple name,
the order, and the import `eclipse_apply_quick_fix` takes as JDT's first
suggestion, can differ from what Ctrl+1 shows in a workspace with history.

The base subprocessors take no progress monitor, and JDT UI and JDT LS call
them the same way, so computing one problem's fixes cannot be cancelled.
`eclipse_get_quick_fixes` checks the call's time between problems and answers
with what it has (`outOfTime`), but a single slow problem, such as an
unresolved name in a large workspace, can still outlast the call's timeout.
Not filed upstream.

### JDT: no code template store without JDT UI

`StubUtility.getCodeTemplate` reads `JavaManipulation.getCodeTemplateStore()`,
which only JDT UI sets, so every quick fix that writes a method, constructor or
catch block throws a `NullPointerException` in `ProjectTemplateStore.load` when
JDT UI has not started, and a store without the comment templates silently
drops the Javadoc fixes. `corrections.CodeTemplates` installs JDT UI's default
body and comment templates (without the `@author` line) when the store is
missing, as JDT LS does in its `PreferenceManager`. The new-file templates are
not installed, so a fix that creates a `package-info.java` writes it without a
file comment. The user's own code templates apply only once JDT UI has started
and installed its store. Not filed upstream.

### JDT: correction proposals leave their edits unsaved

`CUCorrectionProposalCore.createTextChange` sets `TextFileChange.LEAVE_DIRTY`,
because a proposal is meant to edit an open editor. Performed headlessly the
edit goes to a buffer nobody holds and is lost when the buffer is released.
`QuickFixSupport.saveFiles` switches every `TextFileChange` (`CompilationUnitChange` is one) to `KEEP_SAVE_STATE`
before `eclipse_apply_quick_fix` performs it. As designed for an editor, not filed.

### JDT: `SearchMatch.getResource()` attributes a binary match to the wrong project

For a match inside a jar it returns the project that owns the classpath entry, so
the path is a bare project name with no file component. Arguably as designed, but
it means a naive caller reports references found in `org.eclipse.jdt.ui.jar` as
source references in whichever project depends on that jar.

Handled in `JavaModelSupport.describeLocation`, which reports an explicit
`origin` and puts the jar in `library`.

### JDT: manipulation layer needs a preference node id set by hand

`JavaManipulation.getPreference` calls `ProjectScope.getNode` with a null node id
when nothing set it, throwing `IllegalArgumentException` rather than returning a
default. Hit headlessly by both `OrganizeImportsTool` and `RenameTool`, the
latter only for field renames, through `GetterSetterUtil`.

Worked around by setting `JavaManipulation.setPreferenceNodeId("org.eclipse.jdt.ui")`.

### Error Log view: no API and no command to clear what it shows

The view keeps the parsed log in memory and does not watch the file, so deleting
the file underneath it leaves it showing entries that are gone. Its own delete
action handles that by calling `LogView.handleClear()` right after
`fInputFile.delete()` (`LogView.doDeleteLog`), but there is no way for anyone
else to reach that: `LogView` lives in `org.eclipse.ui.internal.views.log`,
exported `x-friends:="org.eclipse.pde.ui"`, the clear is an anonymous `Action`
built in `createClearAction` rather than a command, and nothing is contributed
to the command framework. `IViewPart` offers nothing either.

`ErrorLogRefresh` calls `handleClear()` reflectively on the open view, which
works because the class and the method are public, and reports what it came to
rather than assuming it worked. A command id for "clear the Error Log view", or
a `handleClear` on a published interface, would remove the need.

### e4 CSS: a snippet cannot be applied through `IThemeEngine`

Applying an ad-hoc stylesheet needs `resetCurrentTheme()` and `getCSSEngines()`,
and both are on `org.eclipse.e4.ui.css.swt.internal.theme.ThemeEngine` rather
than on `IThemeEngine`, whose package is exported `x-friends` to the workbench
bundles.
PDE's own CSS scratch pad casts to the implementation and carries the comment
`FIXME: expose these new protocols: resetCurrentTheme() and getCSSEngines()`
(`ui/org.eclipse.pde.spy.css/.../CSSScratchPadPart.java`), so the gap is known
inside the platform and unfiled.

`CssStyling` reaches both reflectively and looks the engine up by name through
`IEclipseContext`, which keeps this bundle off the friends list entirely.

### e4 CSS: `CSSEngine.parseStyleSheet` changed its return type

`org.w3c.dom.stylesheets.StyleSheet` in 4.40, `CSSStyleSheetImpl` in 4.41. That
is source compatible and binary incompatible: a call site compiled against the
older interface fails with `NoSuchMethodError` on the newer engine, which is
exactly the situation of a plug-in built against a release target platform and
installed into a newer IDE.

The same change dropped `org.w3c.dom.css.CSSStyleSheet` from the returned type,
so a rule count has to be read as `getCssRules()` or as `getRules()` depending
on which engine is running.

Not filed; the package is `x-friends` and therefore provisional by convention,
though it is what every theme in the wild is styled by. `CssStyling.parse` calls
it reflectively and `CssStyling.rules` handles both shapes.

### e4 CSS: styling a preference block does not say what it wrote

`org.eclipse.e4.ui.css.swt.properties.preference.EclipsePreferencesHandler.overrideProperty`
writes the value only when the key is unset or when
`EclipsePreferencesHelper.isThemeChanged()` answers true, and that flag is false
after any start-up that restored the theme it saved, because then previous and
current theme id are equal. A block applied with no theme change in between
therefore overrides only the `DefaultScope` value while an existing instance
value keeps winning, `applyCSSProperty` still returns true either way, and
nothing in the return value or the engine distinguishes the two outcomes.

Not filed; refusing to clobber a user preference until a real theme change has
happened is arguably intended, but the silence is not.
`CssStyling.stylePreferences` works around it by reading every declared key
back after the call and reporting the ones that kept their value as unchanged,
rather than trusting the return.

The selector syntax has the same shape of problem on the way in:
`ThemeElementDefinitionHelper.escapeId` replaces dots with dashes and there is
no inverse that survives a qualifier which legitimately contains a dash.
A wrongly unescaped qualifier matches no rules at all, so the read-back decides
here too.

### e4 CSS: themes contributed at runtime never reach the engine

`ThemeEngine`'s constructor walks the extension registry once and stores the
result in a private final list. There is no registry field, no listener field
and no `IRegistryEventListener` on the class, so a theme bundle installed into a
running framework contributes to `org.eclipse.e4.ui.css.swt.theme` and
`getThemes()` still does not see it until the next start.

Verified against `org.eclipse.e4.ui.css.swt.theme_0.15.100.v20260422-0926.jar`,
the version the IDE on this machine runs, with `javap`.

Not filed; the engine has always worked this way rather than regressed, but the
gap is invisible: p2 reports the install as successful and the theme is simply
absent until a restart.
`eclipse_register_theme` works around it by registering the stylesheet through
`IThemeEngine.registerTheme(String, String, String)`, which the public interface
declares; the four argument overload with the os version match exists only on
the internal class and is deliberately not used.

Related, and measured at the same time: `setTheme` handed an id that matches
nothing loops the themes, falls through, logs a warning through `ILog` and
leaves the current theme alone. It does not throw and corrupts nothing, but the
warning goes where an MCP caller cannot read it, which is why
`eclipse_set_theme` refuses unregistered ids itself instead of forwarding them.

## `LineNumberRulerColumn` paints from a range the widget has already moved past

Observed 2026-08-29 on 4.41 (`org.eclipse.jface.text.source_3.31.100.v20260814-0956`, stock): three `IllegalArgumentException: Index out of bounds` logged as "Unhandled event loop exception", thrown out of `LineNumberRulerColumn.doubleBufferPaint`.

`doubleBufferPaint` captures the `ILineRange visibleLines` at line 695 and then hands it to an `ImageGcDrawer` at 709-714.
SWT invokes that drawer lazily rather than at construction: the stack shows the callback firing from inside `Image.getImageData` during `GC.drawImage` (`GC.java:810` to `916`, `Image.java:1148`, `1267`, `1286`), one frame below `doubleBufferPaint:705`.
By then the widget can have scrolled or shrunk, `JFaceTextUtil.modelLineToWidgetLine` yields a widget line the `StyledText` no longer has, and `doPaint:868` `getOffsetAtLine` raises `SWT.ERROR_INVALID_RANGE`.

Here it surfaced during shutdown, inside the nested event loop of `SaveableHelper.waitForBackgroundSaveJobs`, which widens the window between the capture and the callback.
Four independent stack frames match the shipped source exactly (616, 705, 712, 868), and no `org.eclipse.jface.text` has ever been substituted in this installation, so it is not a local artifact.

Nothing filed upstream yet; the session working in the platform text editors has the analysis.

## `SmartImportJob` leaves auto-build switched off when an import fails

Observed 2026-08-31 on 4.42 while replacing `eclipse_import_project` with the platform's own smart import (`org.eclipse.ui.ide`, `org.eclipse.ui.internal.wizards.datatransfer.SmartImportJob`).

`run(IProgressMonitor)` reads `workspace.isAutoBuilding()`, switches auto-build off, and switches it back on near the end of the same `try` block.
The `catch (Exception ex)` below that returns an error status without restoring it, and there is no `finally` anywhere in the file.
So any exception in between, a `CoreException` out of project creation or anything a third party `ProjectConfigurator` throws, returns a failed import and leaves the workspace with auto-build off, silently and for good.
`ImportProjectTool` restores what it found from a listener on the job's `done` rather than trusting the job.

The same class also calls `PlatformUI.getWorkbench().getWorkingSetManager().addToWorkingSets(res, this.workingSets)` unconditionally in `toExistingOrNewProject`, on every project it creates, without checking whether any working set was asked for.
Adding to zero working sets is a no-op, but the call still forces `PlatformUI.getWorkbench()`, so the class cannot run without a workbench even when no working set is involved.
That is why this tool lives in the ide bundle and refuses headlessly instead of being testable in the core test run.

Not filed upstream yet; a task description for both was handed to a session working in `eclipse.platform.ui`.

## `Control.print` on GTK 3 leaves the printed widget unpainted on screen

Observed 2026-09-03 on GTK 3.24 under Xvfb, reported by a session recording a demo headless: after a widget capture (`eclipse_screenshot` printing through `Control.print`, which a screencast does once per frame) had printed a PDE feature editor once, a root capture of that editor was 3 KB of section backgrounds where the capture a second earlier was 26 KB of tables, headings and buttons, and it stayed that way after the printing stopped until a tab switch forced a repaint.
The printed images themselves were fine.

`Control.print` on GTK 3 (`org.eclipse.swt.widgets.Control`, the `else` branch of `print(GC)`) size-allocates the live top handle to satisfy `gtk_widget_draw`'s precondition and then draws it into the caller's cairo context; the on-screen copy is not invalidated afterwards, and under a window system with no compositor it shows whatever was left.
The `Paintable` prints in `ScreenshotTools` queue `Control.redraw(0, 0, w, h, true)` after every print on GTK, which was verified to keep the root capture identical before, during and after a run of repeated prints.
Nothing filed upstream yet.

## A hot bundle refresh leaves the registry cache stale, and the next start restores editors that throw

Observed 2026-09-03 on 4.42 in the Xvfb test IDE: after `eclipse_install_bundle` replaced `org.eclipse.pde.core` in the live framework (refreshing 22 bundles, `org.eclipse.pde.ui` among them) and the IDE was then restarted normally, every editor the workbench restored from the previous session, a PDE manifest editor and a feature editor, failed to open or close with `InvalidRegistryObjectException: Invalid registry object`, while an editor opened fresh in the same session worked.
Restarting with `-clean` made the same restored editors work.
The extension registry cache written at shutdown evidently held objects from the refreshed contributor, and the restored editor references resolved their descriptors against it.
`eclipse_restart` therefore adds `-clean` by default after a hot install or a substitution, and reports it; the startup costs a few seconds more and the registry and resolver caches are rebuilt.
Nothing filed upstream yet.

## `Display.post` of a mouse button does nothing on GTK 3

Observed 2026-09-15 on GTK 3.24 under Xvfb with `GDK_BACKEND=x11`, SWT `3.135.100.v20260911-2129`: `eclipse_click` moved the pointer onto a `CTabItem` through `Display.post(MouseMove)`, read it back at the right place over the right `CTabFolder`, and posted `MouseDown` and `MouseUp`, both returning true; neither a left click nor a right click changed anything on screen.
An XTest button event from outside the IDE at the same point selected the tab.

`Display.post` (`org.eclipse.swt.widgets.Display`, GTK, `case SWT.MouseDown`) builds a `GdkEventButton` with `send_event = 1` for the window under the pointer and hands it to `gdk_event_put`, and GTK does not deliver it to the widget; `MouseMove` works because it warps through `setCursorLocation` instead.
`XTestInput` sends the button through libXtst with the FFM API and keeps `Display.post` for the move and for other window systems.
Nothing filed upstream yet.

## `Display.getActiveShell` on GTK reports a refused `forceActive` as granted

Observed 2026-09-30 on GNOME Wayland with SWT `3.135.100.v20260924-0820`: after `Shell.forceActive` on a window the user had not clicked, `getActiveShell` returned the shell, while `gtk_window_is_active` stayed false and the compositor kept focus elsewhere for as long as it was polled.
Under Xvfb the same program got focus and both agreed.
`Shell.bringToTop` (GTK) ends with `display.activeShell = this; display.activePending = true;` after `gdk_window_focus`, before any focus-in event, so the active shell reads back the request rather than the result.
`NativeForeground.isForeground` therefore trusts the active shell only once `activePending` is false, and otherwise asks `gtk_window_is_active` for each shell, both reached by name.
Nothing filed upstream yet.

## Reading a pomless Tycho repository through m2e leaves `pom.tycho` files behind

Observed 2026-12-26 with Tycho 5.0.4: a smart import scan with the Maven configurator, a dry run included, wrote `bundles/pom.tycho`, `tests/pom.tycho`, `features/pom.tycho` and `sites/pom.tycho` into the repository.
The files start with `## tycho automatic module detection` and are apparently deleted only when the JVM ends, which in an IDE is hours later.
`GeneratedPoms` recognizes them by that line, and `eclipse_import_project` deletes the ones it caused unless it imported Maven projects, which may be bound to them.
Nothing filed upstream yet.

## No public way to list the loaded dialog settings

Found 2026-10-10: `PlatformUI.getDialogSettingsProvider(bundle)` creates a provider on demand and nothing enumerates the ones that exist, so `eclipse_reset_dialog_settings` cannot tell which bundles hold settings in memory only.
`ResetDialogSettingsTool.loadedBundles` reads the private static `fTrackedBundles` of `org.eclipse.e4.ui.internal.workbench.swt.DialogSettingsProviderService` by name; when the field is renamed it falls back to the `dialog_settings.xml` files on disk and says so under `note`.
Nothing filed upstream yet.

## `Button.WM_SETFOCUS` on win32 throws when a `FocusIn` listener disposes a push button

Observed 2026-11-03 on Windows 11 with `org.eclipse.swt.win32.win32.x86_64` 3.136.0.v20261102-2024: `forceFocus` on a push button whose `FocusIn` listener disposes it throws `NullPointerException` from `Control.menuShell` (`Cannot invoke "Composite.menuShell()" because "this.parent" is null`).
`Button.WM_SETFOCUS` (win32, `Button.java:1212` in that build) sends the event through `super.WM_SETFOCUS` and then calls `menuShell ().setDefaultButton (this, false)` without checking `isDisposed`.
`FocusCalls` catches the exception only when the control is disposed and the stack names `Control.menuShell` under `Button.WM_SETFOCUS`, so `eclipse_press_widget` and a synthetic `eclipse_click` answer rather than fail (`PressRowTest.aFocusListenerThatDisposesTheButtonGivesAStructuredAnswer` drives the real failure on win32, and `theSwtFocusBugOnADisposedButtonAnswersFalse`, `aPressWhoseFocusHitsTheSwtBugGivesAStructuredAnswer` and `aClickStopsWhenFocusDisposedTheButton` imitate it everywhere).
Nothing filed upstream yet.

## A change made right after a build of the whole workspace is never auto-built

Observed 2026-12-26 with auto-build on: `IWorkspace.build` returned, a Java file was created on disk and refreshed while the auto-build job was still scheduled, and no class file appeared, however long the caller waited.
It happened in every run in which the job was still sleeping at the refresh, which is up to a second after the build, and in none after `IProject.build`.
`BuildManager.endBuild` (`org.eclipse.core.resources`) calls `AutoBuildJob.avoidBuild` after a full or incremental build, and the change only sets `buildNeeded` on the same scheduled job.
`AutoBuildJob.shouldBuild` then returns false because of `avoidBuild` and clears `buildNeeded` with it, so the change is lost until the next one.
`WorkspaceSync` therefore lets a scheduled auto-build run before it refreshes, and `eclipse_build` wakes it at the end of a build.
Nothing filed upstream yet.
