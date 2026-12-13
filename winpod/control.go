package main

import (
	"log"
	"sort"
)

// Local control of the server: pause (the kill switch), client listing and
// revocation. On Android these were an API the app called over a sealed
// loopback link; on the PC the owner is sitting at the console, so they are
// console commands (see console.go) and there is no control port at all.
// Nothing reachable through the Funnel or the tailnet can call them.

const (
	pausedMessage     = "WinPod is paused on the PC."
	pausedPageMessage = "WinPod is currently paused on the PC. Type \"resume\" in the WinPod console window to allow connections again."
)

type controlClient struct {
	ClientID   string `json:"client_id"`
	ClientName string `json:"client_name"`
	CreatedAt  int64  `json:"created_at"`
}

type controlStatus struct {
	// ClientCount counts the clients that hold a token. Registering is open to
	// anyone who can reach the Funnel, so a registration alone is not access.
	ClientCount     int             `json:"client_count"`
	TokenCount      int             `json:"token_count"`
	RegisteredCount int             `json:"registered_count"`
	Clients         []controlClient `json:"clients"`
	Paused          bool            `json:"paused"`
	// Pairing is the state of the wrong-code limiter. The limit is global, so
	// anyone who can reach the consent page can keep it locked; the console
	// shows the lock and lets the owner lift it.
	Pairing controlPairing `json:"pairing"`
	// Tailscale is the live node health (online state, key expiry, runtime
	// auth URL) once tsnet.Up has finished.
	Tailscale *tailscaleHealth `json:"tailscale,omitempty"`
}

type controlPairing struct {
	// Failures is the number of wrong codes counted at the moment.
	Failures int `json:"failures"`
	// LockedForMS is how much longer pairing stays locked; 0 when it is open.
	LockedForMS int64 `json:"locked_for_ms"`
}

func (a *App) isPaused() bool { return a.paused.Load() }

func (a *App) setPaused(paused bool) {
	if a.paused.Swap(paused) != paused {
		log.Printf("[Control] paused=%v", paused)
	}
}

// connectedLocked returns the ids of the clients that hold at least one
// token. The caller holds a.mu.
func (a *App) connectedLocked() map[string]bool {
	ids := make(map[string]bool)
	for _, t := range a.state.Tokens {
		ids[t.ClientID] = true
	}
	return ids
}

func (a *App) controlStatus() controlStatus {
	a.mu.Lock()
	defer a.mu.Unlock()
	st := controlStatus{
		TokenCount:      len(a.state.Tokens),
		RegisteredCount: len(a.state.Clients),
		Clients:         []controlClient{},
		Paused:          a.isPaused(),
	}
	if wd := a.watchdog.Load(); wd != nil {
		st.Tailscale = wd.snapshot()
	}
	st.Pairing = a.pairingStatusLocked()
	for id := range a.connectedLocked() {
		c := controlClient{ClientID: id, ClientName: id}
		if rec, ok := a.state.Clients[id]; ok {
			c.CreatedAt = rec.CreatedAt
			if rec.ClientName != "" {
				c.ClientName = rec.ClientName
			}
		}
		st.Clients = append(st.Clients, c)
	}
	sort.Slice(st.Clients, func(i, j int) bool {
		if st.Clients[i].CreatedAt != st.Clients[j].CreatedAt {
			return st.Clients[i].CreatedAt < st.Clients[j].CreatedAt
		}
		return st.Clients[i].ClientID < st.Clients[j].ClientID
	})
	st.ClientCount = len(st.Clients)
	return st
}

// revokeAll drops every client registration, access and refresh token and
// pending authorization code in one step, so nothing issued before the call
// works after it. It reports how many connected clients and tokens were cut
// off; err is set when the empty state could not be written to disk (the
// in-memory state is cleared either way).
func (a *App) revokeAll() (clients, tokens int, err error) {
	a.mu.Lock()
	clients = len(a.connectedLocked())
	tokens = len(a.state.Tokens)
	a.state.Clients = make(map[string]OAuthClient)
	a.state.Tokens = make(map[string]TokenRecord)
	clear(a.devices)
	a.authCodes = make(map[string]AuthCodeRecord)
	err = a.saveStateLocked()
	a.mu.Unlock()
	if a.lease != nil {
		a.lease.clear()
	}
	return clients, tokens, err
}

// revokeClient drops one client's registration, access/refresh tokens, pending
// authorization codes, and active screen lease without disturbing other clients.
func (a *App) revokeClient(clientID string) (found bool, tokens int, err error) {
	a.mu.Lock()
	_, hadClient := a.state.Clients[clientID]
	delete(a.state.Clients, clientID)
	for tok, rec := range a.state.Tokens {
		if rec.ClientID == clientID {
			delete(a.state.Tokens, tok)
			tokens++
		}
	}
	hadCode := false
	for key, g := range a.devices {
		if g.clientID == clientID {
			delete(a.devices, key)
		}
	}
	for code, rec := range a.authCodes {
		if rec.ClientID == clientID {
			delete(a.authCodes, code)
			hadCode = true
		}
	}
	found = hadClient || tokens > 0 || hadCode
	if found {
		err = a.saveStateLocked()
	}
	a.mu.Unlock()
	if a.lease != nil {
		a.lease.clearOwner(clientID)
	}
	return found, tokens, err
}
