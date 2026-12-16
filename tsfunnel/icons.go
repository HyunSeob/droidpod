package main

import (
	"context"
	_ "embed"
	"net/http"
	"strconv"
)

const (
	serverTitle          = "DroidPod"
	serverDescription    = "Turn a spare Android phone into a remote MCP server. Read screens, operate apps, reply to alerts."
	serverWebsiteURL     = "https://hyunseob.github.io/droidpod/"
	defaultServerIconURL = "https://hyunseob.github.io/droidpod/assets/droidpod-icon.png"
)

//go:embed assets/droidpod-icon.png
var droidpodIconPNG []byte

//go:embed assets/favicon.ico
var droidpodFaviconICO []byte

//go:embed assets/favicon.svg
var droidpodIconSVG []byte

type baseURLCtxKey struct{}

func withBaseURL(ctx context.Context, base string) context.Context {
	if base == "" {
		return ctx
	}
	return context.WithValue(ctx, baseURLCtxKey{}, base)
}

func baseURLFromContext(ctx context.Context) string {
	if ctx == nil {
		return ""
	}
	s, _ := ctx.Value(baseURLCtxKey{}).(string)
	return s
}

// serverIcons returns the MCP serverInfo.icons list (2025-11-25 spec).
// Over HTTP it prefers same-origin URLs served by this phone so clients that
// restrict icons to the server's own origin can render them without an
// external fetch; when no request host is known, it falls back to the static
// project icon URL recorded in server.json.
func (a *App) serverIcons(ctx context.Context) []map[string]any {
	base := baseURLFromContext(ctx)
	if base == "" && a != nil {
		base = a.publicBase
	}
	if base != "" {
		return []map[string]any{
			{
				"src":      base + "/icon.png",
				"mimeType": "image/png",
				"sizes":    []string{"512x512"},
			},
			{
				"src":      base + "/favicon.svg",
				"mimeType": "image/svg+xml",
				"sizes":    []string{"any"},
			},
		}
	}
	return []map[string]any{
		{
			"src":      defaultServerIconURL,
			"mimeType": "image/png",
			"sizes":    []string{"512x512"},
		},
	}
}

func serveIcon(w http.ResponseWriter, r *http.Request, contentType string, data []byte) {
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		w.Header().Set("Allow", "GET, HEAD")
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"error": "method_not_allowed"})
		return
	}
	setCORS(w)
	h := w.Header()
	h.Set("Content-Type", contentType)
	h.Set("Content-Length", strconv.Itoa(len(data)))
	h.Set("Cache-Control", "public, max-age=86400")
	h.Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(http.StatusOK)
	if r.Method == http.MethodHead {
		return
	}
	_, _ = w.Write(data)
}
