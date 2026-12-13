package main

import "strings"

// The two scopes WinPod knows. Reading covers screenshots and the window list; control covers
// everything that changes
// something on the PC (clicks, typing, opening apps and links).
// Control includes reading: an agent cannot act on a screen it cannot see.
const (
	scopeRead    = "pc:read"
	scopeControl = "pc:control"
	scopeFull    = scopeRead + " " + scopeControl
)

// normalizeScope turns a requested scope into what WinPod will grant and
// show on the consent page. Values it does not know are dropped. A request
// that names neither scope gets full access, which is what a client that
// sends no scope has always been given.
func normalizeScope(raw string) string {
	read, control := false, false
	for _, s := range strings.Fields(raw) {
		switch s {
		case scopeRead:
			read = true
		case scopeControl:
			control = true
		}
	}
	if control || !read {
		return scopeFull
	}
	return scopeRead
}

// scopeAllowsControl reports whether a token with this stored scope may use
// the tools that change something. Tokens issued before scopes were enforced
// carry whatever the client asked for, so the stored value is normalized the
// same way a new request is.
func scopeAllowsControl(stored string) bool {
	return normalizeScope(stored) == scopeFull
}

// scopeSummary says in plain words what a scope lets a client do, for the
// consent page.
func scopeSummary(scope string) string {
	if scopeAllowsControl(scope) {
		return "it can see the screen and control the mouse and keyboard"
	}
	return "it can see the screen and list windows, but cannot click, type or open apps"
}
