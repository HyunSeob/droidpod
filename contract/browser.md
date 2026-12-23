# Managed browser RPC contract

This document describes the Go side of the sealed Android bridge. The default response for an absent engine is `browser_unavailable`. Do not route any browser action to a physical-screen handler. Android must independently enforce the profile, task, page and owner boundary before operating Chromium. These actions are internal and never appear in MCP discovery.

## Envelope

The existing local link authenticates and seals a request with `action`, `params` and `deadline_ms`. A client request carries the OAuth `caller_id` in the envelope and the same `client_id` in `params`. Browser requests never carry a physical `lease_ttl_ms`. A browser task uses an opaque `task_id` issued by Go. The first open supplies it, then every continuation must supply it. Task operations send `page`, empty for task-wide operations and a task-local label such as `p1` for page operations. The owner viewer uses only its server-bound identity.

The table describes additional request parameters and fields inside the successful link's `result`. For a mutating operation include `outcome` as `sent`, `not_sent` or `unknown`. Include `error_code` on failure. Never return a private frame, password, URL, raw CDP handle or profile data in an error. Reject an input when the target is missing, stale, ambiguous or no longer owned. A transport failure after dispatch is uncertain.

| Action | Additional inputs | Result |
| --- | --- | --- |
| `browser_status` | `client_id`, optional task and page | `available` and `take_control` booleans. Check availability without starting Chromium. For a mixed reservation report `busy` or `task_lost` on contention or loss. |
| `browser_open` | HTTP(S) `url` and `mode`, desktop or mobile | `page` and optional `tabs` |
| `browser_tabs` | None | `tabs`. Also resolves an existing label for `browser.page`. Never opens a new tab. |
| `browser_goto` | HTTP(S) `url` | Delivery outcome |
| `browser_back`, `browser_reload`, `browser_close` | None | Delivery outcome and optional `tabs`. Reject closing an owner tab. |
| `browser_snapshot` | None | `nodes` and `truncated`. Invalidate old references for this page. |
| `browser_find` | `target` | `nodes` |
| `browser_read_field` | `target` | String `value` |
| `browser_click` | `target` | Delivery outcome and optional `popups` |
| `browser_type` | `text` and `target` | Delivery outcome and optional `popups` |
| `browser_scroll` | `direction`, up or down | Delivery outcome |
| `browser_wait` | `target`, `state` visible or hidden, `timeout_ms` from 0 through 10000 | `matched` or `wait_timeout` |
| `browser_screenshot` | None | `base64`, `image_width`, `image_height`, optional `mime_type` and short-lived `screenshot_id`. Display only. |
| `browser_release` | None | `released:true` once the client's work ends. Preserve cookies, authorization and owner tabs. |
| `browser_clear_profile` | `client_id` from the sealed owner control API | `cleared:true` only after clearing the profile and tasks. Never available to MCP. |

A selector is an element reference such as `@21`, an object with `role` and `name`, or an object with `css`. A node contains `role`, `name` and optional `ref`. A tab contains `label`, `openedBy` (agent, site or owner) and optional `opener` label. `tabs` is a complete list. `popups` contains new tabs only. Preserve label identity through navigation and never silently change an existing handle's target. Support at most three tabs. On renderer loss report `task_lost`. Block navigation to the DroidPod host at the engine boundary, including redirects, popups and subresources. Keep browser and phone coordinates separate.

## Owner handoff

A ten-minute invitation binds a client, profile, task, page, authorization generation and expiry. The task is suspended immediately. Once claimed, the existing owner gate blocks agents on all targets and drains work before the first frame. Owner calls use **only** `browser_take_begin`, `browser_take_frame`, `browser_take_input` and `browser_take_end`. They reuse the private viewer session, frame, sequence, input and acknowledgement fields with `target:"browser"` and the server-bound client, task and page. The owner RPC has no agent `caller_id`. Return `ok:true` on begin and end. End can identify the surviving `page`. Invalidate old references and require a new snapshot on return. After process loss, owner recovery may send an end without a live task. Clear the hold only on confirmed termination.

The sealed `POST /control/browser-clear-profile` accepts an empty object. The Go server retains profile ownership across release, restart, Pause and revocation until Android confirms the clear. Refuse an active reservation, pending handoff or owner hold.
