package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"regexp"
	"sync"
	"time"
)

const releasesTagBaseURL = "https://github.com/HyunSeob/droidpod/releases/tag/v"

var strictSemverPattern = regexp.MustCompile(`^(0|[1-9]\d{0,5})\.(0|[1-9]\d{0,5})\.(0|[1-9]\d{0,5})$`)

// releaseURL builds the canonical GitHub release page URL for a strict X.Y.Z
// semver string, or returns "" if version is not valid semver.
func releaseURL(version string) string {
	if !strictSemverPattern.MatchString(version) {
		return ""
	}
	return releasesTagBaseURL + version
}

// updateNotice is what the app adds to an answer while there is a newer
// DroidPod release that a client may install or pass on.
type updateNotice struct {
	Current string `json:"current"`
	Latest  string `json:"latest"`
	// BlockedBy is empty, or update_permission_missing.
	BlockedBy string `json:"blocked_by"`
}

// updateNotices tells clients about a new version without being asked: an
// extra text after a successful result, once a day per client and version.
// Most clients read their server's instructions only when they connect, and
// never call status again.
type updateNotices struct {
	mu     sync.Mutex
	notice *updateNotice
	told   map[string]toldAbout
}

type toldAbout struct {
	version string
	at      time.Time
}

const (
	updateNoticeEvery = 24 * time.Hour
	// maxUpdateNoticeClients bounds told; a client that falls out is told again.
	maxUpdateNoticeClients = 200
)

// set keeps what the latest answer of the app said; nil means nothing to tell.
func (u *updateNotices) set(n *updateNotice) {
	u.mu.Lock()
	defer u.mu.Unlock()
	u.notice = n
}

// take returns the notice when clientID is due to hear about it, and counts it as told.
func (u *updateNotices) take(clientID string, now time.Time) *updateNotice {
	u.mu.Lock()
	defer u.mu.Unlock()
	n := u.notice
	if n == nil || n.Latest == "" {
		return nil
	}
	if last, ok := u.told[clientID]; ok && last.version == n.Latest && now.Sub(last.at) < updateNoticeEvery {
		return nil
	}
	if u.told == nil || len(u.told) >= maxUpdateNoticeClients {
		u.told = map[string]toldAbout{}
	}
	u.told[clientID] = toldAbout{n.Latest, now}
	return n
}

func statusUpdateErrorHint(errCode string, hasURL bool) string {
	switch errCode {
	case "update_download_failed":
		return "The last update failed to download. Check the phone's connection and ask the user before retrying update."
	case "update_no_apk":
		if hasURL {
			return "The latest release does not have a matching APK for this phone yet. Let the user know and check release_url."
		}
		return "The latest release does not have a matching APK for this phone yet. Let the user know and check the DroidPod releases page."
	case "update_verify_failed":
		return "The downloaded APK failed verification and was not installed. Let the user know before retrying or updating manually."
	case "update_storage_full":
		return "The last update failed because the phone is low on storage. Ask the user to free space on the phone before retrying update."
	case "update_declined":
		return "The last update was declined on Android's confirmation screen. Do not retry update unless the user asks for it."
	case "update_cancelled":
		return "The last update was cancelled because DroidPod was paused or access changed. Do not start update again unless the user asks for it."
	case "update_install_failed":
		if hasURL {
			return "Android refused to install the update. Let the user know; they can inspect release_url or install it manually."
		}
		return "Android refused to install the update. Let the user know; they can install the release manually."
	default:
		if h := errorHints[errCode]; h != "" {
			return h
		}
		return fmt.Sprintf("The last update failed (%s). Let the user know before retrying.", errCode)
	}
}

func statusUpdateBlockerHint(blocked string, hasURL bool) string {
	switch blocked {
	case "update_permission_missing":
		if hasURL {
			return "A newer DroidPod release is available. Recommend updating to the user (share release_url for release notes). Android does not let DroidPod install updates yet: ask the user to open DroidPod > Settings > Updates and tap Allow, then call update after their approval."
		}
		return "A newer DroidPod release is available. Recommend updating to the user. Android does not let DroidPod install updates yet: ask the user to open DroidPod > Settings > Updates and tap Allow, then call update after their approval."
	case "update_agents_off":
		if hasURL {
			return "A newer DroidPod release is available, but agent updates are turned off on the phone. Let the user know they can update in DroidPod (Settings > Updates) or review release_url; do not call update."
		}
		return "A newer DroidPod release is available, but agent updates are turned off on the phone. Let the user know they can update in DroidPod (Settings > Updates); do not call update."
	case "update_not_official":
		return "A newer DroidPod release is available, but this copy is not signed with the official release key. Let the user know they must update it the way they installed it; do not call update."
	default:
		if h := errorHints[blocked]; h != "" {
			return h
		}
		return ""
	}
}

