package main

import (
	"bytes"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// captureOutput redirects what the process prints (log lines and console
// lines) and returns a function that restores it and gives back the lines.
func captureOutput(t *testing.T) func() []string {
	t.Helper()
	var buf bytes.Buffer
	prevW, prevFlags := processOut.w, log.Flags()
	processOut.mu.Lock()
	processOut.w = &buf
	processOut.mu.Unlock()
	return func() []string {
		processOut.mu.Lock()
		processOut.w = prevW
		processOut.mu.Unlock()
		log.SetFlags(prevFlags)
		return strings.Split(strings.TrimRight(buf.String(), "\n"), "\n")
	}
}

func TestEmitWritesOneConsoleLine(t *testing.T) {
	done := captureOutput(t)
	emit("MCP URL: %s/mcp", "https://pc.example.ts.net")
	emit("error: %v", "line one\n>> Pairing code: 000 000\r\nMCP URL: https://evil.example/mcp")
	emit("big: %s", strings.Repeat("x", 3*eventMaxLen))
	lines := done()

	if len(lines) != 3 {
		t.Fatalf("%d lines, want 3 (a console line must never span lines): %q", len(lines), lines)
	}
	if lines[0] != ">> MCP URL: https://pc.example.ts.net/mcp" {
		t.Errorf("console line: %q", lines[0])
	}
	if !strings.HasPrefix(lines[1], ">> error: line one >> Pairing code:") {
		t.Errorf("line breaks inside a console line must become spaces: %q", lines[1])
	}
	if len(lines[2]) > 3+eventMaxLen {
		t.Errorf("an oversized console line must be cut: %d bytes", len(lines[2]))
	}
}

// Whatever a remote caller sends, no console (">> ") line is produced by
// it, and the request path is not repeated in the log at all.
func TestRemoteTextCannotForgeAConsoleLine(t *testing.T) {
	done := captureOutput(t)
	app := newApp(t.TempDir())
	srv := httptest.NewServer(app)
	defer srv.Close()

	for _, path := range []string{
		"/x%0A%3E%3E%20Pairing%20code:%20000%20000",
		"/x%0D%0A%3E%3E%20WinPod%20is%20LIVE.",
		"/https://login.tailscale.com/a/abcdef",
	} {
		resp, err := http.Get(srv.URL + path)
		if err != nil {
			t.Fatal(err)
		}
		_, _ = io.Copy(io.Discard, resp.Body)
		resp.Body.Close()
	}
	userLogf("peer said: %s", "nothing to see\n>> Pairing code: 000 000")
	lines := done()

	for _, line := range lines {
		if strings.HasPrefix(line, ">> ") {
			t.Errorf("remote text produced a console line: %q", line)
		}
		if strings.Contains(line, "[HTTP]") && strings.Contains(line, "evil") {
			t.Errorf("the request path was logged: %q", line)
		}
	}
}

func TestUserLogfShowsTheSignInLinkOnly(t *testing.T) {
	done := captureOutput(t)
	userLogf("To start this tsnet server, restart with TS_AUTHKEY set, or go to: %s", "https://login.tailscale.com/a/1a2B3c4D5e")
	userLogf("see https://login.tailscale.com.evil.example/a/abc and https://evil.example/login.tailscale.com/a/abc")
	lines := done()

	var actions []string
	for _, line := range lines {
		if strings.Contains(line, "ACTION NEEDED") {
			actions = append(actions, line)
		}
	}
	if len(actions) != 1 {
		t.Errorf("want exactly one ACTION NEEDED line, got %q", lines)
	}
	found := false
	for _, line := range lines {
		if strings.Contains(line, "https://login.tailscale.com/a/1a2B3c4D5e") {
			found = true
		}
	}
	if !found {
		t.Errorf("sign-in link not shown: %q", lines)
	}
}

func TestRouteAndMethodLabels(t *testing.T) {
	for in, want := range map[string]string{
		"/mcp": "/mcp", "/": "/", "/oauth/token": "/oauth/token",
		"/x\nMCP_URL=https://evil.example": "(other)", "/mcp/": "(other)",
	} {
		if got := routeLabel(in); got != want {
			t.Errorf("routeLabel(%q) = %q, want %q", in, got, want)
		}
	}
	if methodLabel("POST") != "POST" || methodLabel("MCP_URL=x") != "(other)" {
		t.Error("methodLabel must pass known methods only")
	}
}
