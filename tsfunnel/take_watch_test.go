package main

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// watchPhone answers a watching browser the way the app does.
func watchPhone(phone *videoPhone, refuse *atomic.Value) func(bridgeRequest) any {
	return func(req bridgeRequest) any {
		if req.Action != "take_watch" {
			return nil
		}
		if code, _ := refuse.Load().(string); code != "" {
			return map[string]string{"error_code": code}
		}
		return phone.answer(bridgeRequest{Action: "take_frame", Params: map[string]any{
			"video": true, "video_after": req.Params["after"]}})
	}
}

type watchTest struct {
	*App
	phone  *videoPhone
	refuse atomic.Value
	cookie *http.Cookie
	srv    *httptest.Server
}

func newWatchTest(t *testing.T) *watchTest {
	t.Helper()
	w := &watchTest{phone: &videoPhone{}}
	phone := watchPhone(w.phone, &w.refuse)
	w.App = takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "status" {
			return map[string]any{"screen_on": true}
		}
		return phone(req)
	})
	w.srv = httptest.NewUnstartedServer(w.App)
	w.srv.EnableHTTP2 = true
	w.srv.StartTLS()
	t.Cleanup(w.srv.Close)
	w.publicBase = w.srv.URL
	w.signIn()
	return w
}

func (w *watchTest) signIn() {
	rec := httptest.NewRecorder()
	w.issueOwnerSession(rec, httptest.NewRequest("POST", w.srv.URL, nil), "test")
	w.cookie = ownerCookie(rec.Result())
}

func (w *watchTest) watch(t *testing.T, body string, want int) io.Reader {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	t.Cleanup(cancel)
	req, err := http.NewRequestWithContext(ctx, "POST", w.srv.URL+"/take/api/watch", strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Origin", w.srv.URL)
	if w.cookie != nil {
		req.AddCookie(w.cookie)
	}
	resp, err := w.srv.Client().Do(req)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { resp.Body.Close() })
	if resp.StatusCode != want || resp.Header.Get("Cache-Control") != "no-store" {
		t.Fatalf("%s %v, want %d", resp.Status, resp.Header, want)
	}
	return resp.Body
}

// readWatchEnd skips pictures until the server says why it ends, and checks
// that nothing follows.
func readWatchEnd(t *testing.T, r io.Reader) string {
	t.Helper()
	for {
		code := readWatchCode(t, r)
		if code == "" {
			continue
		}
		if rest, err := io.ReadAll(r); err != nil || len(rest) != 0 {
			t.Fatalf("%d bytes after %s: %v", len(rest), code, err)
		}
		return code
	}
}

func readWatchCode(t *testing.T, r io.Reader) string {
	t.Helper()
	var sizes [2]uint32
	if err := binary.Read(r, binary.BigEndian, &sizes); err != nil {
		t.Fatal(err)
	}
	raw := make([]byte, sizes[0]+sizes[1])
	if _, err := io.ReadFull(r, raw); err != nil {
		t.Fatal(err)
	}
	var record struct {
		Error string `json:"error"`
	}
	if err := json.Unmarshal(raw[:sizes[0]], &record); err != nil {
		t.Fatal(err)
	}
	return record.Error
}

const watchVideo = `{"video":true}`

func TestWatchLeavesThePhoneToTheAgent(t *testing.T) {
	w := newWatchTest(t)
	w.phone.moving.Store(true)
	epoch := w.take.epoch.Load()
	// An agent call that is already running neither waits for the viewer nor delays it.
	if !w.take.enter(epoch) {
		t.Fatal("no agent call")
	}
	body := w.watch(t, watchVideo, 200)
	first, pixels := readTakeBinary(t, body)
	if !first.Key || string(pixels) != "key" {
		t.Fatalf("first record %+v %q", first, pixels)
	}
	w.take.leave()
	start := time.Now()
	for range 10 {
		if next, pixels := readTakeBinary(t, body); next.Units == nil || string(pixels) != "move" {
			t.Fatalf("moving screen: %+v %q", next, pixels)
		}
	}
	if took := time.Since(start); took > 2*time.Second {
		t.Fatalf("ten pictures took %v", took)
	}
	if w.take.epoch.Load() != epoch || !w.take.enter(epoch) {
		t.Fatal("watching blocked the agents")
	}
	w.take.leave()
	// takeTestApp fails the test on any other phone request, such as an input.
	if w.phone.still.Load() != 0 {
		t.Fatal("watching asked for a screenshot")
	}
}

func TestStatusSaysWhetherThePhoneHasVideo(t *testing.T) {
	has, probes := true, 0
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action != "take_watch" {
			return nil
		}
		if req.Params["probe"] != true {
			t.Error("the page started the video by itself")
		}
		probes++
		return map[string]bool{"ok": has}
	})
	video := func(m takeMessage) any { return takeDo(t, a, "status", m, "").(map[string]any)["video"] }
	if video(takeMessage{Video: true}) != true || video(takeMessage{Video: true, Request: takeLink(t, a)}) != true {
		t.Fatal("no video offered")
	}
	has = false
	if video(takeMessage{Video: true}) != false {
		t.Fatal("video offered while it is off")
	}
	asked := probes
	if video(takeMessage{}) != nil {
		t.Fatal("video offered to a browser that cannot decode it")
	}
	takeClaim(t, a, "")
	if video(takeMessage{Video: true}) != nil || probes != asked {
		t.Fatal("asked the phone while an owner is in control")
	}
}

