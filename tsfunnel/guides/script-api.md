# DroidPod `phone_script` API Reference

`phone_script` (and saved `phone_run_script`) runs synchronous JavaScript (ES5.1 and most of ES6, no `async`/`await`, no network/file/timer access) in one call. Top-level `return` sets `result`.

Limits: code <= 32 KiB, timeout 30s default (1s–60s), 30 delivered inputs (120 attempted), 200 log lines (16 KiB), 100 outputs (256 KiB total), `sleep` <= 5000 ms per call.

## Globals

| Function / Global | Signature | Defaults & Notes |
| --- | --- | --- |
| `status()` | `status()` | Same as `phone_status` (includes `screen_lease`, `scripts`, `resources`). |
| `read(opts)` | `read({format?, only_interactive?, max_nodes?, settle?})` | Calls `get_tree` defaulting to `format:"json"` and returns the **unwrapped** `screen` object with `nodes[].node_id` (row labels folded as `"a \| b"`). Pass `{format:"compact"}` for line-per-node `tree`. |
| `find(sel, opts)` | `find("text" \| selector, {within?, index?, max?, settle?})` | Read-only `{package, count, matches:[{node_id, text, desc, hint, res_id, class, bounds, clickable, editable, enabled, password?}]}`. Reports each node's **own** unfolded text/desc. `max`: 1–200 (default 50). On an unchanged screen, earlier `node_id`s stay valid. Does not accept a numeric `node_id`. |
| `readField(sel, opts)` | `readField(sel, {take?, regex?, flags?, index?})` | Reads `take` (`text`, `desc`, `hint`, `res_id`, `class`; default `text \|\| desc`) from match `index` (default 0). With `regex`, returns capture group 1 or group 0 (or `null` if regex fails). Throws `no_match` when no node matches; `invalid_args` on unknown options or invalid `take`. |
| `click(target, opts)` | `click("text" \| nodeId \| selector \| coords, opts)` | One targeting mode only (`node_id` OR selector OR `{x, y}`). Accepts `long_click` or `double_click` (not both), `coord_space`, `screenshot_id`, `return_tree` (default `true`), `settle` (`"normal"\|"fast"\|"none"`). `return_screenshot` is rejected inside scripts. |
| `type(text\|opts, opts)` | `type("text", opts)` or `type({text?, node_id?, target?, append?, ime_fallback?, submit?, return_tree?, settle?})` | Put selector keys inside `target: {...}`, never at top level. Do not combine `node_id` and `target`. Replaces text unless `append:true`. |
| `scroll(dir\|opts, opts)` | `scroll("down" \| opts, opts)` | Directional (`direction`, `node_id`, `until_text`, `exact`, `max_scrolls`) OR coordinate swipe (`x1, y1, x2, y2`, `duration_ms`, `coord_space`, `screenshot_id`). Supports `return_tree`, `settle`. Do not mix modes. |
| `drag(opts)` | `drag({from_node_id\|from\|x1/y1, to_node_id\|to\|x2/y2, hold_ms?, duration_ms?, coord_space?, screenshot_id?, return_tree?, settle?})` | Default `hold_ms:500` (long-press drag); `0` for immediate drags. `return_screenshot` is rejected inside scripts. |
| `pinch(scale\|opts, opts)` | `pinch(2.0, {node_id\|center_x/center_y?, duration_ms?, coord_space?, screenshot_id?, return_tree?, settle?})` | `scale` 0.1–10.0 (`!= 1.0`). `return_screenshot` is rejected inside scripts. |
| `key(name, opts)` | `key("backspace", {repeat?, return_tree?, settle?})` | Special keys (`repeat` 1–20; `select_all` cannot repeat). Android 9–12 send `enter` and `backspace` only. |
| `wait(text\|sel, opts)` | `wait("text" \| selector, {timeout_ms?, exact?, text_gone?, package?, return_tree?, settle?})` | Defaults to `return_tree: false` (unlike MCP `phone_wait`'s `true`). **Throws `wait_timeout`** if the condition does not hold within `timeout_ms` (default 5000, max 10000). |
| `globalAction(name, opts)` | `globalAction("back"\|"home"\|"recents"\|"notifications"\|"quick_settings"\|"dismiss_notifications"\|"wake"\|"lock", {return_tree?, settle?})` | Same as `phone_global_action`. |
| `openApp(app, opts)` | `openApp("Chrome", {timeout_ms?, return_tree?, settle?})` | Same as `phone_open_app`: waits for the app (`timeout_ms` default 8000, max 10000) and reports `launched`. |
| `openUrl(url, opts)` | `openUrl("https://...", {allow_deep_link?, wait_package?, timeout_ms?, return_tree?, settle?})` | Same as `phone_open_url`. With `wait_package`, waits for the app the link ends in and reports `launched`. Refuses DroidPod's own host (`protected_ui`). |
| `apps(query)` | `apps("maps")` or `apps({query:"maps"})` | Same as `phone_list_apps`. |
| `notifications(opts)` | `notifications({package_filter?, limit?, only_replyable?})` | Same as `phone_notifications`. `opts` must be an object when passed. |
| `replyNotification(opts)` | `replyNotification({reply_key, message, operation_id?, allow_duplicate?})` | Same as `phone_reply_notification`. |
| `readList(opts)` | `readList({direction?, max_scrolls?, max_items?, within?, item_res_id?, stop_on_text?, exact?, stop_regex?, group_selector?, return_tree?, settle?})` | Same as `phone_read_list` (`return_tree` defaults to `false`). |
| `sleep(ms)` | `sleep(500)` | Sleeps up to 5000 ms; interrupted immediately by timeout/pause/revoke. |
| `log(...)` / `console.log(...)` | `log("msg", obj)` | Appends formatted lines to `logs`. |
| `output(key, value)` | `output("total", 12000)` | Stores JSON value in `outputs[key]`; preserved even if a later step fails. |
| `args` | `args.query` | Deeply frozen copy of the call's `args` object. |

## Selectors & Validation

- Selector object: `{text, desc, hint, text_regex, res_id, class, within, index}`.
- `within` is a string (`"Row label"` or `"#res_id"`) or `{text, desc, hint, text_regex, res_id, class}`.
- Unknown keys, non-object options, or conflicting modes throw `invalid_args` (`not_sent`) before reaching the phone.
- Screenshots cannot be taken inside a script; take them with `phone_screenshot` or `return_screenshot:true` on `phone_click`/`phone_drag`/`phone_pinch` outside, then pass `coord_space:"screenshot"` and `screenshot_id` to `click()`/`scroll()`/`drag()`/`pinch()`.

## Errors: Catchable vs Fatal

- **Catchable (`try`/`catch`):** `no_match`, `ambiguous_selector`, `wait_timeout`, `invalid_args`, `invalid_regex`, `stale_node`, `not_editable`, `not_scrollable`, `node_disabled`, `no_focused_field`, `reached_end`, `obscured`, `out_of_bounds`, `stale_screenshot`, `notification_changed`, `notification_gone`, `duplicate_suspected`, `app_not_found`, `ambiguous_app`.
  - Thrown `Error` properties: `e.code`, `e.call`, `e.outcome` (for inputs), `e.hint`, `e.result`.
- **Fatal (aborts immediately; cannot be caught):** `script_timeout`, `script_action_limit`, `script_memory_limit`, `request_cancelled`, `paused`, `server_paused`, `revoked`, `insufficient_scope`, `blocked_app`, `protected_ui`, `device_locked`, `script_policy_blocked`, and any step with `outcome: "unknown"`.

## Result Shape & Approval Flow

```json
{
  "ok": true,
  "outcome": "sent | not_sent | unknown",
  "result": "...",
  "outputs": {},
  "logs": [],
  "calls": 4,
  "mutating_calls": 2,
  "duration_ms": 1420,
  "error_code": "optional",
  "error": "optional",
  "failed_call": "optional",
  "screen_summary": "optional compact tree on uncaught step/script error"
}
```

- `outcome` reflects **inputs only**: a successful read-only script returns `ok: true, outcome: "not_sent"`.
- On `outcome: "unknown"`, inspect the screen or `phone_status.last_actions` before re-running.
- Under `saved_only` (or for unapproved/disabled saved scripts, or `phone_scripts` `save`/`delete`), DroidPod returns `script_policy_blocked` / `script_not_approved` / `script_disabled` with `approval_url` and `approval_id`. Share `approval_url` with the user and retry the exact same call with `approval_id`. If policy is `off`, no `approval_url` is returned; only the user can change the policy in the DroidPod app.

## Example

```js
openApp("Shop");
wait({text: "Cart"});
try { click("Dismiss", {return_tree: false}); } catch (e) {}
type({text: args.coupon, target: {hint: "Coupon code"}, submit: true});
var total = readField({res_id: "total"}, {regex: "([0-9,]+) won"});
output("total", total);
var items = readList({item_res_id: "row", max_scrolls: 5}).items;
return {total: total, count: items.length, screen: read({max_nodes: 40})};
```
