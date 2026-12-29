# Extending and embedding the server

## Contributing a tool

Tools are contributed through the `com.vogella.eclipse.mcp.core.tools` extension point:

```xml
<extension point="com.vogella.eclipse.mcp.core.tools">
   <tool class="com.example.MyTool"/>
</extension>
```

`com.example.MyTool` implements `com.vogella.eclipse.mcp.core.IMcpTool`.
It is called on a worker thread, must not open a dialog, must say in its description if it changes anything, and must finish within the call timeout or hand back a handle to poll.
A bundle can replace a tool of the same name with a richer version by contributing it with a higher `priority`, as in `<tool class="com.example.BetterScreenshot" priority="1"/>`; the highest priority wins while both bundles are installed.
See `AGENTS.md` for the full set of rules.

## Describing a product

A product that embeds the server tells clients what they are connected to through the `com.vogella.eclipse.mcp.core.server` extension point:

```xml
<extension point="com.vogella.eclipse.mcp.core.server">
   <serverInfo name="com.example.product"/>
   <instructions replace="true">Example Product: call example_login_state first; order ids look like ORD-123.</instructions>
</extension>
```

Clients put the instructions into the agent's context.
Contributed texts are appended to the default instructions, which describe the IDE, and `replace="true"` leaves the default out.
`serverInfo` sets the name and version reported on `initialize` and in every 2026-07-28 result; the version defaults to the contributing bundle's.

## Contributing a skill

A bundle publishes an Agent Skill, a directory with a `SKILL.md` and any supporting files, through the `com.vogella.eclipse.mcp.core.skills` extension point:

```xml
<extension point="com.vogella.eclipse.mcp.core.skills">
   <skill path="skills/eclipse-java-fix-loop"/>
</extension>
```

The `SKILL.md` begins with YAML frontmatter that holds `name`, equal to the directory's name, and `description`, and the skill's parent folder goes into `bin.includes`.
The server reads the skills each time it starts.

## In an RCP application

The server starts through a declarative service, so an RCP application needs `org.apache.felix.scr` and a workspace, but no `org.eclipse.ui.startup`.
Install `com.vogella.eclipse.mcp.core`, `com.vogella.eclipse.mcp.basic`, `com.vogella.eclipse.mcp.server` and the third party bundles the feature lists; specialized provider bundles are optional and each adds its own tools.
`com.vogella.eclipse.mcp.ui` also resolves in a pure E4 application, which then gets the widget, screenshot, keyboard, menu, dialog and settle tools, with parts named by their model element id, or by their label where they have none; `eclipse_run_workbench_command` runs the application's commands, and the tools built on editors, views, perspectives and the command list need the 3.x workbench and say so.
The tools that need only a Display also work on a dialog the application shows before its workbench, such as a login in `@PostContextCreate`.
Without the ui bundle there is no preference page, so enable the server in `plugin_customization.ini`:

```
com.vogella.eclipse.mcp.server/enabled=true
com.vogella.eclipse.mcp.server/port=8642
```

The product only reads `plugin_customization.ini` when it points at it, with the `preferenceCustomization` product property or `-pluginCustomization <file>` on the command line.
`-Dcom.vogella.eclipse.mcp.server.quiet=true` keeps the server's informational entries (start, stop, replaced tools, unpublished skills) out of the log and raises Jetty, the MCP SDK, reactor and networknt to `warn` under slf4j-simple, for the whole JVM and unless the application configured them, so they stop writing to the application's console.

The server bundle's built manifest requires the `osgi.component` extender, so without `org.apache.felix.scr` in the product it does not resolve.
A product materialized by Tycho does not start bundles on its own, so start `org.apache.felix.scr` (`org.apache.felix.scr@2:start` in `config.ini`) for the server, and `org.eclipse.core.runtime@start` and `org.eclipse.equinox.common@2:start` for the application itself, in the `.product` configuration or as `osgi.bundles` entries; an application whose runtime bundles are not started fails with "Unable to acquire application service".

The ui bundle is optional: `core`, `basic` and `server` run the server with the workspace, file, build and log tools but no UI tools.
Adding `com.vogella.eclipse.mcp.ui` requires the bundles listed in its `META-INF/MANIFEST.MF`, where the 3.x workbench (`org.eclipse.ui`, `org.eclipse.ui.workbench.texteditor`) is optional, but not `org.eclipse.ui.ide`, `org.eclipse.compare` or `org.eclipse.debug.ui`, so it adds no p2, navigator or Debug perspective to a product; leave it out unless you want the screenshot, widget and keyboard tools, or in an IDE the editor and view tools.
Keep `org.eclipse.ui.workbench` out of a pure E4 application: when its model is assembled, `BindingToModelProcessor` removes every key binding of the application model that no `org.eclipse.ui.bindings` extension declares, so the application's own shortcuts stop working.
`com.vogella.eclipse.mcp.ide` holds the IDE-only tools, `eclipse_open`, `eclipse_open_compare`, `eclipse_run_launch_shortcut` and `eclipse_import_project`; it requires `org.eclipse.ui`, so leave it out of an RCP product.