func TestWatchNeedsTheOwnerAndVideo(t *testing.T) {
	w := newWatchTest(t)
	w.watch(t, `{}`, 400)
	w.cookie = nil
	w.watch(t, watchVideo, 401)
	if w.phone.asked.Load() != 0 {
		t.Fatal("the phone was asked")
	}
}

func TestWatchEndsWhenThePhoneChangesHands(t *testing.T) {
	for want, end := range map[string]func(*watchTest){
		"owner_control": func(w *watchTest) { w.takeOperation(context.Background(), "claim", "second", takeMessage{}) },
		"server_paused": func(w *watchTest) { w.setPaused(true) },
		"unauthorized":  func(w *watchTest) { w.endOwnerSessions("") },
	} {
		t.Run(want, func(t *testing.T) {
			w := newWatchTest(t)
			w.phone.moving.Store(true)
			body := w.watch(t, watchVideo, 200)
			readTakeBinary(t, body)
			end(w)
			if got := readWatchEnd(t, body); got != want {
				t.Fatalf("got %q", got)
			}
			asked := w.phone.asked.Load()
			status := 409
			if want == "unauthorized" {
				status = 401
			}
			w.watch(t, watchVideo, status)
			if w.phone.asked.Load() != asked {
				t.Fatal("the phone was asked again")
			}
		})
	}
}

// A watch that waits a second for a locked phone must not miss that someone had
// the phone meanwhile, or that it was paused.
func TestAWaitingWatchDoesNotOutliveAnInterruption(t *testing.T) {
	epoch := int64(7)
	for name, c := range map[string]struct {
		want      string
		interrupt func(*testing.T, *watchTest)
	}{
		"take and return": {"owner_control", func(t *testing.T, w *watchTest) {
			m, code := w.takeOperation(context.Background(), "claim", "second", takeMessage{})
			if code != "" {
				t.Fatal(code)
			}
			end := takeMessage{Session: m.(map[string]string)["session"]}
			if _, code := w.takeOperation(context.Background(), "release", "second", end); code != "" {
				t.Fatal(code)
			}
		}},
		"pause and resume": {"server_paused", func(_ *testing.T, w *watchTest) {
			w.setPaused(true)
			w.setPaused(false)
		}},
		// The app reports only the new number when it resumed before the next poll.
		"a pause between two polls": {"server_paused", func(_ *testing.T, w *watchTest) {
			w.syncPause(false, &epoch)
		}},
	} {
		t.Run(name, func(t *testing.T) {
			w := newWatchTest(t)
			w.refuse.Store("device_locked")
			body := w.watch(t, watchVideo, 200)
			if got := readWatchCode(t, body); got != "device_locked" {
				t.Fatalf("got %q", got)
			}
			c.interrupt(t, w)
			if w.take.blocked() || w.isPaused() {
				t.Fatal("the interruption is not over")
			}
			w.refuse.Store("")
			asked := w.phone.asked.Load()
			if got := readWatchCode(t, body); got != c.want {
				t.Fatalf("got %q, want %q", got, c.want)
			}
			if rest, err := io.ReadAll(body); err != nil || len(rest) != 0 || w.phone.asked.Load() != asked {
				t.Fatalf("the watch went on: %d bytes, %v", len(rest), err)
			}
			// Watching again is the owner's own decision.
			if first, _ := readTakeBinary(t, w.watch(t, watchVideo, 200)); !first.Key {
				t.Fatalf("a new watch: %+v", first)
			}
		})
	}
}

func TestWatchDropsAPictureTakenWhileThePhoneChangedHands(t *testing.T) {
	w := newWatchTest(t)
	inner := w.phone
	var once atomic.Bool
	w.App = takeTestApp(t, func(req bridgeRequest) any {
		if req.Action != "take_watch" {
			return nil
		}
		if once.CompareAndSwap(false, true) {
			w.App.takeOperation(context.Background(), "claim", "second", takeMessage{})
		}
		return watchPhone(inner, &w.refuse)(req)
	})
	w.srv.Config.Handler = w.App
	w.publicBase = w.srv.URL
	w.signIn()
	if code := readWatchCode(t, w.watch(t, watchVideo, 200)); code != "owner_control" {
		t.Fatalf("got %q", code)
	}
}

func TestWatchFollowsTheNewestBrowser(t *testing.T) {
	w := newWatchTest(t)
	w.phone.moving.Store(true)
	old := w.watch(t, watchVideo, 200)
	readTakeBinary(t, old)
	current := w.watch(t, watchVideo, 200)
	if got := readWatchEnd(t, old); got != "busy" {
		t.Fatalf("got %q", got)
	}
	if first, _ := readTakeBinary(t, current); !first.Key {
		t.Fatalf("the new browser did not start with a key picture: %+v", first)
	}
}

func TestWatchWaitsForAScreenItMayShow(t *testing.T) {
	w := newWatchTest(t)
	w.refuse.Store("screen_off")
	body := w.watch(t, watchVideo, 200)
	if got := readWatchCode(t, body); got != "screen_off" {
		t.Fatalf("got %q", got)
	}
	w.refuse.Store("")
	for {
		if got := readWatchCode(t, body); got == "" {
			return
		}
	}
}
