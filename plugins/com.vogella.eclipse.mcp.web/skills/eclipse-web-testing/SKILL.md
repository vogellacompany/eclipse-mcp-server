---
name: eclipse-web-testing
description: Test a web application in a real browser driven by the Eclipse MCP server, by reading the page as an outline, clicking and typing as a user would, checking each result and looking at screenshots. Use when asked to test, try or verify a web page, a form, a login or any other flow of a web app, including one running on localhost.
---

# Testing a web application

The page is driven through the `eclipse_web_*` tools in a Chrome, Chromium or Edge installed on the machine.

## 1. Plan the test

Write down each flow as steps with the result a user should see after every step.
Take the expectations from the request, the requirements or the source code, not from what the page happens to show.
Cover the successful path first, then what goes wrong: empty and invalid input, a wrong password, submitting twice, reloading in the middle of a flow.

Ask before running a step that changes data other people rely on, such as an order, a mail or a delete on a shared or production system.
Use test accounts, and ask for credentials instead of guessing them.

## 2. Open the application

Make sure it is running, then call `eclipse_web_open` with its URL.
Check `status`, the final `url` after redirects, the `title` and `settled`.
The first call starts a headless browser with an empty profile; pass `headless` false when the user wants to watch.
Pass `connectUrl` only when the user started a browser with remote debugging for this, because the test then runs with that profile and its logins.
To test VS Code or another Electron app, have the user start it with `--remote-debugging-port=9222` and call `eclipse_web_attach` instead, which drives its window as it is; use `eclipse_web_press` for its shortcuts, such as `Mod+Shift+P` for the command palette.

## 3. Read the page

Call `eclipse_web_snapshot`.
It lists each element with its role, name, state, value and a `ref`.
On a large page, pass `selector` to describe one part of it.
A missing label, an unnamed button or an unexpected state in the outline is a finding of its own.

## 4. Act as a user

- `eclipse_web_type` fills a field or picks an option, and `submit` true presses Enter.
- `eclipse_web_click` clicks a button, link or checkbox; `button` right opens the page's own context menu, and none only hovers, for what shows on hover.

Address elements by `ref` from the latest snapshot, and take a new snapshot when the page changed or a ref is refused.
For steps that are run again later, pass `role` and `name` as the snapshot prints them instead.
When a click is refused because something covers the element, deal with what covers it, such as a cookie banner or a modal, as a user would.
Do not pass `force` to get past it, since a real user could not.
A confirm dialog is dismissed unless `acceptDialogs` is true, so a test can check both answers.

## 5. Check every step

Compare the answer of the action and a new snapshot with the expected result before going on.
Check what appeared and what should have gone, the address, the values of the fields, error messages and the dialogs reported under `dialogs`.
When the result is not there yet, wait for it with `eclipse_web_wait_for` before calling it a failure, since a page can still update after it settled; `gone` true waits for something to disappear, such as a progress message.

Use `eclipse_web_screenshot` to judge what the outline cannot show: layout, overlap, cut off text, images and colours.
Pass `fullPage` true for the whole page, or a `ref` or `selector` for one element.

## 6. Finish and report

Call `eclipse_web_close`; the next `eclipse_web_open` then starts without cookies or storage, which also gives every independent test a clean start.

Report each flow as passed or failed.
For a failure, give the steps from the opened URL, what was expected, what happened, and the screenshot or snapshot lines that show it.
When the source code is available, check the application's own log and name the likely cause.
List what was not covered.

## What these tools cannot see or do

The browser console and the network requests are not readable, so a script error shows only through its effect on the page.
The contents of iframes are left out, and a link that opens a new tab is not followed.
Typing sends no key events per character, and there is no drag and drop or file upload.
The page is shared by every client of this IDE, so do not run two tests at once.
