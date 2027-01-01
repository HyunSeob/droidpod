package main

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"io"
	"net/http"
	"strings"
	"time"
)

const (
	browserChunk     = 512 << 10
	maxBrowserUpload = 512 << 20
)

// A Space-bound upload never enters the general file store. Only Android can
// turn the handle into a selection, in a separate page.upload operation.
func (a *App) stageBrowserFile(ctx context.Context, w http.ResponseWriter, r *http.Request, caller rpcCaller, epoch uint64, started int64, name, expected string) {
	task := r.URL.Query().Get("space_id")
	fail := func(status int, code string) {
		a.recordFileHTTP(caller, "upload", started, false, code)
		writeJSON(w, status, map[string]any{"error": code, "error_code": code})
	}
	if r.ContentLength > maxBrowserUpload {
		fail(http.StatusRequestEntityTooLarge, "file_too_large")
		return
	}
	if !browserID.MatchString(task) || r.ContentLength <= 0 || validateFilename(name) != "" || len(name) > 255 ||
		strings.HasPrefix(strings.ToLower(r.Header.Get("Content-Type")), "multipart/") ||
		expected != "" && !isValidSHA256Hex(expected) {
		fail(http.StatusBadRequest, "invalid_args")
		return
	}

	// Reject unrelated clients before allocating a buffer or reading the body.
	// Android authorizes each chunk again, including on a change of Space.
	b := &a.browser
	b.mu.Lock()
	space, known := b.spaces[task]
	b.mu.Unlock()
	if !known {
		st, pe := a.browserInventory(r.Context(), caller)
		if pe != nil {
			fail(http.StatusConflict, pe.Code)
			return
		}
		if pe = browserIssue(st); pe != nil {
			fail(http.StatusConflict, pe.Code)
			return
		}
		rows, _ := st["spaces"].([]any)
		var found map[string]any
		for _, raw := range rows {
			item, _ := raw.(map[string]any)
			if item["space_id"] == task {
				found = item
				break
			}
		}
		if found == nil {
			fail(http.StatusConflict, "space_lost")
			return
		}
		if found["state"] != "ready" {
			fail(http.StatusConflict, "owner_control")
			return
		}
		space = browserTask{id: task, client: caller.ClientID, state: "ready", started: true}
		known = true
	}
	b.mu.Lock()
	if cached, ok := b.spaces[task]; ok {
		space, known = cached, true
	}
	if !known || space.client != caller.ClientID {
		b.mu.Unlock()
		fail(http.StatusConflict, "space_lost")
		return
	}
	if !space.pending.IsZero() || space.state != "" && space.state != "ready" {
		b.mu.Unlock()
		fail(http.StatusConflict, "owner_control")
		return
	}
	if b.uploads[task] {
		b.mu.Unlock()
		fail(http.StatusConflict, "busy")
		return
	}
	if b.uploads == nil {
		b.uploads = make(map[string]bool)
	}
	b.uploads[task] = true
	b.mu.Unlock()
	defer func() { b.mu.Lock(); delete(b.uploads, task); b.mu.Unlock() }()

	id := "upload_" + randomB64(24)
	// Never hold up an owner claim while waiting on network input. A claim
	// and return between chunks invalidates the rest of this transfer.
	send := func(ctx context.Context, p map[string]any) *phoneError {
		if !a.take.enter(epoch) {
			return browserError("owner_control")
		}
		defer a.take.leave()
		if ctx.Err() != nil || a.callerRevoked(caller) {
			return browserError("unauthorized")
		}
		if a.isPaused() {
			return browserError("server_paused")
		}
		p["space_id"], p["file_id"] = task, id
		_, pe := a.browserCall(ctx, caller, "browser_stage", p)
		return pe
	}
	size := int(r.ContentLength)
	buf := make([]byte, min(browserChunk, size))
	hash := sha256.New()
	rc := http.NewResponseController(w)
	offset := 0
	attempted := false
	defer func() {
		if attempted && offset < size {
			// A disconnected sender no longer has a live request context.
			// Only discard this ID, still subject to epoch and token checks.
			cleanup, cancel := context.WithTimeout(context.WithoutCancel(ctx), 2*time.Second)
			defer cancel()
			send(cleanup, map[string]any{"cancel": true})
		}
	}()
	for offset < size {
		chunk := buf[:min(len(buf), size-offset)]
		timed := a.bodyTimeout > 0 && rc.SetReadDeadline(time.Now().Add(a.bodyTimeout)) == nil
		if _, err := io.ReadFull(r.Body, chunk); err != nil {
			if r.ProtoMajor == 1 {
				w.Header().Set("Connection", "close")
			}
			fail(http.StatusBadRequest, "invalid_args")
			return
		}
		if timed {
			_ = rc.SetReadDeadline(time.Time{})
		}
		hash.Write(chunk)
		if expected != "" && offset+len(chunk) == size && hex.EncodeToString(hash.Sum(nil)) != expected {
			fail(http.StatusBadRequest, "checksum_mismatch")
			return
		}
		attempted = true
		pe := send(ctx, map[string]any{"offset": offset, "size": size, "name": name, "data": base64.RawURLEncoding.EncodeToString(chunk)})
		if pe != nil {
			status := http.StatusConflict
			switch pe.Code {
			case "unauthorized":
				status = http.StatusUnauthorized
			case "server_paused", "storage_error", "bridge_error":
				status = http.StatusServiceUnavailable
			case "file_too_large":
				status = http.StatusRequestEntityTooLarge
			case "invalid_args":
				status = http.StatusBadRequest
			}
			fail(status, pe.Code)
			return
		}
		offset += len(chunk)
	}
	a.recordFileHTTP(caller, "upload", started, true, "")
	writeJSON(w, http.StatusCreated, map[string]any{"ok": true, "file_id": id, "filename": name, "size_bytes": size, "sha256": hex.EncodeToString(hash.Sum(nil))})
}
