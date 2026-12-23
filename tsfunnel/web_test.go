package main

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
)

func TestWebPageIsPlainText(t *testing.T) {
	app, b := newScriptApp(t, func(req bridgeRequest) any {
		return map[string]any{"outcome": outcomeSent, "url": "https://example.com/", "title": "A \"shop\"",
			"facts": "product: Chair | price 5", "page": "▸ Home\n✎ Search\nChair <b> 5"}
	})
	text, isError := callTool(t, app, withCaller(context.Background(), fullCaller), "phone_web",
		map[string]any{"action": "open", "url": "https://example.com"})
	if isError {
		t.Fatal(text)
	}
	head, page, _ := strings.Cut(text, "\n")
	var m map[string]any
	if err := json.Unmarshal([]byte(head), &m); err != nil || m["title"] != `A "shop"` || m["page"] != nil || m["facts"] != nil {
		t.Errorf("head = %s (%v)", head, err)
	}
	if page != "facts:\nproduct: Chair | price 5\n\n▸ Home\n✎ Search\nChair <b> 5" {
		t.Errorf("page = %q", page)
	}
	if b.count("web") != 1 {
		t.Errorf("bridge saw %v", b.list())
	}
}

// A page is read without the screen, so another client's lease is no reason to wait.
func TestWebNeedsNoScreenLease(t *testing.T) {
	app, b := newScriptApp(t, nil)
	other := fullCaller
	other.ClientID = "someone-else"
	callTool(t, app, withCaller(context.Background(), other), "phone_click", map[string]any{"text": "OK"})
	if text, isError := callTool(t, app, withCaller(context.Background(), fullCaller), "phone_web", map[string]any{"action": "read"}); isError {
		t.Errorf("phone_web = %s", text)
	}
	if b.count("web") != 1 {
		t.Errorf("bridge saw %v", b.list())
	}
}
