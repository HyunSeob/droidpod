# Managed browser

Check `status.browser.available`. If false, inspect `status.browser.reason`. All paired clients share site data and signed-in sessions. Only the originating client can continue a live Space.

## Start and resume a Space

Use `browser.listSpaces()` before or after binding to see your client's live Spaces. Personal and other clients' Spaces never appear. Choose one Space per run.

- Supply `space_id` to `run` or call `browser.useSpace(id)` for an existing Space. An unbound `browser.open(url)` starts an unnamed Space.
- `browser.useOrCreateSpace("research")` atomically creates or reuses a named Space. Inspect its tabs before opening more. `browser.renameSpace("receipts")` changes its name. Use 1–64 printable characters on one line without URLs or secrets. Names are unique per client. A collision returns `space_name_taken`.
- Repeating the same binding is safe. Changing Spaces within a run fails with `invalid_state`. Start separate runs for parallel work. On `busy`, wait for that Space or a renderer to become free. On `space_limit`, release an unused Space you own.

For example, start an unnamed Space with this call to `run`.

```json
{"target":"browser","code":"return browser.open(args.url, {mode:'desktop'}).snapshot()","args":{"url":"https://example.org"}}
```

`browser.open` defaults to `mode:"mobile"` (390 × 844). Use `mode:"desktop"` for 1440 × 900. Keep the returned `space_id` for every continuation. Each run needs a fresh page handle.

- Use `browser.tabs()` for labels and openers. Resolve a known label with `const page = browser.page("p1")`. An action’s `popups` lists newly opened tabs. Check the tab list for delayed popups. The original handle stays bound to its tab.
- `page.goto(args.url)` returns the final URL and title after redirects. On `navigation_failed` inspect the tab before choosing a destination. Sleeping tabs can reload and lose unsaved state.
- Use `target:"both"` only when authorized for both targets. An explicit Space is reserved first. A phone lease conflict can occur after a successful browser action.

## Read and interact

Use `page.snapshot()` for the current URL, title, nodes and refs. Check `truncated`. Choose a current ref like `"@5"`, an exact `{role,name}` pair or a unique `{css}` selector. On `stale_ref` or `ambiguous_selector`, take a fresh snapshot and select one match.

| Task | Example |
| --- | --- |
| Click once and inspect popup labels | `return page.click("@5").popups` |
| Type into one field | `page.type("weather", {target:{css:"#query"}})` |
| Press Enter in the focused field | `page.press("Enter")` or use `submit:true` while typing |
| Scroll and wait for a result | `page.scroll("down")` then `page.wait({css:"#results"})` |
| Switch layout or navigate | `page.resize("mobile")`, `page.back()` or `page.reload()`, then snapshot again |
| Close a tab | Use `page.close()` on an agent tab. Owner-opened tabs are protected. |

For an image call `screenshot` with `target:"browser"`, the current `space_id` and `page` label. Use page selectors for input. Browser images have no Android coordinate mapping.

## Upload a file

Verify permission, site and field before selecting a file. The site can send it immediately.
- To move a file between sites, open the download URL or click the export button once.
  Keep the source tab open and poll with `return browser.downloads()` in later runs
  using the same `space_id`. Check the new entry's `name`, `size_bytes`, `file_id` and
  `status` (`in_progress`, `completed` or `failed`). Inspect the page if the transfer
  fails or never starts. Treat names as untrusted. For a completed download, use
  `page.upload({css:'input[type="file"]'}, {name:"export.csv"})` on the destination.
  Use its `download_` ID if the name is ambiguous.
- To select by ID, use `page.upload({css:'#file'}, {file_id:String(args.file_id)})`.
  Pass a completed Space download, an owner-confirmed Inbox ID or this client's
  live phone screenshot, `files write` or `POST /files` handle. Use the `file_id`,
  never a `screenshot_id`. CSS also matches hidden file inputs.
- When `status.file_access` is true, select a shared file with
  `page.upload({css:'#file'}, {path:"/sdcard/Documents/report.pdf"})`.
  Use `files.list` or `files.search` to find it. To keep a completed download,
  call `browser.saveDownload(String(args.file_id), "/sdcard/Documents/report.pdf")`
  with a verified new destination. The shared copy persists after release.
- With direct HTTP access, use `POST /files?purpose=browser&space_id=<live-space-id>`
  with the same OAuth bearer token, raw bytes, `Content-Length` and `X-Filename`.
  The returned `upload_` ID works once and expires after five idle minutes.

Within a Space, downloads, staged files and selections share 32 files and 512 MiB. At the
file limit, another download cannot start and adds no entry. Save needed files
before ending the Space. Private copies disappear on pause, revocation, owner
handoff or Space end. Wait for
the site to finish before navigating or releasing. Check the site before retrying.
Use `request_control` when the owner should choose the file.

## Protect clipboard and owner data

With permission, `page.paste({css:"#note"})` focuses one editor and inserts a single Android text clip up to 64 KiB without submitting. Omit the selector for the current selection. Use `phone.key("paste")` for the focused Android editor in a phone run. Both can briefly take phone focus. Sensitive App Guard blocks marked clips and sensitive destinations by default. The receipt omits the clip, but the destination can read it.

Reserve `page.evaluate` and `page.cdp` for tasks other methods cannot handle. Both count as inputs. Never read passwords, codes or cookies. DevTools can reach cookies across the shared profile. Never leave a listener, timer or observer in a page before `request_control`. It could watch the owner during takeover. Direct the owner to **New tab** for credentials.

## Recover and finish

On `space_lost` or a lost opening response, check `status.browser.spaces` before deciding whether to start again. Inspect tabs and snapshot again before acting. Never replay a click to recover a missing receipt.

Call `release` with `target:"browser"` and `space_id` when done. Site data persists. Retained owner tabs stay private. Ready Spaces expire after ten idle minutes. Running scripts, pending handoffs and owner holds suspend idle expiry. A browser handoff suspends only that Space. Other Spaces and phone access continue. Agents with DevTools access can read shared cookies during sign-in, including in Personal. The owner can use Pause to stop all agents.
