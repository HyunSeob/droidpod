# Android browser conformance

Use a dedicated, unlocked phone or emulator with a working adb connection, an
installed DroidPod build, a dialer and Android's document picker. Start in
portrait with no open tabs, pending takeover or agent. Leave the phone alone
during the run. Choose a trusted network and allow inbound TCP from the test
device to the computer. The host must be reachable from the device. For a
stock emulator use its host gateway. The managed browser rejects loopback.

Run from the checkout with Python 3.9+ and Android platform tools.

```sh
python3 -B scripts/browser-conformance/run_conformance.py \
  --serial "$ANDROID_SERIAL" --host "$TEST_HOST" --port "$TEST_PORT" \
  --language 'ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7'
```

Set the variables for the test device and computer. Omit the optional
`--language` to report the actual header and check only for presence. Omit
`--port` for a free port. The runner starts and stops the fixture server.
For manual checks, run `server.py --host "$TEST_HOST" --port "$TEST_PORT"`
in this directory and open the URL it prints. Stop that server with Ctrl+C.

The runner uses the view hierarchy for native bounds and fixture geometry for
web touches. No fixed screen resolution or language is required. It reads
localized labels from the checkout. The page reports control coordinates,
synthetic input length and document state to a random route in memory.
It accepts no commands and sends no typed values. A temporary Android XML
dump is removed after each read. UI Automator briefly suspends accessibility
services. Allow time for rebinding before running MCP tests.

| Checks | Expected behavior |
| --- | --- |
| 1–4 | Idle focus, blocked text retained, initial load, Accept-Language |
| 5–7 | Fixed bottom control, Home and root Back preserve the document and form |
| 8–10 | Alert, confirm and prompt appear and resume the page on dismissal |
| 11–13 | Picker cancellation, image and link actions, fullscreen and Back |
| 14–17 | SPA history, popup opener, external confirmation, safe intent fallback |
| 18–20 | Completed CSV download, Back, address changes, sheets and Stop during slow loads, cancel Close all |

Exit 0 means all 20 checks passed. The first failed assertion returns 1 with
the number completed. A pre-existing hold stops the run before any page
input. The runner never unlocks, ends a hold, approves an external action,
selects a file, force-stops, clears app data or closes all tabs. It leaves the
fixture page and a small `droidpod-*.csv` in Downloads for inspection. Close
the test tab before another run. Slow-load timeouts include adb transport and
are smoke checks, not a measurement of the 200 ms UI response target.
