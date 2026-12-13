# WinPod — DroidPod for your Windows PC

WinPod is a single Windows `.exe` that does for a PC what
[DroidPod](https://github.com/HyunSeob/droidpod) does for an Android phone:
it embeds Tailscale (`tsnet`), serves an MCP (Streamable HTTP) server over
Tailscale Funnel, gates it with OAuth 2.0 (Device Flow RFC 8628 and
authorization-code + PKCE S256, dynamic client registration), and lets a
paired agent see and drive the desktop. The OAuth / MCP / Funnel / pairing
machinery is DroidPod's `tsfunnel` Go code, reused; the Android
accessibility backend is replaced by an in-process Win32 backend, and the
phone app UI by the console window.

Scopes are renamed for the PC: `pc:read` (screenshot, window list, status,
wait) and `pc:control` (click, type, keys, scroll, open apps/URLs).
Control includes reading.

## Run it

1. Copy `winpod.exe` to the PC (any folder; it does not need admin rights).
2. **Windows 10 in S mode will not run it.** If Settings → System → About
   says "Windows 10 Home in S mode", switch out of S mode first (free,
   one-way, in the Microsoft Store). Regular Windows 10 Home is fine.
3. Double-click `winpod.exe`. It is unsigned, so SmartScreen may warn:
   click **More info → Run anyway**.
4. A console window opens and prints a 6-digit **pairing code**. On first
   run it then prints an **ACTION NEEDED** line with a
   `https://login.tailscale.com/a/...` link: open it in your browser and
   sign in to the same Tailscale account you use for DroidPod. WinPod
   waits in the console until you finish. (No separate Tailscale install
   is needed on the PC; it is embedded.)
5. When it prints **WinPod is LIVE** with an MCP URL like
   `https://winpod.<your-tailnet>.ts.net/mcp`, give that URL to your agent.
   The agent starts pairing; you open the consent link it shows you, check
   the request code and permissions, and type the 6-digit pairing code
   from the console **only on that consent page** — never send it to the
   agent in chat.
6. After pairing, minimize the console window so the agent sees your
   desktop. Keep WinPod running and stay signed in to Windows; closing
   the window or locking the PC stops control (status still answers).

Later runs reuse the saved state: no Tailscale sign-in, just a fresh
pairing code and the same MCP URL. The pairing code changes every run and
after every successful pairing, so an old code is useless.

If Funnel is not enabled for your tailnet, WinPod prints an
**ACTION NEEDED** link to enable it and continues on its own once you do.
(If DroidPod's Funnel already works, this is already enabled.)

## State

Everything lives in `%APPDATA%\WinPod` (override with `WINPOD_STATE_DIR`):
the Tailscale node state and `mcp-state.json` (paired clients and hashed
tokens — no usable secrets are stored). Delete the folder to forget the
tailnet node and all pairings. `TS_HOSTNAME` changes the node name
(default `winpod`), `TS_MODE=tailnet` serves only inside your tailnet
instead of public Funnel, `TS_AUTHKEY` can pre-authorize the node.

## Console commands

Type in the WinPod window: `status`, `clients`, `code`, `rotate`,
`pause` / `resume` (kill switch: refuses `/mcp`, new authorizations and
token requests), `unlock` (lift the wrong-pairing-code lockout),
`revoke <client_id>`, `revoke-all`, `quit`, `help`.

## Tools

| Tool | Scope | What it does |
|---|---|---|
| `pc_status` | read | hostname, Windows version, screen size, locked?, cursor, foreground window, Funnel/Tailscale health, recent inputs |
| `pc_screenshot` | read | JPEG of the primary display (`max_width`, `quality`) |
| `pc_list_windows` | read | visible windows: title, process, pid, bounds, foreground |
| `pc_wait` | read | wait until a window title contains text |
| `pc_click` | control | click at screen x/y (left/right/middle, double) |
| `pc_type` | control | type Unicode text at the current focus; optional Enter |
| `pc_key` | control | key/combo, e.g. `ctrl+c`, `alt+tab`, `win`, `esc` |
| `pc_scroll` | control | mouse-wheel scroll at x/y |
| `pc_open_app` | control | launch by name or path (`notepad`, `chrome`, full `.exe` path) |
| `pc_open_url` | control | open an http(s) URL in the default browser |

Input tools report `outcome`: `sent` / `not_sent` / `unknown`, same
contract as DroidPod.

## Limitations (v1)

- **No accessibility/UI-Automation tree.** The agent sees screenshots and
  clicks coordinates. That is the model; there are no node ids.
- **Primary display only.** Coordinates and screenshots cover the main
  monitor.
- **Locked screen = no control.** WinPod cannot unlock Windows, drive the
  lock screen, or click through UAC secure-desktop prompts. It reports
  `device_locked` instead.
- **The console is protected.** While the WinPod window is in the
  foreground, screenshot and input tools refuse (`protected_ui`), because
  the window shows the pairing code. Minimize it after pairing.
- **Must stay running and logged in.** No Windows service, no auto-start
  (add a shortcut to `shell:startup` if you want it at sign-in). Sleep /
  hibernate pauses reachability until the PC wakes.
- **Unsigned exe.** SmartScreen warning on first run; some antivirus may
  ask. It is built from the source in this folder.
- No notifications, clipboard, file transfer, or multi-monitor support.

## Build

```sh
GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -ldflags="-s -w" -o winpod.exe .
```

Pure Go, no cgo: the Win32 backend is `syscall` + `unsafe` over
user32/gdi32/kernel32/shell32. A non-Windows build runs the same
OAuth/MCP server with a stub backend (`unsupported` tool errors), which is
how the test suite runs on Linux: `go vet ./... && go test ./...`.

## License / attribution

MIT, same as DroidPod. This is a port of
[HyunSeob/droidpod](https://github.com/HyunSeob/droidpod)'s `tsfunnel`
(© 2026 HyunSeob; see `LICENSE`). Not an official DroidPod release.
