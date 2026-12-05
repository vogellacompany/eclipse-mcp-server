---
name: eclipse-java-fix-loop
description: Make Java code in the Eclipse workspace compile and its tests pass, using the IDE's incremental compiler, JDT quick fixes and JUnit runner instead of a command-line build. Use when asked to fix compile errors, check what a change broke, or run tests in Eclipse.
---

# Fixing Java code with the running IDE

The IDE compiles incrementally, so asking it is much faster than a full command-line build.

## 1. Know what was broken before

Call `eclipse_mark_problems` before you edit and keep the marker.
After the change, `eclipse_get_problems` with that marker answers only what appeared and what went away, which is usually a few lines instead of every problem in the workspace.

## 2. Edit, then build

Edit the files with your own tools, then call `eclipse_build` for the projects you touched.
`eclipse_get_problems` never starts a build; if its answer says `upToDate` false, build first.
A build that outlasts its wait answers with a `buildId`; poll it with `eclipse_get_build_status`.

## 3. Fix what the compiler reports

1. Call `eclipse_get_problems` (with the marker from step 1).
2. For each error, call `eclipse_get_quick_fixes` on its file to see what JDT offers, most relevant first.
3. Apply one with `eclipse_apply_quick_fix`, passing the problem's `problemId`, its `offset` and the fix's label exactly as listed.
   It is a dry run unless `dryRun` is false: read the edits it reports, then apply for real.
4. Build again and repeat until `eclipse_get_problems` with the marker lists nothing new.

## 4. Run the tests

Call `eclipse_run_tests` with the project and the test classes the change affects.
A plug-in test launches a second Eclipse and answers with a `runId`; poll it with `eclipse_get_test_results`.
Report failures with their expected and actual values, fix, and run only the failing classes again.
