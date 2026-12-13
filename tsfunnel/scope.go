package main

import "strings"

// The two scopes DroidPod knows. Reading covers the screen tree, screenshots,
// app list and notifications; control covers everything that changes
// something on the phone (taps, typing, opening apps and links, replies).
// Control includes reading: an agent cannot act on a screen it cannot see.
const (
	scopeRead    = "phone:read"
	scopeControl = "phone:control"
	scopeFull    = scopeRead + " " + scopeControl
)

// normalizeScope turns a requested scope into what DroidPod grants and shows
// on the consent page. Control must be explicitly requested.
func normalizeScope(raw string) string {
	return normalizeScopeWithDefault(raw, scopeRead)
}

func normalizeScopeWithDefault(raw, fallback string) string {
	read := false
	for _, s := range strings.Fields(raw) {
		switch s {
		case scopeRead:
			read = true
		case scopeControl:
			return scopeFull
		}
	}
	if read {
		return scopeRead
	}
	return fallback
}

// Preserve access already granted to tokens from before scope enforcement;
// new grants are always saved with an explicit, canonical scope.
func scopeAllowsControl(stored string) bool {
	return normalizeScopeWithDefault(stored, scopeFull) == scopeFull
}

// scopeSummary says in plain words what a scope lets a client do, for the
// consent page.
func scopeSummary(scope string) string {
	if scopeAllowsControl(scope) {
		return "it can read and control the screen, and read and reply to notifications"
	}
	return "it can read the screen and notifications, but cannot tap, type, open apps or reply"
}