func statusUpdateHint(u map[string]any, hasURL bool) string {
	state, _ := u["state"].(string)
	available, _ := u["available"].(bool)
	blocked, _ := u["blocked_by"].(string)
	errCode, _ := u["error_code"].(string)

	switch state {
	case "downloading":
		return "An update is downloading. Wait for installation and restart (~1 minute offline), then check status.update."
	case "installing":
		return "DroidPod is installing an update and is about to restart (~1 minute offline). Wait, reconnect, then check status.update."
	case "waiting_for_confirmation":
		if blocked == "update_agents_off" || blocked == "update_not_official" {
			return "Android is asking to confirm the update on the phone screen, and agents cannot initiate updates on this phone. Ask the user to confirm on the phone and allow ~1 minute for restart, then check status.update; do not call update."
		}
		return "Android is asking to confirm the update on the phone screen. Ask the user to confirm (or confirm with their approval), allow ~1 minute for restart, then check status.update. Calling update again reopens the prompt if dismissed."
	}

	if errCode != "" {
		hint := statusUpdateErrorHint(errCode, hasURL)
		if available && blocked != "" {
			// Do not append a recommendation-producing blocker hint after a declined or cancelled attempt.
			if (errCode != "update_declined" && errCode != "update_cancelled") || blocked != "update_permission_missing" {
				if bh := statusUpdateBlockerHint(blocked, hasURL); bh != "" {
					return hint + " " + bh
				}
			}
		}
		return hint
	}

	if !available {
		return ""
	}
	if blocked != "" {
		return statusUpdateBlockerHint(blocked, hasURL)
	}
	if hasURL {
		return "A newer DroidPod release is available. Recommend updating to the user (share release_url for release notes) and offer to run update once they approve. Do not call update without user approval; when approved, finish and release current work first, expect ~1 minute offline, then verify status.update.current and refresh help/guides (and any local droidpod skill if approved)."
	}
	return "A newer DroidPod release is available. Recommend updating to the user and offer to run update once they approve. Do not call update without user approval; when approved, finish and release current work first, expect ~1 minute offline, then verify status.update.current and refresh help/guides (and any local droidpod skill if approved)."
}

// enrichStatusUpdate adds canonical release_url and an actionable hint to
// status.update when present, and removes any noncanonical release_url.
func enrichStatusUpdate(raw json.RawMessage) json.RawMessage {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var m map[string]any
	if err := dec.Decode(&m); err != nil || m == nil {
		return raw
	}
	u, ok := m["update"].(map[string]any)
	if !ok || u == nil {
		return raw
	}
	changed := false
	canonicalURL := ""
	if available, _ := u["available"].(bool); available {
		if latest, _ := u["latest"].(string); latest != "" {
			canonicalURL = releaseURL(latest)
		}
	}
	if canonicalURL != "" {
		if prev, _ := u["release_url"].(string); prev != canonicalURL {
			u["release_url"] = canonicalURL
			changed = true
		}
	} else if _, hadURL := u["release_url"]; hadURL {
		delete(u, "release_url")
		changed = true
	}
	if _, hasHint := u["hint"]; !hasHint {
		if hint := statusUpdateHint(u, canonicalURL != ""); hint != "" {
			u["hint"] = hint
			changed = true
		}
	}
	if !changed {
		return raw
	}
	out, err := json.Marshal(m)
	if err != nil {
		return raw
	}
	return out
}

// addUpdateNotice appends the notice to a successful tool result.
func (a *App) addUpdateNotice(ctx context.Context, tool string, answer map[string]any) {
	// status has it in its update field, and update is the answer to it.
	if tool == "status" || tool == "update" {
		return
	}
	result, _ := answer["result"].(map[string]any)
	content, _ := result["content"].([]map[string]any)
	caller, ok := callerFromContext(ctx)
	if !ok || len(content) == 0 || result["isError"] == true {
		return
	}
	n := a.updates.take(caller.ClientID, a.now())
	if n == nil {
		return
	}
	var text string
	if url := releaseURL(n.Latest); url != "" {
		if strictSemverPattern.MatchString(n.Current) {
			text = fmt.Sprintf("DroidPod update available (not part of the tool result): v%s is out (this phone runs v%s; release notes: %s). ", n.Latest, n.Current, url)
		} else {
			text = fmt.Sprintf("DroidPod update available (not part of the tool result): v%s is out (release notes: %s). ", n.Latest, url)
		}
	} else {
		text = "DroidPod update available (not part of the tool result): a newer DroidPod version is out. "
	}
	switch {
	case n.BlockedBy == "update_permission_missing":
		text += "Check status.update first (confirming available is true, state is idle, and no declined/cancelled failure applies); if eligible, briefly recommend updating at the end of your reply and explain what is needed first. " + errorHints[n.BlockedBy] + " Wait for the user's approval before calling update."
	case n.BlockedBy != "":
		text += "At the end of your reply, briefly let the user know about the update. "
		if hint := errorHints[n.BlockedBy]; hint != "" {
			text += hint + " "
		}
		text += "Do not call update."
	default:
		text += "Check status.update first (confirming available is true, state is idle, and no blocker or declined/cancelled failure applies); if eligible, briefly recommend updating at the end of your reply and offer to run update once they approve. Do not call update without user approval; when approved, finish and release current work first, expect ~1 minute offline during restart, then verify status.update.current and refresh guides."
	}
	result["content"] = append(content, map[string]any{"type": "text", "text": text})
}
