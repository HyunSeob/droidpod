# DroidPod Browser Spaces

**Product brief & implementation plan · 2026-12-31**

Replace DroidPod 1.0's single-task browser lease with **Browser Spaces**—an `ego-browser`-inspired workspace model where the phone owner and multiple concurrent agents share one signed-in Chromium profile while working simultaneously in isolated Spaces.

## Why change 1.0

In DroidPod 1.0, `BrowserSessionManager` and `tsfunnel/browser.go` enforce one active browser task globally:

- A second client—or a second parallel subagent on the same OAuth client—receives `busy` until the active task is released or idles out after 10 minutes.
- Owner solo browsing in `BrowserActivity` or retained `owner_tabs` blocks agents from starting a browser task.
- `BrowserSessionManager` holds one global `ops` lock across slow operations (`goto`, `wait`), serializing all page work.
- Taking control of a browser task freezes the entire browser and the physical phone target.

## Design goals & product decisions

1. **Ego-style Space model with a clean MCP contract (`space_id` / `useOrCreateSpace`).**
   Replace `task_id` with `space_id` across MCP tools, script runtime, and local browser RPCs. Add client-scoped named Spaces (`browser.useOrCreateSpace(name)` and `browser.listSpaces()`).
2. **Full parallelism (ego-style).**
   - Multiple distinct OAuth clients can run browser Spaces concurrently.
   - A single OAuth client can run multiple Spaces concurrently (for parallel subagents or separate workflows on one MCP connection).
   - Owner browsing in the built-in **Personal Space** and owner **Take Control** of Space A do **not** block Space B or the physical phone target.
3. **Shared profile, isolated Spaces.**
   All Spaces (Personal + every Agent Space) share the active Chromium profile (`managed-<gen>`) so saved logins and cookies persist across Spaces. Tabs, page labels (`p1`, `p2`, …), active page, snapshot refs (`@1`, `@2`, …), popups, idle expiry, and control state are strictly per-Space.
4. **Preserve DroidPod's core safety boundaries.**
   - **Pause** and **Revoke All** remain immediate global kill switches across all Spaces.
   - Single-client **Revoke** immediately terminates all Spaces owned by that client.
   - Agents can never unilaterally take control back from the owner after a handoff—explicit owner **Return** or **End space** is still required per Space.
   - Cross-client isolation: Client A can never see, name, list, inspect, or close Client B's Spaces or the owner's Personal Space.

---

## Core concepts

### 1. Space kinds

| Kind | Identifier | Owner / visibility | Surface & lifetime |
| --- | --- | --- | --- |
| **Personal Space** | Reserved `personal` (never exposed to MCP) | Phone owner only (`BrowserActivity`, `/take`) | Uses native Android surface locally (Autofill, keyboard, full browsing). Never idle-expires while tabs exist. Never blocks Agent Spaces. |
| **Agent Space** | Opaque `s<random>` (optional client-scoped `name`) | Originating OAuth `client_id` + Phone owner | Off-screen rendering by default (`mobile` 390×844 or `desktop` 1440×900); native surface only for owner-opened `New tab` during local Take Control. 10-minute idle expiry when `ready` and no run is active. |

### 2. Per-Space state machine

Each Agent Space owns an independent `State`:

- `ready` — owned by its originating client; accepts scripts, snapshots, screenshots, and `request_control`.
- `waiting_for_owner` — agent called `request_control` for this Space; agent operations on this Space fail with `owner_control` until the owner claims, declines, or the invitation expires.
- `owner_active` — owner holds control of this Space (local in `BrowserActivity` or remote via `/take`). Agent operations on this Space fail with `owner_control`.
- `owner_disconnected` — remote owner viewer dropped; hold remains in place until the owner reconnects, returns, or ends this Space.
- `owner_tabs` — agent called `release`, and owner-opened tabs remain in this Space for owner disposition. Agent access to this Space is ended (`space_lost`); other Spaces are unaffected.

When a Space has no remaining tabs and is released or ended, it is removed from the active Space map.

The Personal Space is always owned by the owner and does not participate in agent handoff states.

### 3. Security trade-offs (explicitly documented)

