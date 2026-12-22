# DroidPod 1.0 design

**Working draft · 2026-12-22 · Baseline [7728e1d](https://github.com/HyunSeob/droidpod/commit/7728e1d2cd62e316e994145396523ecb67e471de)**

A Pickle user leaves an Android phone at home. From an iPhone they can ask for a result, handle a private step themselves in Safari and let Pickle finish the task. The agent learns one scripting API for Android and the web. The owner installs one APK. There is no companion app, PC, new relay service or Chromium build farm.

The 1.0 goal is to make that experience reliable enough to keep the public contract stable. This document proposes the contract. The [current tool guide](../docs/tools.md) describes what works today.

## What changes

| Area | Today | 1.0 direction |
| --- | --- | --- |
| Agent interface | 25 tools plus script functions | One way to perform ordinary actions, from a single tap to a saved workflow. Nine proposed tools including management. |
| Runtime | Synchronous JavaScript in Goja | Accept JavaScript and TypeScript in the same call. Publish typed help. Keep the existing execution controls. |
| Android | Accessibility, notifications, clipboard and files | Preserve those capabilities. Installed browsers follow the same rules as other apps. |
| Web | Off-screen Chromium tested in a separate lab | Ship a managed [DroidPod Browser](droidpod-browser.md) with desktop and mobile layouts on supported devices. |
| Human input | [Take Control](../docs/setup.md#take-control) operates the physical phone | Extend the [same owner experience](take-control.md) to a live browser tab without waking the Android display. |

**Proposed choices to validate.** The nine names, target syntax, pairing UI and migration mechanism below are candidates. The owner must retain effective control, old grants must never expand silently, and a browser release must include same-tab handoff. Those requirements hold across implementation choices.

## The first task

Pickle receives “Where is my latest order?” on a freshly paired device. It should be able to complete the task with the advertised tools alone, even if the client cannot read MCP resources.

1. Check `status` for the API version, allowed targets, script policy and any owner hold. Use `help({topic: "browser"})` only if the method is unfamiliar.
2. Call `run` with the browser target. Open the orders page in desktop mode because the mobile site omits the delivery details. Return a compact observation or just the needed fields.
3. If sign-in is required, stop. Call `request_control` for this browser task. Send the owner the link and a short explanation. Do not ask for credentials or hold an MCP request open.
4. The owner authenticates in Safari, checks the client and site, takes control, completes sign-in and explicitly returns the same tab. If Safari disconnects, reconnect to the held task. A chat message cannot release it.
5. Pickle confirms return through `status`, reads the tab again, extracts the delivery status and releases the task. A subsequent authorized task can reuse the login while the site session is valid.

### Example calls

These are proposed tool arguments. The script body executes inside a function so top-level `return` works. The example uses a synthetic site.

```json
{
  "target": "browser",
  "code": "browser.open(args.url, {mode: 'desktop'}); return browser.read()",
  "args": {"url": "https://shop.example/orders"}
}
```

After return, the agent can ask for one field. Reopening the URL would lose the user's place.

```json
{
  "target": "browser",
  "code": "return browser.readField({css: '[data-delivery-status]'})"
}
```

A separate call with `target: "both"` can span both targets. Given permission to draft a note, the agent can read a web result and prepare text in an Android app in one call. This example assumes a fixture with an editable field named “Note”.

```ts
const delivery: string = browser.readField({css: "[data-delivery-status]"})
phone.openApp("Notes")
phone.wait({hint: "Note"})
return phone.type(delivery, {target: {hint: "Note"}})
```

## The MCP surface

Keep the existing authenticated Streamable HTTP endpoint. Give the agent one catalog per connection. A typical task needs only `run`, optional `help` and a visual fallback. Keep actions with different output formats, lifetimes or approval rules explicit.

| Tool | Proposed contract |
| --- | --- |
| `run` | Exactly one of `code` or saved `name`. Inline code declares `target` as `phone`, `browser` or `both`. A saved script carries its approved target. Accept `args`, optional `timeout_ms` and an approval reference where applicable. |
| `help` | No arguments lists available namespaces. A topic returns signatures, selectors, defaults, errors and one short example. Works without an execution lease. |
| `screenshot` | Return an MCP image for one target, with dimensions and a short-lived reference. Never mix phone and browser coordinates or return owner frames. |
| `status` | Report capabilities, effective policy, availability, pending request and recovery state. During owner control reveal only the hold. |
| `scripts` | List, get, save or delete named scripts under the existing owner policy. Running by name belongs to `run`. |
| `request_control` | Create a short-lived invitation for one authorized target. Only the authenticated owner can take or return control. |
| `release` | Relinquish the caller's phone lease or close its browser task. Preserve authorized site data. Cannot release an owner hold. |
| `files` | Keep client-bound file transfers and existing size, destination and retry rules. No browser upload or download in this release. |
| `update` | Preserve the zero-argument signed update flow, owner switches and restart behavior. |

### One vocabulary

Use one definition per operation for the host binding, input checks, TypeScript declarations, examples and help. A script can use only the targets declared for that run. Missing methods should produce a focused hint with the closest valid signature. Publish the same guide through `droidpod://script-api`. Keep the complete reference out of every tool description.

| Current operation | 1.0 equivalent |
| --- | --- |
| `phone_get_tree`, `phone_wait`, `phone_read_list` | `phone.read()`, `phone.wait()`, `phone.readList()` |
| `phone_click`, `phone_type`, `phone_scroll`, `phone_drag`, `phone_pinch`, `phone_key` | Corresponding methods on `phone`, including `phone.click()` and `phone.type()` |
| `phone_global_action`, `phone_open_app`, `phone_open_url`, `phone_list_apps` | `phone.globalAction()`, `phone.openApp()`, `phone.openUrl()`, `phone.apps()` |
| `phone_notifications`, `phone_reply_notification`, `phone_clipboard` | `phone.notifications()`, `phone.replyNotification()`, `phone.clipboard()` with existing restrictions |
| `phone_script`, `phone_run_script`, `phone_scripts` | `run` by code or name, and `scripts` for management |
| `phone_status`, `phone_screenshot`, `phone_request_control`, `phone_release`, `phone_files`, `phone_update` | Corresponding dedicated tools above |
| Managed Chromium | `browser.open()`, `back()`, `reload()`, `tabs()`, `switchTab()`, `closeTab()` and the shared observation and input methods |

Both namespaces use `read`, `find`, `readField`, `click`, `type(text, options)`, `scroll` and `wait`. Keep target-specific selectors. Phone uses accessibility attributes or a current node ID. Browser uses a current reference, role and name, or a supported CSS selector. Reject ambiguity, stale references and conflicting selectors. A phone URL opens in the installed handler. Only `browser.open` uses managed Chromium.

### What the agent sees

For example, `help({topic: "browser.readField"})` could return this complete entry. Keep related types in the same response so a single lookup suffices.

```ts
type WebTarget =
  | { ref: number }
  | { role: string, name: string }
  | { css: string }

declare namespace browser {
  /** Read one element's visible text. Throws on zero or multiple matches. */
  function readField(target: WebTarget): string
}
```

For example, use `return browser.readField({role: "heading", name: "Delivery"})`. On `no_match`, `ambiguous_selector` or `stale_ref`, call `browser.read()` and refine the target. This operation sends no input.

### Results and recovery

Keep `ok` separate from input delivery. A read can succeed with `outcome: "not_sent"`. A failed run may already have sent inputs. A script cannot roll them back.

```json
{
  "ok": false,
  "outcome": "sent",
  "stage": "execute",
  "calls": 3,
  "mutating_calls": 1,
  "failed_call": "browser.click",
  "error_code": "ambiguous_selector",
  "hint": "Read the current tab and choose one ref. Do not repeat earlier steps."
}
```

- Report source position for syntax errors before any host call. Report validation failures at the failing step. A declared type cannot guarantee that an element exists.
- Stop immediately on uncertain delivery, a guard failure, Pause, revocation, owner intervention or cancellation. On `unknown`, inspect fresh state before deciding what remains. Never replay the whole run automatically.
- Keep results bounded. Return the requested value, counts and actionable errors. A browser failure must never trigger the existing physical-screen summary. Discard delayed results when ownership changes.

## Execution and trust

### Runtime

Use esbuild's in-process Go transform for TypeScript syntax, then the existing [Goja runtime](../tsfunnel/script_engine.go) with a fresh VM per run. Keep ordinary JS valid. Check generated declarations and examples in development. The transform strips types and provides no semantic type checking. Do not advertise a type-safe run. Evaluate an optional on-device checker separately against error prevention, start time, memory and APK size.

Keep the synchronous execution model, disabled source-map loading, bounded output conversion, regexp limits and owner stop. Accept a script body with no external modules, filesystem, arbitrary networking or page globals. Isolate the automation runtime from site code. Browser methods alone reach the engine through controlled operations. Raw CDP and arbitrary page evaluation stay internal.

### Pairing and owner policy

For a normal Pickle setup, request phone control explicitly and show the consequences once in plain language. Show managed browser access and reuse of signed-in sessions only when requested and enabled. Let the owner approve the requested combination or decline. Keep read-only grants available for constrained clients. Never infer browser access from phone control, or phone access from a browser-only request. Preserve Device Flow's scope-omission behavior. Reject unknown new scopes before legacy normalization.

Preserve `off`, `saved_only`, `run_approve_save` and `full`, including their existing approval rules. With `off`, no script may run, save or delete, even once. Explain that ordinary scripted actions are unavailable. Never silently change policy or retry via a different API. Keep diagnostics and permitted owner recovery available. The current default permits ad hoc runs and requires approval for saves. Bind each one-time approval to client, original source, arguments, script identity, API version and target set. Consume a one-time approval only after reserving every required target.

### Coordinating the phone and browser

Replace the [unconditional phone lease](../tsfunnel/script_tools.go) with explicit reservations. Browser-only work must leave the physical screen alone. For `both`, try the phone first, then the profile, and roll back a new reservation on contention before executing any instruction. Never drop a lease held before the attempt. Check scope, target, script policy, generation and revocation at each host call and immediately before dispatch. Recheck before delivering results.

Share the existing owner session, authenticated viewer and persistent exclusion of agents. An invitation alone cannot block the whole device. While a browser invitation is pending, suspend that browser task. On owner claim, block agent access across both targets and stop file access and notification webhooks as in phone takeover. Drain outstanding work before the first private frame. Explicit return permits fresh observations under existing grants only. See [handoff rules](take-control.md#handoff-rules) for disconnect and recovery.

Keep the sealed local link, screen and pixel guards, lock-screen rules, protected apps, own-host restrictions and metadata-only activity log. Do not log source, arguments, page data, credentials, target URLs or images. Preserve Pause and both revocation paths. A renderer failure must leave phone MCP usable.

## Migration and release

Bind the catalog version to the client grant at explicit enrollment and preserve it across refresh. Existing grants stay on the [0.x contract](../contract/tool-actions.txt). New clients can choose the 1.0 catalog. A client must reconnect and refresh discovery after opting in. Never advertise both catalogs together or let a call switch versions. Apply the same access and owner barriers to both.

Preserve existing saved JavaScript, names, arguments and approval state under the legacy API. Keep legacy globals available to those scripts. To migrate, preview the new source and targets, save a separate revision and obtain the required approval. Never rewrite a user's code or carry an approval across changed code or capabilities. Decide the legacy support window before announcing 1.0.

### Evidence behind the runtime choice

Local experiments inform this proposal. The current full `tools/list` response measured 51,949 JSON bytes. Measure model token usage separately for each client. A temporary Mac ARM64 harness created a new VM per run, called a mock Go function and filtered 300 synthetic rows. Across 1,500 measured runs, median time was 0.133 ms for Goja and 0.417 ms for the TypeScript transform plus Goja. The stripped Android ARM64 test binaries were about 11.0 and 16.6 MiB respectively. These figures exclude Android IPC, network and the shipping APK. Reproduce on devices before setting budgets.

### Decisions to close before freezing the API

| Question | How to decide |
| --- | --- |
| Does the smaller tool set help Pickle? | Compare like-for-like tasks below. Reject a design that saves schema bytes but increases failed first attempts or unsafe retries. |
| Should semantic checks run on the phone? | Count mistakes caught before an input. Compare that benefit with cold start, memory, compatibility and maintenance on the lowest supported device. |
| Where can Chromium ship? | Produce signed builds and verify install, upgrade, renderer isolation and independent phone operation. Publish an OS and ABI matrix before promising support. |
| How long should the old catalog remain available? | Test reconnection, script migration and explicit rollback to the original grant behavior without expanding access. Document the transition before removing anything. |

### Acceptance checks

- [ ] **Agent experience.** Compare 0.x and 1.0 with the same client, model, prompts and initial state. Test a cold start without MCP resources, one tap, a long list, a saved task, a mixed task and recovery from a bad selector. Record first-try success, total calls, tokens including help, latency and duplicate actions. A smaller catalog alone does not establish improvement.
- [ ] **Contract.** Cover every row above, including clipboard, image coordinates, notification reply idempotency and file handles. Follow [MCP API design](../docs/development.md#mcp-api-design). Test the published schema, script wrapper, Go and Android handlers together, including existing fixtures, generated help, examples and migration guides.
- [ ] **Trust and recovery.** Test both OAuth flows, old and refreshed grants, all script policies, target contention, saved approvals, stop, revoke, Pause and restart. A second client cannot observe private input, inherit a login or resume a stale task.
- [ ] **Browser.** Pass the [browser release checks](droidpod-browser.md#evidence-and-release-gates) with a real Pickle conversation and Safari over cellular data. Exercise desktop-only controls, Korean input, a popup, a dropped connection and next-day login reuse.
- [ ] **Distribution.** Test a signed in-place upgrade across the supported device matrix. Preserve phone functionality on Android 9 and the three shipped ABIs. Resolve the Chromium support matrix, APK size, notices and patch process. Check localization, Go race tests, JVM and Robolectric suites.
- [ ] **Version decision.** Confirm stable names, compatibility policy and multi-device results against [Versions and releases](../docs/development.md#versions-and-releases). Keep incomplete work off the daily release branch. No version bump or release follows from this draft.

**First implementation test.** Run one existing Android workflow through the proposed `help` and `run` interface using the current host operations. Verify the result, side effects, failure recovery and owner interruption against the same 0.x task. This tests the main usability assumption before committing to the public schema or changing the APK build.
