---
name: eclipse-ui-testing
description: Test a change to an Eclipse or SWT user interface in the running IDE by finding widgets by path, driving them, waiting on conditions and checking a screenshot. Use when asked to try, test or verify a view, dialog, preference page, editor or SWT widget.
---

# Testing an Eclipse UI change

Work from widget paths, never from screen coordinates or fixed pauses.

## 1. Find what is on screen

1. Call `eclipse_list_ui_targets` to see the open shells, which one is modal, and the workbench parts with their ids.
2. Call `eclipse_get_widget_tree` on the part or shell you test.
   Narrow it with `filter` (such as `Button` or `Tree`) and pass `includeItems` or `includeRows` when you need tool items, columns or rows.
   Each widget has a `path` such as `1/0`, `0/i2` or `0/r25`; that path is how every other tool addresses it.

## 2. Mark the log before acting

Call `eclipse_mark_log` and keep the marker.
After the run, `eclipse_get_log_entries` with that marker shows only what your actions logged, UI freezes included.

## 3. Drive the UI

- `eclipse_press_widget` presses a button, tool item or column header, or selects a row, by path. Pass `label` so a stale path is refused instead of pressing something else.
- `eclipse_set_widget_text` types into a text field or combo by path.
- `eclipse_click`, `eclipse_press_key` and `eclipse_type_text` go through the window system, which is what to use when the test is about real input, focus or key bindings.

## 4. Wait on a condition, not a pause

After an action that opens, closes or fills something, call `eclipse_wait_for` with the condition you expect: a shell with a title that is open or closed, a widget that exists or has a text, a selection, an editor, or jobs that finished.
It answers as soon as the condition holds, and a timeout is a normal answer with the last observation of each condition.

## 5. Check the result

1. Call `eclipse_screenshot` of the part or shell and look at the image.
   Crop to bounds from `eclipse_get_widget_tree` rather than by eye, so you know which widget you are looking at.
2. Call `eclipse_get_log_entries` with the marker from step 2 and report any error or freeze.
3. Read values off widgets with `eclipse_get_widget_tree` (with `includeMetrics` for computed sizes) instead of inferring them from the picture.

A UI change is verified when the picture and the widget values both show it, and the log shows nothing new.
