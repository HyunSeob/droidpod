//go:build !windows

package main

// Non-Windows stub backend. WinPod's desktop control is Windows-only, but
// the OAuth/MCP machinery is platform-neutral; this stub lets the server
// build and run its tests (and a local smoke test of pairing) on Linux.

import (
	"os"
	"runtime"
)

var platformOSName = runtime.GOOS

func platformSetConsoleTitle(string) {}

func unsupported() error {
	return notSent("unsupported", "WinPod desktop control needs Windows; this build is running on %s", runtime.GOOS)
}

func platformStatus() pcInfo {
	host, _ := os.Hostname()
	return pcInfo{Hostname: host, OSVersion: runtime.GOOS}
}

func platformListWindows() []windowInfo { return nil }

func platformScreenshot(maxWidth, quality int) (map[string]any, error) {
	return nil, unsupported()
}

func platformClick(x, y int, button string, double bool) error { return unsupported() }
func platformScroll(x, y, delta int, horizontal bool) error    { return unsupported() }
func platformType(text string) error                           { return unsupported() }
func platformKey(combo string) error                           { return unsupported() }
func platformOpenApp(app string) error                         { return unsupported() }
func platformOpenURL(url string) error                         { return unsupported() }
