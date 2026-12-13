package main

import (
	"bufio"
	"crypto/rand"
	"fmt"
	"math/big"
	"os"
	"strings"
)

// The console window is WinPod's screen: it shows the MCP URL and the
// 6-digit pairing code, the way the DroidPod app shows them on the phone.
// The pairing code is generated per run and rotated after every successful
// approval, so a code that was ever visible (or screenshotted by a paired
// read-only client before rotation) cannot pair a second client. While
// this console is the foreground window, screenshot and input tools refuse
// to touch it (see guardDesktop).

const consoleTitlePrefix = "WinPod"

func generatePairingCode() string {
	n, err := rand.Int(rand.Reader, big.NewInt(1000000))
	if err != nil {
		// crypto/rand failing is not recoverable in any useful way here;
		// a fixed code would be worse than crashing before serving.
		panic(err)
	}
	return fmt.Sprintf("%06d", n.Int64())
}

// currentPairingCode is the code the consent page checks against. It is
// looked up on every approval, so rotating it takes effect immediately.
func (a *App) currentPairingCode() (string, error) {
	a.codeMu.Lock()
	defer a.codeMu.Unlock()
	if !isSixDigits(a.codeValue) {
		return "", fmt.Errorf("no pairing code is set")
	}
	return a.codeValue, nil
}

// rotatePairingCode picks a fresh code and shows it in the console.
func (a *App) rotatePairingCode(reason string) {
	code := generatePairingCode()
	a.codeMu.Lock()
	a.codeValue = code
	a.codeMu.Unlock()
	emit("Pairing code (%s): %s %s", reason, code[:3], code[3:])
	emit("Enter it only on the WinPod consent page when pairing a client. Never send it to the agent.")
}

// printReadyBanner is the block the owner copies from: MCP URL plus code.
func (a *App) printReadyBanner() {
	emit("")
	emit("WinPod is LIVE.")
	if a.publicBase != "" {
		emit("MCP URL: %s/mcp", a.publicBase)
	}
	if code, err := a.currentPairingCode(); err == nil {
		emit("Pairing code: %s %s", code[:3], code[3:])
	}
	emit("Keep this window open. Type \"help\" for commands (pause, revoke-all, code, ...).")
	emit("Tip: minimize this window after pairing so agents see your desktop, not the code.")
	emit("")
}

// serveConsole reads owner commands from stdin for the life of the process.
// This replaces DroidPod's in-app controls; nothing remote can reach it.
func (a *App) serveConsole() {
	scanner := bufio.NewScanner(os.Stdin)
	for scanner.Scan() {
		fields := strings.Fields(strings.TrimSpace(scanner.Text()))
		if len(fields) == 0 {
			continue
		}
		switch strings.ToLower(fields[0]) {
		case "help":
			emit("Commands: status | clients | code | rotate | pause | resume | unlock | revoke <client_id> | revoke-all | quit")
		case "status":
			st := a.controlStatus()
			emit("paused=%v clients=%d tokens=%d registered=%d pairing_failures=%d pairing_locked_ms=%d",
				st.Paused, st.ClientCount, st.TokenCount, st.RegisteredCount,
				st.Pairing.Failures, st.Pairing.LockedForMS)
			if a.publicBase != "" {
				emit("MCP URL: %s/mcp", a.publicBase)
			}
			if st.Tailscale != nil {
				emit("tailscale: state=%s online=%v key_expired=%v",
					st.Tailscale.BackendState, st.Tailscale.Online, st.Tailscale.KeyExpired)
			}
		case "clients":
			st := a.controlStatus()
			if len(st.Clients) == 0 {
				emit("No paired clients.")
			}
			for _, c := range st.Clients {
				emit("  %s  %q", c.ClientID, c.ClientName)
			}
		case "code":
			if code, err := a.currentPairingCode(); err == nil {
				emit("Pairing code: %s %s", code[:3], code[3:])
			}
		case "rotate":
			a.rotatePairingCode("rotated by owner")
		case "pause":
			a.setPaused(true)
			emit("Paused: /mcp, new authorizations and token requests are refused until \"resume\".")
		case "resume":
			a.setPaused(false)
			emit("Resumed.")
		case "unlock":
			emit("Pairing lock lifted; cleared %d wrong-code count.", a.unlockPairing())
		case "revoke":
			if len(fields) < 2 {
				emit("Usage: revoke <client_id>  (see \"clients\")")
				continue
			}
			found, tokens, err := a.revokeClient(fields[1])
			emit("revoke %s: found=%v tokens=%d err=%v", fields[1], found, tokens, err)
		case "revoke-all":
			clients, tokens, err := a.revokeAll()
			emit("Revoked everything: %d clients, %d tokens, err=%v. Pair again to reconnect.", clients, tokens, err)
		case "quit", "exit":
			emit("Bye.")
			os.Exit(0)
		default:
			emit("Unknown command %q. Type \"help\".", fields[0])
		}
	}
}
