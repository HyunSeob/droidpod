[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Take Control

Choose the target before you confirm. A signed-in viewer of the **Android phone**
can operate DroidPod, see the pairing code and use protected apps.
**After five minutes without input, agents may regain phone access even if you close the tab.**
[Managed browser](#take-over-the-managed-browser) control stays with you until
you return or end it. Use a trusted browser on a separate device for remote control.

## Before you start

- For phone control, DroidPod wakes the display and opens a lock screen that asks for
  no PIN (Swipe, or a PIN waived by Extend Unlock). Unlock a PIN, pattern or password
  on the phone itself. Android 9–10 also need [local capture consent](troubleshooting.md#screenshot-consent).
  Secure windows stay hidden, including DroidPod on Android 11–12.
- For a moving picture, turn on [smooth video](#smooth-video) at the phone first.
- Public Funnel works in Safari. Tailnet Only requires a route into the tailnet.
- Takeover and return leave [black screen mode](security.md#display-controls) unchanged.
  On Android 13, double-tap the phone to uncover it. On Android 14+ the viewer
  can show one full-screen app until a keyboard or dialog interrupts.

## Set up a passkey

1. Replace `/mcp` on the phone’s HTTPS host with `/take#setup`. Alternatively,
   select **Remember this browser** during pairing and **Set up Take Control
   with a passkey** after Device Flow approval. Direct sign-in with the pairing
   code or passkey lasts up to 30 days.
2. Choose **Save a passkey** on a device you’ll have with you. From a PC,
   choose another device if offered and scan the system QR code with your phone.
   Test sign-in before leaving. Changing hostnames can require a new passkey.

## Take over the phone

Open an agent invitation or bookmark `/take` on that same host. Sign in
with a passkey if needed, check the host and client, then choose **Take control**. With [smooth video](#smooth-video) on,
**View phone screen** comes first and **Take control** is next to the screen.
A link preview does nothing.
Tap or swipe on the viewer. Use the keyboard button to replace the focused field’s text. Two fingers zoom or pan the viewer.

If the display times out or a lock screen that asks for no PIN appears, choose
**Wake screen** in the viewer. If the phone refuses a background wake
(`wake_failed`, see [device compatibility](troubleshooting.md#device-compatibility)), turn the screen on at the phone.
A PIN, pattern or password lock screen shows no **Wake screen** button: unlock it on the phone.

## Smooth video

By default the viewer gets about three pictures a second, the most that Android
allows for accessibility screenshots. On Android 11 or later, choose **Home → Access &
Protection → Smooth video in Take Control → Turn on** on the phone and approve Android’s prompt.
On Android 14+ choose the entire screen. The phone then sends H.264 video at up to 30 pictures a second.
On Android 9–10 tap **Enable screenshots** first, then **Turn on** in the same place. Android has one consent
for both there, so DroidPod keeps video off until you choose it. **Turn off** ends only the video.

Only the phone can grant this. Neither an agent nor the remote viewer can answer
the prompt. Agents never receive the video, and nothing is recorded: the phone captures
only while a browser of yours shows it. Android shows its screen sharing
indicator for as long as the setting is on. **Turn off**, Pause, revoking any
client’s access, restarting the app or stopping the share from Android ends it.
Turn it on again at the phone.

The viewer goes back to pictures by itself in black screen mode, if the phone cannot
encode video, and in a browser that cannot decode it. If the encoder stops with a recoverable error while the
current screen-sharing consent and mirror remain valid, DroidPod waits for the old encoder to release and tries once
more. If video still fails, control uses pictures and watching requires turning smooth video off and on again on the
phone. Secure windows are black in the video.

## Watch while an agent works

With [smooth video](#smooth-video) on, `/take` opens with **View phone screen**.
You see the phone live while agents keep working. Watching sends no input, blocks nobody
and does not slow the agents’ own screenshots.
Choose **Take control** next to the screen to step in. Agents are blocked from then on, as in any
phone takeover. **Return** gives the phone back and goes on watching.

You see what is on the screen, including protected apps, notifications and the
pairing code. Agents still cannot use protected apps.
A phone invitation opens the same way, but that agent waits for you until the invitation
expires. Only to look, open `/take` yourself.

One browser can watch at a time: a newer one replaces it. Watching ends when anyone
takes control of the phone, on Pause and when you sign out. Taking control of a Browser Space leaves phone watching available. It does not come back by itself,
however short the interruption was. It has no fallback to pictures, which would use up
the agents’ screenshots. It waits while black screen mode is on. Without smooth video or in a
browser that cannot decode it, also if that only turns out while watching, `/take` offers **Take control** right away.
Watching always runs over HTTPS and never uses P2P.

## Return control

Phone takeover blocks agents and webhooks. Hide private content, including
visible notifications. Choose **Return**,
check the device and requesting agent, then confirm or cancel. Agents regain
screen access on return. Notifications posted during control stay out of the feed
and webhook, but the app itself may still show the content.

**Automatic return for the phone only.** Taking control, reconnecting or sending successful input
starts a five-minute timer. Watching or closing the tab does not reset it.
DroidPod may wake the display. It presses Home once and waits up to 10 seconds
for the launcher. Home leaves widgets, recent tasks and notifications intact.

Agents stay blocked unless the owner session is valid and Android confirms an
unlocked Home screen. A delay of 30 seconds or more cancels automatic return,
as do Pause and restart. Revoking one client removes its return access.
**Revoke All** ends the session and removes all client access.

## Reconnect or end a session

If disconnected, reopen `/take` and reconnect explicitly. If a previous
connection is still active, wait 15 seconds. You can also end the session in the
DroidPod app. **Revoke All** invalidates all owner sessions and removes
passkey registrations on the phone. Use the pairing code for recovery.

## Watch or browse on the phone

DroidPod Browser requires Android 10 or later.

**Settings → Managed Browser → Floating browser preview**
is on by default. When Accessibility is connected and the phone is awake and
unlocked, a small window shows the agent’s browser above your current app.
Drag the preview to either edge. Tap it to watch full screen. Tap **×** to
hide that Space. The preview prioritizes a waiting Space, then the most recently active agent.

The preview disappears during phone actions, screen captures, phone Take Control
and Black screen, and while a protected app is visible with Sensitive App
Guard on. It can return one second after the last phone action or capture,
once the screen is available again. Turning off the preview leaves the
full-screen viewer available.

Launch **DroidPod Browser** from the app drawer or tap **Open browser** on
the Home tab, in the ongoing notification or under **Settings → Managed Browser**.
Use the Space button in the toolbar to switch between **Personal** and the listed Agent Spaces. Personal is always first. Type a web address or search there while agents continue working. Select an agent to watch, or use **End** beside a Space to close its tabs. Switching away from a Space you control keeps it on hold. Return to that Space to resume.

**All Spaces share sign-ins.** Agents in other Spaces can read shared cookies while you sign in, even in Personal. Use **Pause** on the phone to stop all agents. The foreground browser is protected from agent phone input. Close individual tabs with **×**, or choose **⋮ → Close all tabs** and confirm.

On the phone you can choose files, download to Downloads, respond to site
dialogs and select one or more options from a list. Use **⋮ → Print or save as PDF**
to open Android's print options.
Open a **New tab** for fullscreen video. Long-press links or images for more actions.
DroidPod asks before opening an external app.

While watching, pinch and pan to inspect the page. Choose **⋮ → Reset zoom**
to restore the original fit. Tapping the picture never takes control.
Choose **Take control** to interact, including when the agent is waiting
for you. If another viewer has control, the phone can only watch.

**Use a New tab for passwords and codes.** Open the site yourself there.
An agent’s live page keeps running when you take control. Scripts left on it
can see what you type. A new tab starts without those page scripts, but all
tabs share sign-ins and site data.

On a live agent page, **Take control** keeps your place, unsent edits and
history. Use one finger to tap or scroll and two to zoom or pan the picture.
Tap a field to use the Android keyboard. If it stays hidden, choose
**⋮ → Show keyboard**. **⋮ → Reset zoom** fits the whole page viewport
above the keyboard. **New tab** and solo browsing use a
native Android view where your autofill service can offer suggestions.

Tap the address bar to edit the full address. Use the tab count to switch
or close tabs and **⋮** to request the desktop or mobile site. Switching
between live tabs keeps both pages open.

All Spaces share a limit of 10,000 tabs. Above 99, the badge shows **99+**.
Tap it to see the exact count and the active tab. The list marks sleeping tabs.
Up to four pages run at once. Older tabs sleep automatically and reopen when selected. Under memory pressure Android
can leave just the current tab running. Save drafts before switching tabs.
A page may reload without its history or unsent edits. Each tab can open
three popups in five seconds. After eight automatic popups from one tab or
32 in one Space, opening more requires a gesture. You can still use **New tab**.

In the remote viewer, choose a range to browse more than 200 tabs. If a
tab fails to load, you can still reload, switch or close it, or return
control to the agent.

Back dismisses open controls, leaves fullscreen, follows page history and
returns from popups. At the root it backgrounds the browser. Home and app
switching preserve the current page while the process runs. Leaving the viewer
or locking the phone during a takeover keeps your turn.

Save edits in native tabs before choosing **Return to agent**. DroidPod
reopens those tabs at their final addresses and can lose drafts and history.
Live off-screen pages stay open without reloading, so the agent can see the
page you leave behind. Only **Return to agent** gives the agent its Space back.
**End space** closes the selected Space’s tabs and keeps saved
sign-ins.

## Take over the managed browser

Only the chosen Space pauses. Other Spaces, the phone and notification webhooks keep running. The phone timer never returns a Space. Before entering credentials, read [what a paired client can see](security.md#managed-browser).

Open the private invitation or choose a Space under **Browser Spaces** on `/take`. Check the client, Space and site before confirming. Switch Spaces to disconnect and keep the current Space on hold. The Android display can stay off. The toolbar shows the site
as you navigate. Sign-in popups opened by your tap or click take the view
automatically and return to the opener when closed; you can also switch tabs or
choose **New tab**.
Pinch to zoom the picture without changing the site layout. Tap the keyboard
button to type directly, including Korean composition. Some biometric or app
prompts still require local action.

DroidPod cannot tell whether the agent has left a script in the page you take
over. Such a script can see what you type there, passwords included. To enter a
password, choose **New tab** and open the site yourself: that tab starts without
the scripts of the agent's page.

### Which browser controls are available?

| Site feature | Remote viewer | Foreground local viewer |
| --- | --- | --- |
| File input | Choose on the viewing device and send to the page | Android document picker |
| Selection list | Choose one or more options | Choose one or more options |
| JavaScript alert, confirmation or prompt | Respond in the viewer | Respond in a secure dialog |
| Date, time and color | Use the viewing browser’s controls | Use the picker or enter a value |
| Download | Confirm saving to Downloads on the phone | Saved to Downloads on the phone |
| Print | **⋯ → Save PDF on phone** | **⋮ → Print or save as PDF** |
| Audio | Turn on **⋯ → Sound** for the current page | Plays on the phone |
| Full screen | **⋯ → Full screen** where supported. **Exit video** leaves the site's video player. | Use **New tab** for video |
| Link or image menu | Right-click | Long-press |
| Android Autofill and opening other apps | Unavailable | Use **New tab** for Autofill. Confirm opening an app. |
| Camera and microphone | Unavailable | Only in Personal Space |

Keep the page open while saving. Check Downloads on the phone for the finished
file. This also works when a site offers an in-memory file as a same-origin
`blob:` or `data:` download. These addresses cannot open as pages.

**Check the site before sharing your camera or microphone.** Use a secure
HTTPS page on the phone. If Android asks for permission, grant it only if
you want to share, then try the site's button again. Confirm the site request.
Leaving that tab stops capture and reloads the page when you return, so save
any edits first. Other site permission requests are declined.

### Send a file from the remote viewer

**Check the site before sending.** The viewer shows the top-level site.
Embedded content or scripts left by an agent can read files you send.
For private files, open the site yourself in a **New tab**.

1. Choose the site's upload button. In **Choose files from this device**,
   select the file on the device running `/take`. For example, choose
   `sample.apk` for an APK upload.
2. Choose **Send to page**. The progress bar shows the transfer to the
   phone. **Cancel** stops it before the page receives the files.
3. Wait for the site to confirm its own upload or submit its form. Keep
   the viewer open and connected until then. A disconnect removes the
   temporary copies on the phone.

The viewer can hold up to 32 files and 512 MiB in total, subject to free
phone storage. A pending choice expires after five minutes without progress.
If interrupted, check the site before choosing the files again. If your
device hides the viewer when opening its file picker, use a desktop browser
or choose the file locally on the phone.

### Finish the browser Space

**Return control** lets the named client see signed-in pages again after a fresh
snapshot. **End space** closes its tabs and preserves saved sign-ins. After a disconnect, open `/take` and reconnect or end that Space. Declining a pending request ends the invited Space. An Android process restart loses all tabs and holds.

To stop all Spaces from the phone, open **Settings → Managed Browser**. Save
any edits first. Each of these actions closes every tab, including yours.

- Choose **Stop all** to end all Spaces and keep saved sign-ins.
- Turn off **Let agents use the browser** to prevent new Spaces too.
- Choose **Cookies and site data → Clear** to delete cookies and site data
  for all sites in this browser. You’ll need to sign in again.

## Connection and latency

**TS Direct** and **TS Relay** estimate the Tailscale route. **P2P** means
WebRTC carries the screen and inputs. Public Funnel tries WebRTC after the first
frame. Cloudflare STUN sees public IPs and ports only. The authenticated viewer
may also receive local addresses. HTTPS continues if P2P fails and is always
used in Tailnet Only mode.

Milliseconds measure time to the first corresponding screen update. Without
[smooth video](#smooth-video) the viewer gets about three frames per second. Either way the image may still be stale. Verify the result before
repeating a tap, especially after disconnecting. The viewer never retries uncertain taps.
