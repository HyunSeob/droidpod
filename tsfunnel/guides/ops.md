# Files, updates and connection diagnostics

## Work with shared files

Check `status.file_access`. If the owner has enabled **Shared file access** in
DroidPod and granted Android storage permission, use `help` with
`{"topic":"files"}`. In any `run` target, use `files.roots()`, `files.list("/sdcard")`
or `files.search(".pdf", {path:"/sdcard/Documents"})`. Continue with the returned
`next_offset` as `offset` until null. Narrow incomplete searches, including scans that ran short of time.
Check `files.stat(path)`. Read UTF-8 or binary chunks with
`files.read(path, {encoding:"base64",offset:0})` (128 KiB maximum).
Use `files.write(path,data)` to create a file. Only request `mode:"replace"`
or `mode:"append"` with permission. Use `files.mkdir(path)`, `files.copy(path,to)`
or `files.move(path,to)` for new destinations. `files.delete(path)` permanently
deletes a file or empty directory. Check the destination after uncertainty.
With file access off, use the transfers below or private browser downloads.

## Transfer Android files

Use `files` for authorized transfers. It needs no screen lease. Use `browser.downloads()` for private site downloads. Use `page.upload` to attach a completed download or a live `files` handle to a site with permission.

| Direction | Up to 700 KiB of raw data | Up to 8 MiB over OAuth-protected HTTPS |
| --- | --- | --- |
| To the phone | `action:"write"` with `filename`, `mime_type`, `destination`, `data_base64` and `operation_id` | `POST /files` with raw bytes or multipart field `file`, then `files` with `action:"copy"` |
| From the phone | `action:"get"` with `file_id` returns Base64 | `GET /files/{id}` returns the bytes |

- Share Inbox items stay readable by every paired client for up to 24 hours, unlike client-bound upload and screenshot handles. Explain that before asking the owner to share an item to **DroidPod Inbox** and confirm. Call `files` with `{"action":"list","location":"inbox"}` and select the intended item. Use `get` with `encoding:"metadata"` to check the size and download path without returning file bytes.
- For a phone screenshot, write or upload, use the same client’s short-lived `file_id` as `source`. Check active handles with `{"action":"list","location":"handles"}`. Replace `file_example` below with that ID. Copy JPEG, PNG or WebP to `gallery`. The `downloads` destination also accepts PDF, TXT and CSV.

```json
{"action":"copy","source":"file_example","destination":"downloads","operation_id":"report-001"}
```

Use a unique `operation_id` for each write or copy. It is required for writes. Reuse it only for an identical retry from the same client. Check the returned path and `verified` flag. A write also returns a five-minute `file_id`. Writes and ordinary HTTP uploads share 8 slots and 16 MiB per client, so earlier handles may expire sooner. Replays do not renew them. Retry records are bounded and lost on restart, so check for an existing file after an interruption.

## Update between tasks

Check `status.update`, including `current`, `available`, `latest`, `release_url`, `state`, `blocked_by`, `error_code` and `hint`.

1. **Check fresh status and eligibility first.** Even when a tool result appends an update notice, inspect `status.update` (`available`, `state`, `blocked_by`, `error_code` and `hint`) before recommending or offering `update`. Do not offer an update unless `available` is true and `state` is `idle`. Wait if `state` is `downloading`, `installing` or `waiting_for_confirmation`. Defer `update_agents_off` (owner updates in DroidPod) and `update_not_official` (non-official build) to the owner without offering `update`, and respect `update_declined` or `update_cancelled` without retrying unasked.
2. **Recommend and ask for approval.** Once `status.update` confirms `available` is true, `state` is `idle`, and no owner-only blocker or declined/cancelled failure applies, briefly recommend updating at the end of your reply, share `release_url` when present, and offer to run `update` once the user approves. Never call `update` without user approval. For `update_permission_missing`, ask the owner to tap **Settings → Updates → Allow** on the phone and grant Android’s install permission first.
3. **Release and run `update`.** Finish and release active phone or browser work (`release`) first, then call `update` with no arguments. DroidPod checks GitHub and starts a verified official update if available. On Android 9–11, `waiting_for_confirmation` requires confirmation on the phone; the connection may drop before the confirmation returns.
4. **Reconnect and verify.** Allow about a minute for restart, reconnect, and check `status.update.current`, `state` and `error_code`. Never blindly repeat `update` or confirmation.
5. **Refresh guides and local skill.** After the version changes, refresh `tools/list`, `help` or `droidpod://guide` for updated capabilities. If a local `droidpod/SKILL.md` is installed (compare its `metadata.version` against `status.update.current`), ask the owner before updating the local `SKILL.md` and `references/` copies to match the new release.

## Connection diagnostics

1. Leave pairing and the Tailscale node intact. Before restarting, ask the owner to open **Settings → Network → Connection diagnostics** in DroidPod.
2. Retry `status` once and note the UTC attempt time. For Public Funnel, ask the owner to run **Check Public Funnel** if available. This checks reachability from the phone. **Partial Funnel outage** means some Tailscale ingress servers failed while the phone answered through others: retry later instead of restarting or pairing again. For Tailnet Only, verify the phone and calling environment are connected to the tailnet. Keep it private.
3. Compare the last request in the report with the attempt time. Ask the owner to review the report, tap **Copy diagnostics** and share only the details they choose. Never share credentials, raw logs or screenshots of DroidPod.
