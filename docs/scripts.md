[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Write and run scripts

Use `phone_script` to run several phone operations in one MCP call. Use
`phone_scripts` to manage saved code and `phone_run_script` to run it by name.
The phone runs synchronous JavaScript in a sandbox without network, file,
timer or module access. Top-level `return` sets the result.

## Try a read-only script

Send these arguments to `phone_script` on an unlocked phone with Accessibility connected.

```json
{"code":"return find(args.label).count","args":{"label":"Settings"},"timeout_ms":5000}
```

Check `ok` first. A result of `0` means no match on this screen. A read-only
run can succeed with `outcome: "not_sent"` because it sent no inputs.

## Combine steps

Use the [JavaScript function reference](../tsfunnel/guides/script-api.md#globals)
or request `droidpod://script-api` through `resources/read`. Inspect the target
app first and substitute its actual labels and resource IDs in this example.

```js
openApp("Shop");
wait({text: "Cart"});
click({text: "Cart"});
var total = readField({res_id: "total"}, {regex: "([0-9,]+) won"});
var items = readList({item_res_id: "row", max_scrolls: 5}).items;
return {total: total, count: items.length};
```

## Timeouts and recovery

**Run duration.** Both `phone_script` and `phone_run_script` accept a positive integer `timeout_ms`
from 1 to 9223372036854 for the whole run. Zero and null are invalid. For example, `120000` allows two minutes. Omit it for no script deadline.
Neither input attempts nor delivered inputs have a quota. `mutating_calls` excludes `not_sent` inputs.
Each Android call still has its own timeout. The caller must keep the request open. Client timeouts can
cancel it, and other clients wait for screen access while it runs.

**Stopping and resuming.** In **Settings → Scripts**, tap **Stop all running scripts** to interrupt
current scripts without disabling future runs. The error is `script_interrupted`. A stop cannot undo
an input already sent. Write loops that check progress after each step and exit when the goal is met
or progress stalls. On a retry, read the screen and skip items already in the desired state.

Read [the outcome contract](tools.md#the-outcome-contract) before retrying.
Catch errors such as `no_match` for optional steps. A protection refusal, an
`unknown` outcome, a timeout or cancellation stops the run even inside
`try` / `catch`. Check the screen before continuing. Outputs collected before
failure are preserved. See [errors](../tsfunnel/guides/script-api.md#errors-catchable-vs-fatal)
and [result fields](../tsfunnel/guides/script-api.md#result-shape--approval-flow).

## Saved scripts and approvals

- **Scope and the screen.** With `phone:read` only, input functions fail with `insufficient_scope` and
  nothing reaches the phone. A running script holds the screen lease, so no other client's input lands in
  the middle of it.
- **Saved scripts.** `phone_scripts` saves a script under a name (`^[a-z0-9][a-z0-9_-]{0,63}$`, up to
  32 KiB of code, 100 scripts) and `phone_run_script` runs it with `args`. A saved script runs only while it
  is enabled, and only once the owner approved it (unless the policy is `full`).
- **The owner's policy.** The phone's owner decides what runs without asking in the DroidPod app
  (Settings → Scripts), or from an approval page when a request is reviewed:

  | Policy | One-off `phone_script` | Saved scripts | Save / delete |
  | --- | --- | --- | --- |
  | `off` | Refused, no approval possible | Refused, no approval possible | Refused, no approval possible |
  | `saved_only` | Needs approval each time | Approved and enabled ones run | Needs approval |
  | `run_approve_save` (default) | Runs | Approved and enabled ones run | Needs approval |
  | `full` | Runs | Enabled ones run | Allowed |

  When approval is needed the answer is `not_sent` / `script_policy_blocked` (or `script_not_approved`)
  with `approval_url` and `approval_id`. Give the link to the user; once they approve on that page, call
  again with the same code or name, the same `args` and the returned `approval_id`. The page offers *allow once*,
  *approve and save*, *full access for 15 or 60 minutes*, a policy change, or *deny*. A request expires
  after 5 minutes, and an *allow once* approval covers that exact code with those exact `args` from that
  client, once; a `busy` answer does not use it up. Every owner decision applies to the version of the
  script the owner read: if it was saved again meanwhile, the decision fails with `script_changed`.

  `off` is strict: every run, save and delete answers `script_policy_blocked` with no `approval_url`,
  an earlier *allow once* approval does not apply, and no temporary full access lifts it
  (switching to `off` ends one that is running). Only `phone_scripts` `list` and `get` still work, so an
  agent can see what is saved. To allow runs again, the owner can change the policy
  in DroidPod under **Settings → Scripts**.
- **Revoke.** Revoke All, or Revoke on one client in the app, stops that client's running scripts and the
  rest of its JSON-RPC batch at once: the script ends with `revoked` and the remaining batch items answer
  JSON-RPC error `-32001`.
