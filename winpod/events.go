package main

import (
	"fmt"
	"io"
	"log"
	"os"
	"regexp"
	"strings"
	"sync"
)

// On Android, emit() sent tagged marker lines to the app over the same pipe
// as the log. On the PC the console is the UI: emit() prints a plain,
// clearly-marked line for the owner, and the log stays a log. Remote
// callers still cannot forge console output that matters, because nothing
// acts on console text; the owner reads it.

// eventMaxLen bounds one console line.
const eventMaxLen = 2048

// lineWriter serialises whole writes, so a log line and a console line
// never interleave.
type lineWriter struct {
	mu sync.Mutex
	w  io.Writer
}

func (l *lineWriter) Write(p []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.w.Write(p)
}

var processOut = &lineWriter{w: os.Stdout}

func init() { log.SetOutput(processOut) }

// oneLine makes s safe to print as a single line of bounded length.
func oneLine(s string, max int) string {
	s = strings.Map(func(r rune) rune {
		if r < 0x20 || r == 0x7f || r == 0x85 || r == 0x2028 || r == 0x2029 {
			return ' '
		}
		return r
	}, s)
	if len(s) > max {
		s = strings.ToValidUTF8(s[:max], "")
	}
	return s
}

// emit prints one status line for the owner in the console.
func emit(format string, args ...any) {
	msg := oneLine(fmt.Sprintf(format, args...), eventMaxLen)
	_, _ = processOut.Write([]byte(">> " + msg + "\n"))
}

// loginURLPattern is the sign-in link tsnet prints while the node is logged
// out. Only this exact shape is shown to the owner as something to open.
var loginURLPattern = regexp.MustCompile(`https://login\.tailscale\.com/a/[0-9A-Za-z]+`)

// userLogf is tsnet's UserLogf: it logs the line and, when it carries the
// Tailscale sign-in link, prints that link big and clear, because opening
// it is the one thing the owner has to do on first run.
func userLogf(format string, args ...any) {
	line := fmt.Sprintf(format, args...)
	log.Print("[tsnet] " + oneLine(line, eventMaxLen))
	if u := loginURLPattern.FindString(line); u != "" {
		emit("")
		emit("ACTION NEEDED: open this link in your browser and sign in to Tailscale:")
		emit("  %s", u)
		emit("WinPod keeps waiting here until you finish.")
		emit("")
	}
}

// routeLabel names a request path for the log without repeating it: the path
// is the caller's text.
func routeLabel(path string) string {
	switch path {
	case "/", "/health", "/mcp",
		"/oauth/device", "/oauth/verify", "/oauth/register", "/oauth/authorize", "/oauth/token",
		"/.well-known/oauth-protected-resource", "/.well-known/oauth-protected-resource/mcp",
		"/.well-known/oauth-authorization-server", "/.well-known/openid-configuration":
		return path
	}
	return "(other)"
}

// methodLabel does the same for the request method.
func methodLabel(method string) string {
	switch method {
	case "GET", "POST", "DELETE", "OPTIONS", "HEAD", "PUT", "PATCH":
		return method
	}
	return "(other)"
}
