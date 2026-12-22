# DroidPod Browser

**Product brief · 2026-12-22 · Proposed for [DroidPod 1.0](droidpod-1.0.md)**

**Release decision.** The first release requires [Remote Take Control](take-control.md), a shared DroidPod feature. This brief specifies its behavior for a managed browser profile. A user away from home must be able to finish a manual step in the agent's existing tab from their personal phone. If that requires walking back to the Android device during a normal paired session, the feature is not ready to ship.

The browser lab demonstrates parts of the engine. The existing [Take Control viewer](../docs/setup.md#take-control) operates the physical phone. Browser integration still needs a separate source of frames and input, a persistent profile and a browser namespace in the shared script runtime.

## The experience to ship

An owner has left a spare Android phone plugged in at home. They use Pickle on an iPhone and ask it to check the delivery status of their latest order. Pickle reaches a sign-in page.

1. **Pickle stops.** It tells the owner “Sign in to continue” and offers one **Open DroidPod Browser** link. It never asks for a password, code or screenshot in chat.
2. **The owner opens the link in Safari.** After verifying the owner session, DroidPod identifies the requesting client and the actual site origin. It explains what Pickle can see after control returns. Opening a link or generating a chat preview grants no access.
3. **The owner taps Take Control.** They see the existing Chromium tab, including its current form and scroll position. They can zoom, scroll, tap and type with their own keyboard. The Android display stays off. Pickle cannot see the stream, typed text or page state.
4. **The owner finishes the manual step.** The toolbar shows the current site origin, who has control, connection status, **Return to Pickle** and **End task**. A site cannot draw over this toolbar. If the origin changes, the toolbar changes with it.
5. **The owner chooses what happens next.** Returning lets the named client read and operate the signed-in page. Ending closes the task and keeps that profile unavailable to agents until the owner explicitly authorizes reuse or clears it. Closing Safari or losing connectivity leaves the agent blocked.
6. **Pickle resumes from fresh state.** It reads a new snapshot of the same tab and reports the delivery status. If the client cannot wait in the background, the owner can say “Continue” in chat. That message alone cannot return control.

The successful path needs one DroidPod APK, an ordinary browser on the owner's device and the existing DroidPod HTTPS endpoint. No companion installation, PC, ADB, new account or additional relay service is required.

## What ships

| Area | First-release requirement |
| --- | --- |
| Browser | One DroidPod-managed Chromium browser. Desktop at 1440 × 900 and mobile at 390 × 844. Choose the preset before navigation. Zooming the viewer preserves the tab's layout. |
| Session | One active client and one browser task at a time, up to three tabs including popups. Bind the persistent profile to the explicitly authorized client. Never silently transfer it to another client. Give the owner a way to clear site data. |
| Automation | Navigate, go back, reload, inspect a compact snapshot, target by reference, role and name or CSS selector, click, type, scroll, wait for a condition, switch tabs and capture a browser frame. Reject ambiguous or stale targets. |
| Owner control | Remote live view of one tab, touch and text input including Korean composition, zoom, popup switching within the task, reconnect, explicit return and end. The owner can initiate a takeover from their authenticated owner page even if Pickle did not request help. |
| Android app | Enable or disable the feature, show active control and allow the owner to stop it. Preserve Pause and Revoke All. Start the engine on demand. Existing Android browsers retain ordinary accessibility support. |
| Runtime | Keep browser work independent of the physical screen lease. A browser action must never tap the foreground Android app, wake the phone or dismiss the keyguard. Report interruptions honestly. |

**Outside this release.** A full Android browser UI, multiple simultaneous agents, a profile chooser, bookmarks, history UI, extensions, uploads, downloads, arbitrary viewport sizes, raw CDP and arbitrary page JavaScript exposed to agents. Device-bound biometric, passkey, app-switch and payment prompts may require local action. Explain that limitation and offer **End task**.

## Pairing and access away from home

Use the existing [Pickle Device Flow](../docs/agent-setup.md) and [owner sign-in](../docs/setup.md#take-control). Consent forms issue an owner session only when the user selects **Remember this browser**. Direct sign-in on `/take` with a pairing code or passkey starts a session of up to 30 days. Show that duration before sign-in. Encourage setup and a test sign-in from Safari before the owner leaves the phone at home.

There are three independent kinds of access.

| Access | What it allows |
| --- | --- |
| Pickle's MCP authorization | The explicitly granted browser actions for its task. Existing phone grants do not automatically grant browser access. |
| DroidPod owner session | The owner may claim or end a pending task after confirmation. The current [owner session lifetime](../tsfunnel/script_policy.go) is up to 30 days. |
| Website login inside Chromium | Website state stays in the Android browser profile. Safari displays pixels and sends input. It never receives the site's cookies or runs the site's HTML. |

If an in-app browser lacks the owner cookie, offer **Open in Safari** or copy the link to the previously paired browser. Allow a same-origin continuation for a valid strict cookie after a cross-site link. If the owner session has expired, use a previously registered passkey or the private pairing-code flow. An owner without either option may have to wait until they are home. Never substitute an agent token, a chat code or possession of the link. Tailnet Only requires the owner's browser and the agent to have a route to the device.

## Who can see and do what

The server owns the state. One handoff covers every tab and popup sharing the task's profile. Only one owner connection may send input. The owner views one selected tab at a time.

| State | Agent access | Owner action or transition |
| --- | --- | --- |
| Agent active | Authorized browser operations | Agent requests help or owner requests takeover. Suspend operations on this browser task immediately. A pending invitation leaves the phone available. |
| Waiting for owner | Browser task status only | On confirmation block agents globally, cancel and drain existing work. Require an authenticated confirmation before sending any frames. An expired or declined invitation closes the task without granting any new access. |
| Owner active | Status only | Owner sees the live tab. Explicit return closes the viewer and permits a new agent snapshot. End closes the task. |
| Disconnected | Status only | Freeze input and discard queued frames. Reauthenticate and explicitly reconnect to the same live tab, or end the task on expiry. |
| Ended | No access to this task | Invalidate the handoff, close its tabs and release resources. If the owner claimed control and never returned it, keep the profile blocked across restarts and new tasks. |

**No automatic return.** A timeout, backgrounded Safari tab, dropped socket, revoked client, expired owner session, renderer crash or server restart can never give Pickle control. Pause, client revocation and Revoke All interrupt active streams and input immediately. Revoke All also signs out owner sessions and removes registered passkeys. Resuming the server does not resurrect a handoff. If the original tab was lost, say so and require a fresh task.

**No observation during owner control.** Apply the block to all clients, in-flight calls, scripts, other tabs, screenshots, cached handles and delayed results. Cancel outstanding work and invalidate existing references before the first owner frame. Prevent agent-installed scripts or observers from surviving into owner input. Keep raw page evaluation out of the launch interface. If exclusive control cannot be established, refuse takeover. Never replay an input with an unknown outcome.

**Protect sign-in.** Redact credentials and sensitive fields from agent output. Keep the agent paused on authentication pages and sensitive popups until the owner has left them and explicitly returned control. Preserve the phone-wide hold during owner control, including notification reads, files and webhook delivery. Withhold notifications received during control from later feeds. Tell the owner what may still be visible on the page or in an app after return.

## Proposed implementation

Use the [1.0 agent contract](droidpod-1.0.md#the-mcp-surface) and the [shared handoff rules](take-control.md#handoff-rules).

- **Agent.** Use `run` with the `browser` or `both` target and the approved `browser.*` methods. Use `help` for discovery, `screenshot` for images and `status` for recovery. End the current script before calling `request_control`. Return an invitation immediately. On return, recheck authorization and fetch a fresh snapshot.
- **Owner.** Extend the existing `/take` viewer. Resolve the task and target on the server. Bind the request to the client, profile, task, authorization generation and expiry. GET is inert. Recheck the owner session, origin and CSRF protection on state changes. Confirm the actual site and client before opening the stream.
- **Transport.** Reuse the authenticated HTTPS stream and existing optional direct connection where supported. Measure frame latency and bandwidth on both Funnel and Tailnet Only. Drop superseded frames and bind input to the tab, document and viewport generation. Reject stale input after navigation, resize or reconnect.
- **Android.** Use Cefrium off-screen rendering and native pointer, wheel and IME events. Keep the browser runtime independent of the Android activity. Use the existing sealed app link for internal communication. Measure frame throughput and contention with phone calls. Never expose a debug listener, raw loopback route, Android screenshot or general input endpoint to the viewer.
- **Privacy.** Keep owner UI and handoff routes inaccessible to the agent, including navigation from managed tabs. Protect DroidPod's own host, local services and sensitive destinations. Preserve screen and pixel guards. Keep frames in memory, disable caching, and exclude URLs, page content, keystrokes, credentials and request identifiers from logs. Retain only approved activity metadata.

## Evidence and release gates

**Observed in the lab.** The local standalone ARM64 experiment (Cefrium 0.23.0, Chromium 158) passed 21 checks on one POCO X3 Pro running Android 17. It rendered different desktop and mobile layouts, accepted Korean text, handled a trusted click and retained form state across resizing. Across two 90-second trials, each had 19 DOM replies, 17 while the display was off. The live trial loaded Naver mobile over HTTPS while the screen was off. USB power, a short foreground service and a partial CPU wake lock were present. Profiles were ephemeral. The lab did not stream to Safari or connect to Pickle.

**Ship only after the following checks pass.** Record the device, OS, network, latency, failures and recovery for each run. Use synthetic credentials for automated tests.

- [ ] **Away from home.** From a real Pickle conversation on an iPhone using cellular data, open the owner page in Safari, complete a test sign-in and return the same tab. Confirm Pickle can continue without touching or waking the Android display. Repeat with a reachable Tailnet Only setup.
- [ ] **Control integrity.** A chat preview, copied link, agent bearer token, second client and stale viewer cannot claim control or receive frames. Interrupt an active script and prove that no late callback, screenshot, page observer or other tab exposes the owner's test input. Verify no duplicate submission after a connection loss.
- [ ] **Recovery.** Exercise in-app browser cookie separation, expired owner sessions, network switching, closing Safari, Pause, each revocation path, a renderer crash and process restart. Confirm the documented state and recovery action each time.
- [ ] **Usability.** Complete Korean input, correction, scrolling, pinch zoom, clicking and a sign-in popup on a mobile screen against both viewport presets. Check the visible origin and recipient before return. Verify blocked local-only authentication has a clear exit.
- [ ] **Persistence.** Verify an authorized client's website login on the following day, profile clearing and isolation from other clients. Choose **End task** after sign-in and verify that a new task cannot inherit the login. Test sustained screen-off work, Android idle restrictions, memory pressure and simultaneous ordinary phone use. A browser crash must leave phone MCP available.
- [ ] **Distribution.** Validate one signed APK, release size, in-place update, all three phone ABIs (`arm64-v8a`, `armeabi-v7a`, `x86_64`) and existing Android 9 phone functionality. The lab used ARM64, Android 10+, Gradle, JDK 25 and an Android 17 renderer workaround. The standalone debug APK measured about 196 MiB. Verify each supported browser configuration separately. Where the engine cannot ship, report browser unavailability and keep phone features working. Check the [300 MiB updater limit](../android-app/src/me/hyunseob/droidpod/Updater.java), engine patch cadence, license obligations, localization and existing security tests before release.

**Next experiment.** Connect one off-screen tab to an authenticated Safari viewer through the existing listener. Drive a synthetic Korean sign-in form over cellular data. Disconnect halfway through typing, reconnect, submit once and explicitly return control. Demonstrate that the agent receives only the post-login state. This is the smallest test of the required product experience.
