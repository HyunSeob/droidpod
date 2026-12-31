[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Take Control

Choose the target before you confirm. A signed-in viewer of the **Android phone**
can operate DroidPod, see the pairing code and use protected apps.
**After five minutes without input, agents may regain phone access even if you close the tab.**
[Managed browser](#take-over-the-managed-browser) control stays with you until
you return or end it. Use a trusted browser on a separate device for remote control.

## Before you start

- For phone control, unlock the phone. Android 9–10 also need [local capture consent](troubleshooting.md#screenshot-consent).
  Secure windows stay hidden, including DroidPod on Android 11–12.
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
with a passkey if needed, check the host and client, then choose **Take control**.
A link preview does nothing.
Tap or swipe on the viewer. Use the keyboard button to replace the focused field’s text. Two fingers zoom or pan the viewer.

## Return control

Agents and webhooks are blocked during takeover. Hide private content, including
visible notifications. Choose **End** or **Return**,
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
hide it until the next task. The task keeps running.

The preview disappears during phone actions, screen captures, Take Control
and Black screen, and while a protected app is visible with Sensitive App
Guard on. It can return one second after the last phone action or capture,
once the screen is available again. Turning off the preview leaves the
full-screen viewer available.

Launch **DroidPod Browser** from the app drawer or tap **Open browser** on
the Home tab, in the ongoing notification or under **Settings → Managed Browser**.
Use the browser’s own entry in Recents to get back to it. Opening an idle
browser leaves agents free to work. Type a web address or enter a Google
search. When you browse on your own, the browser stays private and agents
can still use other phone apps after you switch away. Close individual tabs
with **×**, or choose **⋮ → Close all tabs** and confirm. A new browser
task waits for your tabs to close. If a previous takeover is still on hold
after a restart, tap **End previous session** on the start screen.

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

You can open up to 10,000 tabs. Above 99, the badge shows **99+**.
Tap it to see the exact count and the active tab. The list marks sleeping tabs.
Up to four pages run at once. Older tabs sleep automatically and reopen when selected. Under memory pressure Android
can leave just the current tab running. Save drafts before switching tabs.
A page may reload without its history or unsent edits. Each tab can open
three popups in five seconds. After eight automatic popups from one tab or
32 overall, opening more requires a gesture. You can still use **New tab**.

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
page you leave behind. Only **Return to agent** gives the agent its task back.
**End** (**End task** in the remote viewer) closes all tabs and keeps saved
sign-ins.

## Take over the managed browser

Agent access and notification webhooks pause during takeover. The five-minute
phone timer never returns a browser task. Before entering credentials, read
[what a paired client can see](security.md#managed-browser).

Open the invitation or choose **Take control of DroidPod Browser**
on `/take` to step into an existing task. Check the client and the actual site
before confirming. The Android display can stay off. The toolbar shows the site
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
| Camera and microphone | Unavailable | Only when browsing on your own, outside an agent task |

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

### Finish the browser task

**Return control** lets the named client see signed-in pages again after a fresh
snapshot. **End task** closes all tabs. Any paired client can start a new task
using saved site data. If disconnected, open `/take` and reconnect or end the
task. You can still end it after a restart even if all tabs were lost.
Declining a pending request ends the agent's task.

To end a task from the phone, open **Settings → Managed Browser**. Save
any edits first. Each of these actions closes every tab, including yours.

- Choose **Stop** to end just this task and keep saved sign-ins.
- Turn off **Let agents use the browser** to prevent new tasks too.
- Choose **Cookies and site data → Clear** to delete cookies and site data
  for all sites in this browser. You’ll need to sign in again.

## Connection and latency

**TS Direct** and **TS Relay** estimate the Tailscale route. **P2P** means
WebRTC carries the screen and inputs. Public Funnel tries WebRTC after the first
frame. Cloudflare STUN sees public IPs and ports only. The authenticated viewer
may also receive local addresses. HTTPS continues if P2P fails and is always
used in Tailnet Only mode.

Milliseconds measure time to the first corresponding screen update. At about
three frames per second, the image may still be stale. Verify the result before
repeating a tap, especially after disconnecting. The viewer never retries uncertain taps.
