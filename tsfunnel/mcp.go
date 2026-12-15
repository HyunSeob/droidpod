package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log"
	"strings"
)

const serverVersion = "0.7.9"

func textResult(id any, text string, isError bool) map[string]any {
	result := map[string]any{
		"content": []map[string]any{{"type": "text", "text": text}},
	}
	if isError {
		result["isError"] = true
	}
	return map[string]any{"jsonrpc": "2.0", "id": id, "result": result}
}

// errorResult reports an RPC that failed before the phone produced a result.
func errorResult(id any, mutating bool, err error) map[string]any {
	var pe *phoneError
	if !errors.As(err, &pe) {
		pe = &phoneError{outcomeUnknown, "bridge_error", err.Error()}
	}
	m := map[string]any{"error_code": pe.Code, "error": pe.Msg}
	if mutating {
		m["outcome"] = pe.Outcome
	}
	addHint(m, pe.Code)
	return textResult(id, marshalResult(m), true)
}

func leaseBusyResult(id any, mutating bool, c *leaseConflict) map[string]any {
	m := map[string]any{
		"error_code":     "busy",
		"error":          formatConflictMessage(c),
		"busy_by":        c.OwnerName,
		"retry_after_ms": c.RetryAfterMs,
	}
	if mutating {
		m["outcome"] = outcomeNotSent
	}
	if c.InFlight {
		m["in_flight"] = true
	}
	addHint(m, "busy")
	return textResult(id, marshalResult(m), true)
}

func injectScreenLease(raw json.RawMessage, snap *leaseSnapshot) json.RawMessage {
	if snap == nil {
		return raw
	}
	return injectField(raw, "screen_lease", snap)
}

// injectField adds one top-level field to a JSON object result.
func injectField(raw json.RawMessage, key string, value any) json.RawMessage {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var m map[string]any
	if err := dec.Decode(&m); err != nil || m == nil {
		return raw
	}
	m[key] = value
	out, err := json.Marshal(m)
	if err != nil {
		return raw
	}
	return out
}

// invalidRPC answers a message that is no JSON-RPC 2.0 request or
// notification at all (no method, or an id of the wrong type) with -32600,
// or returns nil for a well-formed one. {} is not a notification.
func invalidRPC(msg map[string]any) map[string]any {
	id, hasID := msg["id"]
	switch id.(type) {
	case nil, string, float64, int, int64, json.Number:
	default:
		return map[string]any{"jsonrpc": "2.0", "id": nil,
			"error": map[string]any{"code": -32600, "message": "Invalid Request: id must be a string or a number"}}
	}
	if v, hasVer := msg["jsonrpc"]; hasVer {
		if ver, ok := v.(string); !ok || ver != "2.0" {
			if !hasID {
				id = nil
			}
			return map[string]any{"jsonrpc": "2.0", "id": id,
				"error": map[string]any{"code": -32600, "message": "Invalid Request: jsonrpc must be \"2.0\""}}
		}
	}
	method, _ := msg["method"].(string)
	if method == "" {
		if !hasID {
			id = nil
		}
		return map[string]any{"jsonrpc": "2.0", "id": id,
			"error": map[string]any{"code": -32600, "message": "Invalid Request: method must be a non-empty string"}}
	}
	return nil
}

// isNotification reports a JSON-RPC 2.0 notification (§4.1): a well-formed
// message with a method and no "id" member. An MCP "notifications/..."
// message sent with "id": null counts as one too, since an answer with
// "id": null breaks strict MCP clients. The server never answers one; the
// HTTP layer replies 202 with no body.
func isNotification(msg map[string]any) bool {
	if invalidRPC(msg) != nil {
		return false
	}
	id, hasID := msg["id"]
	if !hasID {
		return true
	}
	method, _ := msg["method"].(string)
	return id == nil && strings.HasPrefix(method, "notifications/")
}

