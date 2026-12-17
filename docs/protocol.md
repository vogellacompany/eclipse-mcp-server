# Protocol

How the endpoint speaks MCP, for client authors and anyone debugging a connection.

The endpoint speaks MCP 2026-07-28, which has no session and starts with `server/discover`, and the earlier session-based revisions, which start with `initialize`, side by side.

Several clients can share one server.
While more than one is connected, `eclipse_get_build_status`, `eclipse_get_test_results`, `eclipse_get_provisioning_status` and `eclipse_get_command_output` refuse to guess "the most recent" entry, so pass the id explicitly.
A 2026-07-28 client has no session, and two copies of the same client cannot be told apart, so such a client always passes the id of the build, test run or other job it asks about.

Session-based clients get tools and the skill files: `initialize`, `ping`, `tools/list`, `tools/call`, `resources/list` and `resources/read`, the last two serving the `skill://` files the instructions name when any skill is installed.
A 2026-07-28 client gets `server/discover`, `tools/list` and `tools/call` and two extensions on top.
With Skills (`io.modelcontextprotocol/skills`), `skills/list` and `skills/get` name the Agent Skills the installed bundles ship, such as `eclipse-java-fix-loop`, and `resources/read` serves their files as `skill://` resources; a skill that names a tool the server does not publish is left out.
With Tasks (`io.modelcontextprotocol/tasks`), a `tools/call` from a client that declares the extension and that has not finished after 5 seconds is answered with a task, which the client polls with `tasks/get` and can stop with `tasks/cancel`; the call timeout still applies.
Every tool returns compact JSON, and every list-returning tool honours `maxResults` and reports `total` and `truncated`.