- **Shared profile under parallel execution:** Because all Spaces share one Chromium profile and `page.evaluate()` / `page.cdp()` remain enabled, an agent running concurrently in Space B can read cookies of the shared profile while the owner signs in to Space A or browses in Personal Space.
  - This matches the known v1.0 `evaluate`/`cdp` trust boundary (pairing a client means trusting it with sites signed in to this managed browser).
  - Update `AGENTS.md` (#16), `docs/security.md`, and the Take Control confirmation UI to state this clearly, and keep **Pause** one tap away whenever the owner wants complete silence across all Spaces.
- **Decoupling browser Take Control from the phone lease:** Taking control of a Browser Space no longer calls `TakeControl.holdForBrowser(...)` to block the physical `phone` target or notification webhooks. Physical phone Take Control remains governed by `TakeControl`. Local clipboard reads (`page.paste`, `phone.clipboard`) remain protected whenever `BrowserActivity` is foregrounded.
- **Metadata-only logging:** Space `name` is agent-supplied text. Never write Space names, URLs, titles, or page content into Android `Log`, Go logs, or the on-device `activity.go` log. Enforce strict name validation (1–64 Unicode code points, single-line printable text, no control chars, no URL schemes like `http://` / `https://`).

---

## MCP & TypeScript API contract

This is a deliberate breaking update to the browser surface (replace `task_id` with `space_id` and add Space primitives). Bump `scriptAPIVersion` (e.g., `"2.0"`) and update `contract/` fixtures, `tsfunnel/mcp_tools.go`, `tsfunnel/mcp_validate.go`, `tsfunnel/script_api_registry.go`, `tsfunnel/guides/`, and `docs/`.

### 1. MCP tools (`tsfunnel/mcp_tools.go`)

All 9 tool names stay unchanged:

| Tool | Browser arguments | Behavior |
| --- | --- | --- |
| `run` | `target: "browser" \| "both"`, optional `space_id`, `code` / `name`, `args`, `timeout_ms` | Runs checked TypeScript. If `space_id` is supplied, the run binds to that Space upfront (fails with `busy` if another script is already running in *that* Space, or `space_lost` if missing/wrong client). If `space_id` is omitted, the script starts unbound and binds on the first `browser.useOrCreateSpace(...)`, `browser.useSpace(...)`, or `browser.open(...)`. |
| `status` | *(none)* | Returns `browser: { available, reason?, max_spaces, active_spaces_count, spaces: SpaceSummary[] }`. `spaces` includes **only** the calling client's live Spaces. `active_spaces_count` is a count only (no cross-client metadata). |
| `screenshot` | `target: "browser"`, `space_id`, `page` | Captures `page` inside `space_id` if owned by caller and not in owner control. |
| `request_control` | `target: "browser"`, `space_id`, `page` | Moves only `space_id` into `waiting_for_owner` and returns a `/take?req=...` owner link bound to `(client_id, space_id, page, auth_gen)`. |
| `release` | `target: "browser"`, `space_id` | Ends only `space_id` (cancels its unclaimed invitation, closes its agent/site tabs; transitions to `owner_tabs` if owner-opened tabs remain). Never affects sibling Spaces of the same client. |

### 2. Script runtime (`browser` namespace)

```ts
type SpaceId = string // pattern ^s[a-z0-9]{1,32}$
type PageLabel = `p${number}`

interface SpaceSummary {
  readonly space_id: SpaceId
  readonly name?: string
  readonly state: "ready" | "waiting_for_owner" | "owner_active" | "owner_disconnected"
  readonly busy: boolean
  readonly tabs: readonly Tab[]
  readonly tab_count?: number
  readonly page?: PageLabel
  readonly returnedPage?: PageLabel
  readonly snapshot_required?: boolean
}

interface Browser {
  /** List this client's live Spaces. Read-only; allowed before or after binding a Space. */
  listSpaces(): readonly SpaceSummary[]

  /**
   * Atomically reuse this client's live Space with `name`, or create a new one.
   * Binds this run to that Space. Fails with `busy` if another script is currently
   * running in that Space, or `space_limit` if the device Space cap is reached.
   */
  useOrCreateSpace(name: string): SpaceSummary

  /** Bind this run to an existing Space of this client by ID. */
  useSpace(spaceId: SpaceId): SpaceSummary

  /** Rename the currently bound Space (must be unique among this client's live Spaces). */
  renameSpace(name: string): void

  /** Open a new tab in the bound Space (or create an unnamed Space if unbound). */
  open(url: string, options?: { mode?: "desktop" | "mobile" }): Page
  tabs(): readonly Tab[]
  page(label: PageLabel): Page
}
```

#### Binding rules inside a single `run`

- **Single-Space binding per `run`:** Once a `run` binds to a `space_id` (via the `run.space_id` argument, `useOrCreateSpace`, `useSpace`, or `open`), calling `useOrCreateSpace` / `useSpace` targeting a *different* Space in the same `run` fails with `invalid_state` (`"Run is already bound to another space."`). Calling it with the *same* Space is an idempotent no-op.
  - Why: prevents A↔B lock-ordering deadlocks inside one script, keeps `run`'s return envelope clean (`{ result, space_id, space }`), and keeps `browser_touch` bound to one immutable `space_id`.
  - Parallel subagents each make their own `run` calls with different `name` / `space_id` and execute concurrently.
- **Ego workflow comparison:**
  - `useOrCreateTaskSpace(name)` → `browser.useOrCreateSpace(name)`
  - `listTaskSpaces()` → `browser.listSpaces()`
  - `handOffTaskSpace()` → exit script and call MCP `request_control({ target: "browser", space_id, page })`
  - `takeOverTaskSpace()` → owner explicitly taps **Return**, then agent checks `status` / `listSpaces()` and resumes with `run({ target: "browser", space_id, ... })` (never unilateral grab-back).

### 3. `run` result envelope

When a run bound a browser Space, return:

```json
{
  "result": "...",
  "space_id": "s9f2k1",
  "space": {
    "space_id": "s9f2k1",
    "name": "order-check",
    "state": "ready",
    "tabs": [{"label": "p1", "openedBy": "agent"}],
    "newPages": [],
    "page": "p1"
  }
}
```

### 4. Error codes

- Replace `task_lost` with `space_lost`.
- Add `space_limit` (when active Agent Spaces hit `MAX_SPACES`).
- Add `space_name_taken` (if `renameSpace` collides with another live Space of the same client).
- Keep `busy` (same Space already running a script, or all live renderers are actively pinned mid-operation), `owner_control` (this Space is awaiting/held by the owner), `snapshot_required`, `stale_ref`, `owner_tab`, `page_closed`, `protected_ui`, `sensitive_field`.

---

## Concurrency & resource architecture

### 1. Android `BrowserSessionManager`

#### Data structures
- `final Map<String, BrowserSpace> spaces = new LinkedHashMap<>()` (agent Spaces keyed by `space_id`).
- `final BrowserSpace personalSpace` (always-present owner Personal Space).
- Each `BrowserSpace` holds:
  - `final String id`, `final String clientId`, `String name` (mutable via `renameSpace`)
  - `final ReentrantLock spaceOps = new ReentrantLock(true)` — serializes operations *within* this Space only.
  - `State state`, `long epoch`, `long takeover`, `String viewer`, `String prepareToken`, `boolean fresh`, `long lastActivity`, `boolean timerPending`
  - `LinkedHashMap<String, Page> tabs`, `Page active`, `Page viewed`, `long nextPageSeq`, `long nextRefSeq`, `Map<String, Ref> refs`, `long tabsVersion`
  - `List<String> newPages`, `int blockedPopups`, popup burst tracking

#### Locking discipline (deadlock-free)
Three tiers, strict acquisition order:
1. **`space.spaceOps`** (per-Space lock, held across the Space's operation, including `goto`/`wait`). Never acquire two spaces' `spaceOps` locks simultaneously.
2. **`poolLock`** (renderer allocation / eviction / profile lifecycle). Acquired only when creating, waking, sleeping, or closing a live `Tab`, and **released before** waiting on page load/JS/DOM I/O.
3. **`synchronized (this)`** (short state monitor). Protects in-memory maps, `state`, `epoch`, `live` set, `historyBytes`, `saved`. **Never** held across any `ManagedBrowserEngine` call.

#### Shared live renderer pool (`MAX_LIVE_TABS`)
- Keep `MAX_LIVE_TABS = 4` as the default (matches verified Android memory budget on POCO X3 Pro; keep constructor injectable for tests and future RAM-based tuning).
- `MAX_SPACES = 16` concurrent Agent Spaces, `MAX_TABS = 10_000` global across all Spaces, `MAX_NAV_BYTES = 8 MiB` global navigation state budget.
- **Pinning:** A live tab is pinned (ineligible for eviction) while:
  - it is currently displayed in foreground `BrowserActivity` or an active `/take` viewer, OR
  - `page.executing > 0` (an in-flight operation is currently running on that tab), OR
  - it is the tab being opened or woken.
- **Eviction:** When `live.size() >= liveLimit` during `ensureLive(page)`:
  1. Prefer evicting LRU unpinned inactive tabs outside active opener chains (first from other idle Spaces, then same Space).
  2. Next, unpinned distant openers.
  3. Before evicting a victim tab, flush cookies and serialize navigation state (up to 64 KiB/tab) while holding `poolLock`, then close the victim's renderer (`victim.tab = null`, `refs` invalidated, label/opener/warning/mode preserved).
  4. If **all** `liveLimit` renderers are currently pinned (e.g., 4 Spaces simultaneously executing `goto` + 1 displayed tab), wait up to a bounded slice (`min(2000ms, remainingDeadline)`) on a condition signaled whenever any operation releases `executing` or closes a tab; if still full, throw `busy("All browser renderers are in use.")` with `outcome: "not_sent"`.
- **Global operations (`Pause`, `Revoke All`, `Stop all`, `Clear profile`, `disable`):**
  - Bump global `globalEpoch` (and every Space's `epoch`) under `synchronized (this)` so every in-flight `Op.check()` aborts immediately without waiting for any `spaceOps`.
  - `Clear profile` requires all Spaces (including Personal) to be ended first, or explicitly closes all Spaces on owner confirmation.

#### Persisted state across restarts (`Saved`)
- Tabs never survive an Android process restart; only the profile generation (`managed-<gen>`) persists.
- Because Take Control is per-Space and tabs are gone after restart, a process crash no longer leaves a global stuck `locked` state blocking all Spaces—existing site data persists cleanly and fresh Spaces start immediately. (Keep `Saved(generation, used)` and remove the global browser `locked` flag, or preserve a restart notice only if needed.)

### 2. Go `tsfunnel/browser.go`

Replace the single `browserCoordinator.active` / `task` with per-Space tracking:

```go
type browserCoordinator struct {
    mu       sync.Mutex
    revision uint64
    spaces   map[string]*browserSpaceState // space_id -> state
    runs     map[string]*browserRun        // space_id -> active run (at most 1 per space)
    byName   map[clientSpaceKey]string     // (client_id, name) -> space_id
}
```

- **Bound `run` (with `space_id`):** reserves `runs[space_id]` immediately. Other Spaces are completely unblocked.
- **Unbound `run` (without `space_id`):** starts with `run.spaceID == ""`. When the script calls `browser.useOrCreateSpace(name)`, `browser.useSpace(id)`, or `browser.open(url)`:
  - Calls Android (`browser_space_use_or_create` / `browser_open`) or looks up `spaces`, atomically reserves `runs[space_id]` under `mu` (checking no concurrent run already owns `space_id`), and starts `keepBrowserAlive(space_id)`.
  - If two concurrent unbound runs race on `useOrCreateSpace("foo")` for the same client, Go serializes the reservation on `(client_id, "foo")`: one wins and binds, the second gets `busy` cleanly before mutating any page.
- **Revocation & cleanup:**
  - `interrupt(client)` removes/cancels only that client's `runs` and `spaces` (or all when `client == ""`).
  - `/control/browser-ended` carries `space_id` (or `"*"` for global Stop/Clear) and evicts only that Space from Go's cache.

---

## Android RPC protocol (`android-app/BROWSER_RPC.md`)

All `browser_*` actions stay on the sealed loopback link (`127.0.0.1:18787`), updated from `task_id` to `space_id`:

### Agent actions
- `browser_status` → `{ available, reason?, max_spaces, active_spaces_count, spaces: [SpaceSummary...] }` (filtered to `caller_id`).
- `browser_space_list` → `{ spaces: [SpaceSummary...] }` (filtered to `caller_id`).
- `browser_space_use_or_create` (`name`) → `{ space: SpaceSummary, created: boolean }`.
- `browser_space_rename` (`space_id`, `name`) → `{ space: SpaceSummary }`.
- `browser_open` (`url`, `mode?`, `space_id?`) → `{ page, space }`. (Creates an unnamed Space if `space_id` is omitted.)
- `browser_touch`, `browser_tabs`, `browser_goto`, `browser_back`, `browser_reload`, `browser_close`, `browser_resize`, `browser_snapshot`, `browser_find`, `browser_read_field`, `browser_click`, `browser_paste`, `browser_press`, `browser_scroll`, `browser_wait`, `browser_screenshot`, `browser_evaluate`, `browser_cdp`, `browser_release`, `browser_invite`: all take `space_id` instead of `task_id` and return `space` summary instead of `task`.

### Owner actions (empty `caller_id`)
- `browser_owner_status` (`space_id?`) → returns:
  - `available`, `reason?`, `used`
  - `spaces`: list of all active Spaces (Personal + all Agent Spaces) with `space_id`, `kind` (`"personal" | "agent"`), `name`, `client_id`, `state`, `tab_count`, `active_origin?`, `waiting`, `local`
  - Plus detailed status (`tabs`, `page`, `origin`, `prepare_token`, `takeover`) for the selected `space_id` (if supplied).
- `browser_owner_invite` (`space_id`, `page?`)
- `browser_invite_end` (`space_id`)
- `browser_owner_begin` (`session`, `space_id`, `page?`, `prepare_token?`)
- `browser_owner_frame` (`session`, `space_id`, `after?`, `wait_ms?`)
- `browser_owner_tabs` (`session`, `space_id`, `offset?`)
- `browser_owner_input` (`session`, `space_id`, `page`, `document`, `seq`, `kind`, …)
- `browser_owner_tab` (`session`, `space_id`, `op`, …)
- `browser_owner_disconnect` (`session`, `space_id`, `takeover?`)
- `browser_owner_return` (`session`, `space_id`, `page`, `takeover?`)
- `browser_owner_end` (`session?`, `space_id`, `takeover?`) — ends one Space (or `space_id: "*"` from Settings → Stop all).
- `browser_revoke` (`client_id?`) — detaches/ends all Spaces of that client (or all Agent Spaces when omitted; Personal Space preserved unless Clear site data).

---

## Owner UI experience

### 1. Local Android `BrowserActivity` & `BrowserPipOverlay`

- **Space Switcher (top chip + bottom sheet / tabs drawer):**
  - Displays a compact Space pill in the toolbar (`Personal` or `<Client> · <Space name>` + status dot + tab count).
  - Tapping the Space pill opens the Space & Tab sheet:
    - **Personal** pinned at the top (always selectable; opens/resumes native-surface browsing immediately).
    - **Agent Spaces** listed below, sorted by: `waiting_for_owner` (amber) → `owner_active` (blue) → `ready` (green) → `owner_tabs` (gray).
    - Each Agent Space row shows client name, space name (or short ID), tab count, status, and a quick **End** action.
- **Watching vs Controlling an Agent Space locally:**
  - Selecting a `ready` Agent Space shows its active tab in **read-only Watch mode** (off-screen canvas stream) while the agent continues working live.
  - Tapping **Take control** claims *only* that Space; other Spaces keep running in the background. Inside a controlled Space, **New tab** opens a native surface tab (for Autofill/passwords) just like v1.0, and **Return** converts native tabs back to off-screen and hands that Space back to its agent.
  - Switching away to **Personal** while holding an Agent Space keeps that Agent Space's hold intact (visible as a blue badge in the switcher) so the owner can check something in Personal and return to the held Agent Space cleanly.
- **`BrowserPipOverlay` (Floating preview):**
  - Follows the most recently active Agent Space (or prioritizes a `waiting_for_owner` Space).
  - Shows a tiny Space label/dot in the preview chrome; tapping opens `BrowserActivity` directly to that Space.
  - Automatically hides when `BrowserActivity` is foregrounded or over protected apps, as in v1.0.

### 2. Remote `/take` Web Viewer (`tsfunnel/take_browser.go`, `take.html`, `take.js`)

- **Invitation link (`/take?req=...`):**
  - Resolves `(client, space_id, page)` directly on the server.
  - Gate shows client name, Space name (sanitized `<bdi>`), and site origin. Claiming opens the viewer bound to that `space_id`.
- **Direct `/take` entry (no `req`):**
  - Gate lists Phone Take Control + **Browser Spaces** (each active Agent Space with client, space name, state badge, origin, and Personal Space).
  - Owner picks any Space to take control of (or end).
- **Viewer toolbar:**
  - Shows current Space badge/switcher dropdown alongside site origin, tabs, **Return to `<client>`**, and **End space**.
  - Switching Spaces in `/take` disconnects cleanly from Space A (or prompts Return/Keep Held) and opens Space B.

---

## Phased implementation plan

Each phase leaves the tree green and verifiable before moving on.

### Phase 1 — Android Multi-Space Core (`BrowserSessionManager`, `BrowserRpc`, `TakeControl`)
- Refactor `BrowserSessionManager` from single-task fields into `BrowserSpace` instances (`personalSpace` + `spaces` map), per-Space `spaceOps` lock, `poolLock`, and cross-Space LRU renderer eviction with `executing` pinning.
- Remove `TakeControl.holdForBrowser` coupling from browser Space transitions (keep `TakeControl.freeze` → `BrowserRpc.freeze` for Pause/Revoke All).
- Update `BrowserRpc` dispatch for `space_id` actions (`browser_space_list`, `browser_space_use_or_create`, `browser_space_rename`, updated `browser_*` actions, per-Space owner actions).
- Update `android-app/BROWSER_RPC.md`.
- **Verification:** Expand `BrowserSessionManagerTest` and `BrowserRpcTest` for concurrent Spaces, renderer pool eviction/pinning under 4-renderer contention, per-Space Take Control isolation, cross-client rejection, Pause/Revoke isolation. Run `./android-app/test.sh` and `./android-app/test-robolectric.sh`.

### Phase 2 — Go Multi-Space Coordinator & MCP/Script API (`tsfunnel/`)
- Refactor `browserCoordinator` in `tsfunnel/browser.go` to per-Space maps (`spaces`, `runs`, `byName`) supporting true parallel runs across different Spaces and serialized runs within one Space.
- Update `mcp_tools.go`, `mcp_conditions.go`, `mcp_validate.go`, `script_api_registry.go`, `script_engine.go`, `mcp.go`, `browser_rpc.go`:
  - Replace `task_id` → `space_id`, `task_lost` → `space_lost`, add `space_limit` / `space_name_taken`.
  - Add `browser.listSpaces()`, `browser.useOrCreateSpace(name)`, `browser.useSpace(spaceId)`, `browser.renameSpace(name)`.
  - Update `status` response schema and `run` response envelope.
  - Ensure `activity.go` records new error codes (`space_lost`, `space_limit`, `space_name_taken`) and never logs space names.
- Update `contract/` fixtures and validation tests.
- **Verification:** Add parallel goroutine race tests in `tsfunnel/browser_test.go`, contract validation in `tsfunnel/contract_test.go` and `tsfunnel/mcp_validate_test.go`. Run `cd tsfunnel && go vet ./... && go test -race ./...`.

### Phase 3 — Remote `/take` Multi-Space Viewer (`tsfunnel/take_browser.go`, `assets/take.*`)
- Bind invitations, viewer sessions, streams, and inputs to `space_id` (allowing multiple pending invitations for different Spaces simultaneously).
- Update `/take` gate and toolbar (`take.html`, `take.js`, `take.css`, `tsfunnel/i18n/*.json`) with the Space picker, Space badge, and per-Space Return/End controls.
- **Verification:** Update `tsfunnel/take_view.test.mjs`, `tsfunnel/take_test.go`, `tsfunnel/owner_web_test.go`. Run `node --test tsfunnel/*.test.mjs`, `go test -race ./...`, and `python3 scripts/check-i18n.py`.

### Phase 4 — Local Android `BrowserActivity` & `BrowserPipOverlay` Space Switcher
- Update `BrowserDisplay.java` and `BrowserActivity.java` with the Space switcher (Personal Space + Agent Spaces list, live status dots, read-only Watch, per-Space Take Control / Return / End, seamless switching back to Personal).
- Update `BrowserPipOverlay.java` to track active/requesting Agent Spaces and open the right Space on tap.
- Update `MainActivity.java` browser glance/status card (e.g., show active Space count + Stop all) and `android-app/res/values*/strings.xml`.
- **Verification:** Update `BrowserActivityTest`, `BrowserPipOverlayTest`, Robolectric golden tests. Run `./android-app/test-robolectric.sh` and `python3 scripts/check-i18n.py`.

### Phase 5 — Docs, Guides, Security & On-Device Verification
- Update `AGENTS.md` (#16), `docs/tools.md`, `docs/security.md`, `docs/take-control.md`, `docs/scripts.md`, `tsfunnel/guides/browser.md`, `tsfunnel/guides/migration.md`, `SKILL.md`.
- Build release APK (`./android-app/build.sh` + `scripts/check-apk.py`) and verify on a real Android device:
  1. Two parallel agents (same client and two distinct clients) run `browser.useOrCreateSpace(...)` simultaneously while the owner browses in Personal Space.
  2. Space A requests control and owner signs in via `/take` (or locally) while Space B continues navigating and snapshotting uninterrupted.
  3. 5+ tabs across 3+ Spaces exercise 4-renderer LRU sleep/wake cleanly without deadlocks or corrupt refs.
  4. Pause, single-client Revoke, and Revoke All terminate the expected Spaces immediately.
