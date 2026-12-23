[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Take Control

Open an invitation from your agent or replace `/mcp` with `/take` on the phone’s HTTPS host.
You can operate the phone from a browser while DroidPod blocks agents and notification webhooks.

Closing the tab keeps agents blocked. [Return control](#return-control) explicitly when you finish.

## Before you start

Use a personal browser on a separate device. Public Funnel works from Safari
without installing an app on the iPhone. Tailnet Only requires a route to
the tailnet. Android 9 and 10 also need local screen capture permission.
The phone must be unlocked. Once you take control, your signed-in browser
can see and operate DroidPod itself, including the pairing code and security
settings, as well as apps and notifications protected from agents. Use only
a browser you trust. Android still hides secure windows, including the
DroidPod window on Android 11 and 12. Take Control cannot dismiss a lock
screen or approve screen capture permission for you.

Taking and returning control leave the phone's AMOLED black screen in place.
On Android 13 the viewer waits until someone double-taps the phone to exit
black screen mode. On Android 14 and later the viewer can show a single
full-screen app while this mode is active. A keyboard or dialog can interrupt
the picture.

## Set up a passkey

1. Before leaving home, approve the connection in your personal browser.
   On the client approval form, select **Remember this browser** to sign in
   as the owner at the same time. After Device Flow approval, choose **Set
   up Take Control with a passkey**. You can also replace `/mcp` in the
   phone’s HTTPS URL with `/take#setup`. If signed out, privately enter the
   phone’s pairing code. Signing in directly on `/take` with a pairing code
   or passkey keeps this browser signed in for up to 30 days.
2. Choose **Save a passkey**. On a PC, choose to save on another device if
   the browser offers it, then scan the system QR code with your iPhone.
   A key saved only on the PC might not be available on the phone.
   Test sign-in from Safari before leaving. Passkeys use the exact device
   hostname. A hostname change can require a new registration.

## Take over the phone

Open an agent invitation or bookmark `/take` on that same host. Sign in
with a passkey if needed, check the host and client, then choose **Take control**.
A link preview does nothing.
Tap or swipe on the viewer. Use the keyboard button to replace the focused field’s text. Two fingers zoom or pan the viewer.

## Return control

The controls move beside or below the phone to fit the entire screen.
**End** or **Return** opens a confirmation showing the device address and, for
an agent request, the agent name. You can cancel to keep control.

Hide private information, including visible notifications, before confirming
return. Existing agents can see the current screen again after return.
Notifications posted during control are withheld from the notification
feed and webhook. Content left in an app may still be readable later.

## Reconnect or end a session

Closing the tab, losing the connection, pausing or restarting keeps agents blocked.
Reopen `/take` and reconnect explicitly. If a previous connection
is still active, wait 15 seconds. You can also end the session in the
DroidPod app. **Revoke All** invalidates all owner sessions and removes
passkey registrations on the phone. Use the pairing code for recovery.

## Connection and latency

In Public Funnel mode the browser and phone try a direct WebRTC connection
after the first screen arrives. They use Cloudflare STUN to learn their
public addresses. STUN sees the public IPs and ports and carries no screen
or input data. The authenticated browser receives the phone’s connection
addresses, which can include local addresses. **P2P** appears when direct
frames arrive. If the network prevents a direct connection, the existing
HTTPS stream continues. Tailnet Only uses HTTPS throughout. The viewer
never retries a tap whose outcome is uncertain.

The viewer sends taps independently of the screen stream. On Android 11 and
later the phone can send a JPEG of just the rectangle containing the changes.
The accessibility capture interval limits updates to about three per second. A touch indicator
shows where you tapped. Check the Android screen for the result before
repeating a sensitive action, especially after a connection loss.

**TS Direct** and **TS Relay** show the current Tailscale route when the phone
can identify the active peer. This estimate refreshes every eight seconds.
**P2P** indicates that WebRTC is carrying the screen and inputs. The time in
milliseconds runs from sending the most recent input to processing its first
corresponding screen update in the browser. The update may still show the
previous image if the app is slow to react. The viewer keeps this measurement
in memory only.
