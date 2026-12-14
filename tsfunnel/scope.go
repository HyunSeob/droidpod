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

// requestedScope keeps an unspecified request distinct from explicit read-only.
// Both default to read-only, but only the former may opt into control.
func requestedScope(raw string) string {
	scope := ""
	for _, s := range strings.Fields(raw) {
		switch s {
		case scopeRead:
			scope = scopeRead
		case scopeControl:
			return scopeFull
		}
	}
	return scope
}

// Tokens issued before scope enforcement can contain empty or unrelated scopes.
// Preserve those existing grants. New approvals always store an explicit scope.
func scopeAllowsControl(stored string) bool {
	return requestedScope(stored) != scopeRead
}
