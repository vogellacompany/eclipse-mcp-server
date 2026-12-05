---
name: eclipse-platform-change
description: Run changed Eclipse platform or plug-in code inside the IDE that serves this MCP server, by hot code replace or by substituting a workspace bundle and restarting. Use when asked to try a fix to SWT, JFace, the workbench or another installed plug-in in the running IDE.
---

# Running a changed plug-in in this IDE

There are two ways in, and they differ in what they can change.

## Change a method body: hot code replace

When the change only touches method bodies, build the project with `eclipse_build` and call `eclipse_hot_code_replace` with the project.
The running IDE uses the new code at once, without a restart, and a restart brings the installed code back.
It cannot add or remove methods or fields; when it refuses for that reason, use a substitution.

## Change anything else: substitute the bundle and restart

1. Build the project with `eclipse_build` and check `eclipse_get_problems` shows no errors.
2. Call `eclipse_substitute_bundle` with `action` substitute and the project.
   It is a dry run unless `dryRun` is false: check `packedFrom` names the clone that holds your change, then run it for real.
3. Call `eclipse_restart`. It adds `-clean` by itself after a substitution, because the registry cache would otherwise describe the old bundle.
4. After the restart, try the change, for example with the eclipse-ui-testing skill, and check `eclipse_get_log_entries`.

## Put the installation back

Call `eclipse_substitute_bundle` with `action` restore and the `bundle` you substituted, then `eclipse_restart`.
Without `bundle`, restore undoes every substitution of this installation, including ones another session made.
