[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Troubleshooting

| Symptom | Start here |
| --- | --- |
| Cannot pair or grant permissions | [Setup and pairing](#if-setup-stalls) |
| Notifications work but screen actions fail | [Accessibility disconnects](#accessibility-disconnects) |
| Client cannot reach the phone | [Connection diagnostics](#connection-diagnostics) |
| Repeated calls are slow | [TLS delays](#diagnosing-tls-delays) |
| Phone sleeps or stays locked | [Device compatibility](#device-compatibility) |
| Screenshots stop working after Pause or Revoke | [Screenshot consent](#screenshot-consent) |
| Agent access stays blocked after a handoff | [Reconnect or end Take Control](take-control.md#reconnect-or-end-a-session) |

## If setup stalls

- **“This client is not registered with DroidPod.”** The phone did not recognize the connector’s
  client ID. This check happens before the pairing code is checked. Compare the connector’s MCP URL
  with the current one on the phone, including any hostname suffix. Remove the existing connection from
  the client and add the URL again to start a new registration. If it still fails, report the client
  and app versions and the exact error text, not the consent URL, pairing code or tokens.
- **“Could not pick an IPv6 address: no IP available.”** Check whether the phone appeared in the
  Tailscale admin console. If not, retry sign-in before changing any Funnel settings. If the error
  persists, open **Settings → Network → Reset** in DroidPod to clear local Tailscale sign-in state
  and cached certificates without clearing Android permissions, paired clients, saved scripts or
  recent activity (if the device
  already appears in the Tailscale admin console, remove it there first to avoid a `-1` hostname
  suffix). Avoid Android’s **Clear storage**, which also revokes Accessibility and Notification
  access.
- **Paired but missing access.** Pairing does not grant Android permissions. The first-run setup
  checklist stays visible until all five checks are ready (unless you choose **Continue without
  all permissions** once Tailscale is live), and any missing permissions stay listed on the **Home**
  tab and under **Settings → System checks**. In particular, **Notifications** and **Notification
  access** are different settings. After restoring the permissions you need, ask the paired client
  to run `phone_status` again.

## Accessibility disconnects

If screen controls stop but notification replies still work, open **Settings → Network → Connection
diagnostics** in DroidPod before restarting or changing settings. Compare the Accessibility setting
and connection, the UTC times of connection, unbind and service destruction, and **Last app exit**.
An unbind means Android disconnected the service. The app process can keep running. A process exit
may be older than the incident, and Android may omit callbacks when ending a process.

When the switch is on and the service remains disconnected for 15 seconds, the running bridge
posts an alert if notifications are allowed. Reconnecting or switching the service off clears it.
If the problem persists, switch DroidPod off and back on in Android Accessibility settings.
DroidPod never changes the switch itself.

On OxygenOS, if the clone chooser coincides with a disconnect, try opening the intended copy
manually and leaving it open. Check the connection before resuming screen controls. This is a
[reported workaround](https://github.com/HyunSeob/droidpod/issues/91). The trigger remains unconfirmed.

## Connection diagnostics

If a client cannot reach the phone, open **Settings → Network → Connection diagnostics**
on the phone before restarting anything. Leave the screen open, retry a read-only request such as
`phone_status` from the affected client, and allow a few seconds for the next local status poll.
Compare the client's attempt time with the UTC times on the phone. A dash means no observation.

- **Local control** shows the last sync with the embedded server. **RPC listening** and **Last RPC**
  describe the opposite direction, from the server to Android. Authenticated file uploads and
  downloads also count as RPC arrivals. A local port can be open while the
  two processes cannot communicate. A failed bind or a rejected local connection alone cannot tell
  you which process owns a port.
- **Listener ready** records startup on the phone. It cannot confirm that traffic reaches the phone.
  The sample shows Tailscale health, the last accepted connection, TLS successes and failures
  (including timeouts), and the latest HTTP and MCP arrivals. Counts cover one server run. If the
  control link fails, the app labels its saved sample separately. Its timestamp is the last
  successful observation, even if the counters stayed the same. Check its date and network mode.
  Tailscale shows **Online** only when the backend is running, the node is online and its key
  has not expired.
- **Last MCP request** advances even for a rejected request. Other clients can also move it.
  An existing connection can carry requests without a new handshake. If the client times out and
  none of the times change, the phone may never have seen that attempt.
- **Check Public Funnel** makes a fresh, anonymous HTTPS request to this phone's own `/health`
  endpoint, with a 15-second budget. It follows no redirects and sends no report. TCP and TLS
  times are measured from the start of the check. If a stage fails, later times stay blank.
  The check contributes to accepted connections and TLS counts. Its marked HTTP request is
  excluded from **Last HTTP**, and it never calls MCP. A success only confirms the route from this
  phone. DNS, routing and ingress can differ for another device or a cloud connector. A failure
  can also be local, for example when DNS returns a private address. Tailnet Only has no public check.

**Copy diagnostics** puts the displayed report on the clipboard, marked sensitive. Review it and
paste it only where you choose. It contains versions, Android API level, times, counts and fixed
status labels. It omits addresses, personal identifiers, credentials, request and screen contents,
and raw logs. No diagnostic server receives it. The report is unavailable to MCP, including through
DroidPod's own screen and clipboard tools.

The app keeps up to 24 recent events and the latest listener sample in private storage across
updates. Android 11 and later may also supply a previous app exit time and reason. Abrupt exits
can leave gaps. Diagnostics do not
restart the node, change network mode or reset pairing.

## Diagnosing TLS delays

Both network modes offer HTTP/2 and HTTP/1.1 keep-alive. With HTTP/2 a client can send commands
on the same connection as an open MCP event stream or Take Control screen stream. If you control
the client, use one HTTP client with a connection pool across calls. A new process per call loses the pool.

With Android debugging available, reproduce the delay and look for the next 30-second summary.
Only active intervals produce a line. Share only the numeric summary, never the full device log.

```sh
adb logcat -s DroidPod:I | grep -F '[Transport] tls_ok='
```

- `http1` and `http2` count requests. `reused` counts every request after the first on a connection,
  even if the first was in an earlier interval. All clients and routes contribute. A client can open
  a connection in advance and never send a request, so use `reused / (http1 + http2)` to estimate
  the share of requests that reused a connection when there is traffic.
- `tls_ok` counts completed handshakes, including `resumed` sessions on new connections.
  `tls_avg_ms` and `tls_max_ms` measure successful handshakes from acceptance on the phone.
  `failed` includes the `timeout` subset. Only errors reported as timeouts on the phone count toward
  `timeout`. A slow certificate lookup can end in another error even after the socket deadline.
  `failed_max_ms` measures the longest failed attempt.
- `hello_max_ms` measures time from acceptance to processing ClientHello,
  and `cert_max_ms` measures the certificate lookup. These maxima may come from different connections.

Compare these timings with the client's TLS timing. The phone cannot measure delays before it accepts
a connection. A client can time out before the phone sees an attempt at all.

## Device compatibility

The project has tested setup, screen control, both network modes and webhooks on a POCO X3 Pro
running Android 17 (crDroid). In-app updates have also been tested on Android 9, 11 and 16 emulators.

Users have reported running DroidPod on Samsung, Xiaomi, Motorola and OnePlus devices across
Android 10, 13, 15, 16 and 17, including a 32-bit phone and custom ROMs. These reports cover
individual tasks. They do not establish that every feature works on a given model.

- **Battery managers.** MIUI / HyperOS, One UI, ColorOS and others kill background apps far more
  aggressively than AOSP. Besides the in-app battery step you may need the vendor's own switches
  (autostart, "no restrictions", locking the app in recents). [dontkillmyapp.com](https://dontkillmyapp.com)
  lists them per manufacturer.
- **Waking the screen.** If the device blocks a background wake request (`wake_failed`), wake it locally.
- **Opening a lock screen that needs no PIN.** MIUI / HyperOS and others can keep apps from showing over the
  lock screen. DroidPod then swipes up instead, unless something covers the lock screen (a call, an alarm)
  or a protected app was in use when the phone locked. If neither works, the tools answer `device_locked`.
- **CPU architectures.** Use the [matching APK](setup.md#1-install-the-apk) for the Android system image.
  There is no 32-bit x86 build.
- **Older Android.** The minimum is Android 9. Most [special keys](tools.md#keyboard-input)
  require Android 13. On Android 9 and 10, [text entry](tools.md#safety-behaviors) and
  submission are separate steps.
- **Empty screen tree.** Some apps expose few accessible controls. Try a screenshot if the owner
  permits it and Android allows capture.

### Screenshot consent

On Android 9 and 10, pausing DroidPod, revoking even one client’s access or restarting
the app ends screen capture. Resuming access does not restore it. On the phone, tap
**Enable screenshots** in DroidPod and approve Android’s prompt. A remote client cannot
grant consent. Check that `phone_status.screenshot_consent` reads `granted`.

## Known limitations

- A field whose input type is `VISIBLE_PASSWORD` is masked too, which also hides a few non-secret fields
  that use it to disable autocorrect.
- Recent activity records calls that reached the MCP handler. Requests refused before that (while paused, or
  with an invalid token) are not listed.
- `last_actions`, `operation_id` results and the 60 s duplicate guard live in memory and reset when the app
  process restarts.
- Client registration is open (as dynamic registration requires). At most 50 registrations that never
  completed pairing are kept; beyond that the oldest are dropped, so a client that registered long ago
  without pairing may have to register again. Paired clients are never dropped, and only they count as
  connected.
- Webhook deliveries are not retried, and the last-delivery status line is not kept across app restarts.
- Review [Sensitive App Guard](security.md#sensitive-app-guard) for work profiles and browser limitations.
  You must configure protection again after moving to another phone or clearing app storage.
