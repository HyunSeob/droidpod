package main

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestIconAssetsAreValidAndInSync(t *testing.T) {
	// Keep the embedded PNG identical to the site asset.
	docsPNG, err := os.ReadFile(filepath.Join("..", "docs", "assets", "droidpod-icon.png"))
	if err != nil {
		t.Fatalf("read docs icon: %v", err)
	}
	if !bytes.Equal(droidpodIconPNG, docsPNG) {
		t.Error("tsfunnel/assets/droidpod-icon.png differs from docs/assets/droidpod-icon.png")
	}
	if !bytes.HasPrefix(droidpodIconPNG, []byte{0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'}) {
		t.Error("embedded PNG lacks PNG magic header")
	}
	// Standard ICO header: reserved=0, type=1 (icon), count>=1.
	if len(droidpodFaviconICO) < 22 || !bytes.HasPrefix(droidpodFaviconICO, []byte{0, 0, 1, 0}) {
		t.Error("embedded favicon.ico lacks standard ICO header")
	}
	if !strings.HasPrefix(string(droidpodIconSVG), "<svg ") || !strings.Contains(string(droidpodIconSVG), `xmlns="http://www.w3.org/2000/svg"`) {
		t.Error("embedded favicon.svg is not a standalone SVG")
	}
}

func TestIconRoutes(t *testing.T) {
	app, _, srv := newTestApp(t)

	cases := []struct {
		path     string
		wantType string
		wantBody []byte
	}{
		{"/favicon.ico", "image/x-icon", droidpodFaviconICO},
		{"/favicon.png", "image/png", droidpodIconPNG},
		{"/icon.png", "image/png", droidpodIconPNG},
		{"/apple-touch-icon.png", "image/png", droidpodIconPNG},
		{"/apple-touch-icon-precomposed.png", "image/png", droidpodIconPNG},
		{"/favicon.svg", "image/svg+xml", droidpodIconSVG},
		{"/icon.svg", "image/svg+xml", droidpodIconSVG},
	}

	// Icons stay reachable even while paused so connector cards keep rendering.
	app.setPaused(true)

	for _, tc := range cases {
		resp, err := http.Get(srv.URL + tc.path)
		if err != nil {
			t.Fatalf("GET %s: %v", tc.path, err)
		}
		body, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			t.Errorf("GET %s = %d, want 200", tc.path, resp.StatusCode)
		}
		if got := resp.Header.Get("Content-Type"); got != tc.wantType {
			t.Errorf("GET %s Content-Type = %q, want %q", tc.path, got, tc.wantType)
		}
		if got := resp.Header.Get("Access-Control-Allow-Origin"); got != "*" {
			t.Errorf("GET %s CORS = %q, want *", tc.path, got)
		}
		if !bytes.Equal(body, tc.wantBody) {
			t.Errorf("GET %s body length = %d, want %d", tc.path, len(body), len(tc.wantBody))
		}

		headReq, _ := http.NewRequest(http.MethodHead, srv.URL+tc.path, nil)
		headResp, err := http.DefaultClient.Do(headReq)
		if err != nil {
			t.Fatalf("HEAD %s: %v", tc.path, err)
		}
		headBody, _ := io.ReadAll(headResp.Body)
		headResp.Body.Close()
		if headResp.StatusCode != http.StatusOK {
			t.Errorf("HEAD %s = %d, want 200", tc.path, headResp.StatusCode)
		}
		if len(headBody) != 0 {
			t.Errorf("HEAD %s returned %d bytes, want empty body", tc.path, len(headBody))
		}

		postResp, err := http.Post(srv.URL+tc.path, "text/plain", nil)
		if err != nil {
			t.Fatalf("POST %s: %v", tc.path, err)
		}
		postResp.Body.Close()
		if postResp.StatusCode != http.StatusMethodNotAllowed {
			t.Errorf("POST %s = %d, want 405", tc.path, postResp.StatusCode)
		}
		if got := postResp.Header.Get("Allow"); got != "GET, HEAD" {
			t.Errorf("POST %s Allow = %q, want GET, HEAD", tc.path, got)
		}
	}
}

func TestMCPInitializeOverHTTPUsesSameOriginIcons(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	access, _ := issueToken(t, srv, clientID)

	req, _ := http.NewRequest(http.MethodPost, srv.URL+"/mcp", strings.NewReader(`{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}`))
	req.Header.Set("Authorization", "Bearer "+access)
	req.Header.Set("Content-Type", "application/json")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("initialize status = %d", resp.StatusCode)
	}
	var payload struct {
		Result struct {
			ServerInfo struct {
				Name        string `json:"name"`
				Title       string `json:"title"`
				Version     string `json:"version"`
				Description string `json:"description"`
				WebsiteURL  string `json:"websiteUrl"`
				Icons       []struct {
					Src      string   `json:"src"`
					MimeType string   `json:"mimeType"`
					Sizes    []string `json:"sizes"`
				} `json:"icons"`
			} `json:"serverInfo"`
		} `json:"result"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&payload); err != nil {
		t.Fatal(err)
	}
	info := payload.Result.ServerInfo
	if info.Name != "droidpod" || info.Title != serverTitle || info.Version != serverVersion || info.WebsiteURL != serverWebsiteURL {
		t.Fatalf("unexpected serverInfo: %+v", info)
	}
	if len(info.Icons) != 2 {
		t.Fatalf("serverInfo.icons = %+v, want 2 icons", info.Icons)
	}
	if !strings.HasSuffix(info.Icons[0].Src, "/icon.png") || info.Icons[0].MimeType != "image/png" {
		t.Errorf("icons[0] = %+v, want same-origin /icon.png", info.Icons[0])
	}
	if !strings.HasSuffix(info.Icons[1].Src, "/favicon.svg") || info.Icons[1].MimeType != "image/svg+xml" {
		t.Errorf("icons[1] = %+v, want same-origin /favicon.svg", info.Icons[1])
	}
}

func TestConsentAndOwnerPagesLinkIcons(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	form := authorizeForm(clientID, "")
	form.Del("pairing_code")

	resp, err := http.Get(srv.URL + "/oauth/authorize?" + form.Encode())
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	page := string(body)
	for _, want := range []string{
		`<link rel="icon" type="image/png" href="/icon.png">`,
		`<link rel="icon" type="image/svg+xml" href="/favicon.svg">`,
		`<link rel="apple-touch-icon" href="/apple-touch-icon.png">`,
	} {
		if !strings.Contains(page, want) {
			t.Errorf("consent page missing %s", want)
		}
	}
}