func (a *App) handleRPC(ctx context.Context, msg map[string]any) map[string]any {
	if resp := invalidRPC(msg); resp != nil {
		return resp
	}
	// A notification gets no answer, whatever its method. Nothing is run
	// for it either, so a tools/call sent without an id never reaches the
	// phone.
	if isNotification(msg) {
		return nil
	}
	id := msg["id"]
	method, _ := msg["method"].(string)
	params, _ := msg["params"].(map[string]any)
	if params == nil {
		params = map[string]any{}
	}

	switch method {
	case "ping":
		return map[string]any{"jsonrpc": "2.0", "id": id, "result": map[string]any{}}
	case "initialize":
		proto, _ := params["protocolVersion"].(string)
		if proto == "" {
			proto = "2025-03-26"
		}
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"result": map[string]any{
				"protocolVersion": proto,
				"capabilities":    map[string]any{"tools": map[string]any{"listChanged": false}},
				"serverInfo":      map[string]any{"name": "droidpod", "version": serverVersion},
				"instructions":    mcpInstructions,
			},
		}
	case "tools/list":
		tools := mcpTools
		if caller, ok := callerFromContext(ctx); ok && !scopeAllowsControl(caller.Scope) {
			tools = readOnlyTools()
		}
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"result":  map[string]any{"tools": tools},
		}
	case "tools/call":
		name, _ := params["name"].(string)
		args, _ := params["arguments"].(map[string]any)
		spec, ok := toolActions[name]
		if !ok {
			return map[string]any{
				"jsonrpc": "2.0",
				"id":      id,
				"error":   map[string]any{"code": -32601, "message": "Unknown tool: " + name},
			}
		}
		caller, hasCaller := callerFromContext(ctx)
		if hasCaller {
			log.Printf("[MCP] tools/call %s (client=%s)", name, caller.ClientID)
		} else {
			log.Printf("[MCP] tools/call %s", name)
		}
		// A token approved for reading only never reaches a tool that changes
		// something, whatever the client lists or calls.
		if hasCaller && spec.mutating && !scopeAllowsControl(caller.Scope) {
			log.Printf("[MCP] tools/call %s rejected: read-only scope (client=%s)", name, caller.ClientID)
			return errorResult(id, true, &phoneError{outcomeNotSent, "insufficient_scope",
				"this connection was approved for " + scopeRead + " only, so it cannot use " + name})
		}
		if !hasCaller {
			caller = rpcCaller{}
		}
		if spec.local {
			return a.handleScriptTool(ctx, id, name, args, caller, hasCaller)
		}
		var leaseTTLMs int64
		if a.lease != nil && hasCaller && spec.screen != screenNone {
			release, ttl, conflict := a.lease.acquire(caller, name, spec.screen)
			if conflict != nil {
				log.Printf("[MCP] tools/call %s rejected: busy (client=%s, owner=%s)", name, caller.ClientID, conflict.OwnerID)
				return leaseBusyResult(id, spec.mutating, conflict)
			}
			leaseTTLMs = ttl.Milliseconds()
			defer release()
		}
		res, err := a.callPhoneRPCWithMeta(ctx, spec.action, args, caller, leaseTTLMs)
		if err != nil {
			return errorResult(id, spec.mutating, err)
		}
		if name == "phone_status" {
			if a.lease != nil {
				if snap := a.lease.snapshot(caller.ClientID); snap != nil {
					res = injectScreenLease(res, snap)
				}
			}
			res = injectField(res, "scripts", a.scriptsStatus())
		}
		if name == "phone_screenshot" {
			var shot struct {
				MimeType     string          `json:"mime_type"`
				Base64       string          `json:"base64"`
				ScreenWidth  int             `json:"screen_width"`
				ScreenHeight int             `json:"screen_height"`
				ScreenshotID string          `json:"screenshot_id"`
				ImageWidth   int             `json:"image_width"`
				ImageHeight  int             `json:"image_height"`
				Grid         bool            `json:"grid"`
				GridStep     int             `json:"grid_step"`
				Crop         json.RawMessage `json:"crop"`
			}
			if err := json.Unmarshal(res, &shot); err == nil && shot.Base64 != "" {
				if shot.MimeType == "" {
					shot.MimeType = "image/jpeg"
				}
				note := "Use this JPEG's top-left as origin. Earlier image coordinates are invalid."
				fields := map[string]any{
					"screen_width":  shot.ScreenWidth,
					"screen_height": shot.ScreenHeight,
					"image_width":   shot.ImageWidth,
					"image_height":  shot.ImageHeight,
				}
				if shot.ScreenshotID != "" {
					fields["screenshot_id"] = shot.ScreenshotID
				}
				if shot.Grid && shot.GridStep > 0 {
					fields["grid"] = true
					fields["grid_step"] = shot.GridStep
				}
				if len(shot.Crop) > 0 {
					fields["crop"] = shot.Crop
					note = "Crop bounds are screen pixels. " + note
				}
				fields["note"] = note + ` For clicks, swipes or another crop, pass coord_space:"screenshot" and this screenshot_id with the image coordinates.`
				meta := compactJSON(fields)
				return map[string]any{
					"jsonrpc": "2.0",
					"id":      id,
					"result": map[string]any{
						"content": []map[string]any{
							{"type": "image", "data": shot.Base64, "mimeType": shot.MimeType},
							{"type": "text", "text": string(meta)},
						},
					},
				}
			}
		}
		text, isError := renderToolResult(res)
		return textResult(id, text, isError)
	default:
		// An MCP notification sent with an id is a request: it is
		// acknowledged with an empty result, and nothing is run.
		if strings.HasPrefix(method, "notifications/") {
			return map[string]any{"jsonrpc": "2.0", "id": id, "result": map[string]any{}}
		}
		return map[string]any{
			"jsonrpc": "2.0",
			"id":      id,
			"error":   map[string]any{"code": -32601, "message": "Method not found: " + method},
		}
	}
}
