package main

import (
	"encoding/base64"
	"fmt"
	"sync/atomic"
	"testing"
	"time"
)

// videoPhone answers frame requests the way the app does: a key picture first,
// then a changed one per request while moving is set.
type videoPhone struct {
	asked  atomic.Int64
	still  atomic.Int64 // JPEG requests
	moving atomic.Bool
	early  atomic.Bool
}

func (p *videoPhone) answer(req bridgeRequest) any {
	if req.Action != "take_frame" {
		return nil
	}
	if req.Params["video"] != true {
		p.still.Add(1)
		return nil
	}
	p.asked.Add(1)
	after := int(req.Params["video_after"].(float64))
	out := map[string]any{"screenshot_id": "v", "image_width": 720, "image_height": 1520, "video_cursor": after + 1}
	if p.early.Load() {
		out["before_input"] = true
	}
	switch {
	case after == 0:
		out["key"], out["units"], out["base64"] = true, []int{2, 1}, base64.StdEncoding.EncodeToString([]byte("key"))
	case p.moving.Load():
		out["units"], out["base64"] = []int{4}, base64.StdEncoding.EncodeToString([]byte("move"))
	default:
		out["unchanged"], out["video_cursor"] = true, after
	}
	return out
}

func TestTakeVideoStream(t *testing.T) {
	phone := &videoPhone{}
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "take_frame" && req.Params["video"] != true {
			phone.still.Add(1)
			return map[string]any{"base64": base64.StdEncoding.EncodeToString([]byte("jpeg")), "screenshot_id": "j", "image_width": 540, "image_height": 1140}
		}
		return phone.answer(req)
	})
	view, post := takeBrowser(t, a)
	view.Binary, view.Video = true, true
	body := post("stream", view, 200).Body

	first, pixels := readTakeBinary(t, body)
	if !first.Key || first.Units == nil || fmt.Sprint(*first.Units) != "[2 1]" || string(pixels) != "key" {
		t.Fatalf("first record %+v %q", first, pixels)
	}
	phone.moving.Store(true)
	start := time.Now()
	for range 10 {
		next, pixels := readTakeBinary(t, body)
		if next.Key || next.Units == nil || string(pixels) != "move" {
			t.Fatalf("moving screen: %+v %q", next, pixels)
		}
	}
	// Ten accessibility screenshots would take more than three seconds.
	if took := time.Since(start); took > 2*time.Second {
		t.Fatalf("ten pictures took %v", took)
	}

	// A browser that cannot decode it continues with complete JPEGs.
	post("still", takeMessage{Session: "other"}, 409)
	post("still", view, 200)
	for {
		next, pixels := readTakeBinary(t, body)
		if next.Units != nil {
			continue
		}
		if string(pixels) != "jpeg" || next.PatchHeight != 0 {
			t.Fatalf("after giving up video: %+v %q", next, pixels)
		}
		break
	}
	asked := phone.asked.Load()
	readTakeBinary(t, body)
	if phone.asked.Load() != asked {
		t.Fatal("still asking for video")
	}
}

func TestTakeVideoNeedsABinaryViewerThatAsksForIt(t *testing.T) {
	for _, m := range []takeMessage{{Binary: true}, {Video: true}} {
		phone := &videoPhone{}
		a := takeTestApp(t, phone.answer)
		view, post := takeBrowser(t, a)
		view.Binary, view.Video = m.Binary, m.Video
		post("stream", view, 200)
		for deadline := time.Now().Add(3 * time.Second); phone.still.Load() == 0; {
			if time.Now().After(deadline) {
				t.Fatal("no frame request")
			}
			time.Sleep(5 * time.Millisecond)
		}
		if phone.asked.Load() != 0 {
			t.Fatalf("video sent to %+v", m)
		}
	}
}

func TestTakeVideoShowsAnInputOnlyInLaterPictures(t *testing.T) {
	phone := &videoPhone{}
	a := takeTestApp(t, phone.answer)
	view, post := takeBrowser(t, a)
	view.Binary, view.Video = true, true
	body := post("stream", view, 200).Body
	readTakeBinary(t, body)

	phone.early.Store(true)
	view.Action, view.ScreenshotID, view.Seq = "tap", "v", 1
	post("input", view, 200)
	phone.moving.Store(true)
	for range 3 {
		if next, _ := readTakeBinary(t, body); next.Sequence != 0 {
			t.Fatalf("a picture from before the tap counts as its result: %+v", next)
		}
	}
	phone.early.Store(false)
	for i := 0; ; i++ {
		if next, _ := readTakeBinary(t, body); next.Sequence == 1 {
			break
		}
		if i > 5 {
			t.Fatal("no result of the tap")
		}
	}
}

