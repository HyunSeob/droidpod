package main

import "strings"

const (
	scopeRead      = "phone:read"
	scopeControl   = "phone:control"
	scopeFull      = scopeRead + " " + scopeControl
	browserRead    = "browser:read"
	browserControl = "browser:control"
	browserFull    = browserRead + " " + browserControl
)

type grants struct{ phone, phoneControl, browser, browserControl bool }

func parseScopes(raw string) (g grants, valid bool) {
	valid = true
	for _, s := range strings.Fields(raw) {
		switch s {
		case scopeRead:
			g.phone = true
		case scopeControl:
			g.phone, g.phoneControl = true, true
		case browserRead:
			g.browser = true
		case browserControl:
			g.browser, g.browserControl = true, true
		default:
			valid = false
		}
	}
	return
}
func (g grants) scope() string {
	var out []string
	if g.phone {
		out = append(out, scopeRead)
	}
	if g.phoneControl {
		out = append(out, scopeControl)
	}
	if g.browser {
		out = append(out, browserRead)
	}
	if g.browserControl {
		out = append(out, browserControl)
	}
	return strings.Join(out, " ")
}
func (g grants) reads() string {
	g.phoneControl, g.browser, g.browserControl = false, false, false
	return g.scope()
}
func (g grants) permits(target string, control bool) bool {
	switch target {
	case "phone":
		return g.phone && (!control || g.phoneControl)
	case "browser":
		return g.browser && (!control || g.browserControl)
	case "both":
		return g.permits("phone", control) && g.permits("browser", control)
	}
	return false
}
func (g grants) targets() []string {
	var out []string
	for _, target := range []string{"phone", "browser"} {
		if g.permits(target, false) {
			out = append(out, target)
		}
	}
	return out
}

// Only established phone grants have the historical no-scope default.
// New requests must first pass parseScopes. Device Flow defaults to read.
func storedGrants(raw string) grants {
	g, _ := parseScopes(raw)
	if !g.phone && !g.browser {
		g.phone, g.phoneControl = true, true
	}
	return g
}
func normalizeScope(raw string) string   { return storedGrants(raw).scope() }
func scopeAllowsControl(raw string) bool { return storedGrants(raw).phoneControl }
func resolveGrantedScope(requested, chosen string) (string, bool) {
	g := storedGrants(requested)
	switch strings.TrimSpace(chosen) {
	case "", g.scope():
		return g.scope(), true
	case g.reads():
		return g.reads(), true
	}
	return "", false
}

// A pre-scope record could contain arbitrary caller strings. Even a literal
// browser:control there is not evidence of consent, including on refresh.
func (r TokenRecord) grantedScope() (string, bool) {
	g, _ := parseScopes(r.Scope)
	if r.BrowserConsent || !g.browser {
		return r.Scope, true
	}
	if !g.phone {
		return "", false
	}
	g.browser, g.browserControl = false, false
	return g.scope(), true
}