func TestTakeVideoStaysQuietOnAStillScreen(t *testing.T) {
	phone := &videoPhone{}
	a := takeTestApp(t, phone.answer)
	view, post := takeBrowser(t, a)
	view.Binary, view.Video = true, true
	body := post("stream", view, 200).Body
	readTakeBinary(t, body)
	start := time.Now()
	// The viewer still hears from the phone often enough to know it is there.
	first, _ := readTakeBinary(t, body)
	second, _ := readTakeBinary(t, body)
	if !first.Unchanged || !second.Unchanged || time.Since(start) < 1500*time.Millisecond {
		t.Fatalf("records after %v: %+v %+v", time.Since(start), first, second)
	}
	if n := phone.asked.Load(); n > 25 {
		t.Fatalf("asked %d times in two still seconds", n)
	}
}

func TestTakeVideoAnswersAreChecked(t *testing.T) {
	units := func(n ...int) *[]int { return &n }
	image := func(n int) string { return base64.StdEncoding.EncodeToString(make([]byte, n)) }
	video := takeMessage{Video: true, videoAfter: 1}
	for name, c := range map[string]struct {
		m    takeMessage
		f    takeFrame
		want bool
	}{
		"a JPEG":               {video, takeFrame{Image: image(3)}, true},
		"JPEG with units":      {video, takeFrame{Image: image(3), Units: units(3)}, false},
		"next picture":         {video, takeFrame{Image: image(7), Units: units(3, 4), VideoCursor: 2}, true},
		"no padding, one less": {video, takeFrame{Image: "AQID", Units: units(2), VideoCursor: 2}, false},
		"two less":             {video, takeFrame{Image: "AQID", Units: units(1), VideoCursor: 2}, false},
		"padding, one more":    {video, takeFrame{Image: "AQI=", Units: units(3), VideoCursor: 2}, false},
		"padding, one less":    {video, takeFrame{Image: "AQI=", Units: units(1), VideoCursor: 2}, false},
		"padding, exact":       {video, takeFrame{Image: "AQ==", Units: units(1), VideoCursor: 2}, true},
		"a repeat":             {video, takeFrame{Image: image(7), Units: units(3, 4), Repeats: 2, VideoCursor: 2}, true},
		"too many repeats":     {video, takeFrame{Image: image(7), Units: units(3, 4), Repeats: 3, VideoCursor: 2}, false},
		"fewer than none":      {video, takeFrame{Image: image(7), Units: units(3, 4), Repeats: -1, VideoCursor: 2}, false},
		"repeats of nothing":   {video, takeFrame{Unchanged: true, Repeats: 1, VideoCursor: 1}, false},
		"JPEG with repeats":    {video, takeFrame{Image: image(3), Repeats: 1}, false},
		"still screen":         {video, takeFrame{Unchanged: true, VideoCursor: 1}, true},
		"not asked for":        {takeMessage{}, takeFrame{Image: image(3), Units: units(3), Key: true, VideoCursor: 1}, false},
		"start without a key":  {takeMessage{Video: true}, takeFrame{Image: image(3), Units: units(3), VideoCursor: 1}, false},
		"start with a key":     {takeMessage{Video: true}, takeFrame{Image: image(3), Units: units(3), Key: true, VideoCursor: 1}, true},
		"sizes do not add up":  {video, takeFrame{Image: image(9), Units: units(3), VideoCursor: 2}, false},
		"empty unit":           {video, takeFrame{Image: image(3), Units: units(3, 0), VideoCursor: 2}, false},
		"no units":             {video, takeFrame{Image: image(3), Units: units(), VideoCursor: 2}, false},
		"patch of a video":     {video, takeFrame{Image: image(3), Units: units(3), VideoCursor: 2, PatchHeight: 4}, false},
		"unchanged with a key": {video, takeFrame{Unchanged: true, Key: true, VideoCursor: 2}, false},
	} {
		if got := c.f.validVideo(c.m); got != c.want {
			t.Errorf("%s: got %v", name, got)
		}
	}
}
