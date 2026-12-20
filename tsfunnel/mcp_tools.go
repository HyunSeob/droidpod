package main

// mcpInstructions is sent once at initialize; keep it within 150 words.
const mcpInstructions = "DroidPod drives a real Android phone. " +
	"Inputs return `outcome`: `sent` (once), `not_sent` (fix `error_code`/`hint`, retry) or `unknown` (check screen or `phone_status.last_actions`, never blindly resend). " +
	"Trees list `[node_id] Class \"text\" #res_id flags [l,t,r,b]`; inputs already return the settled tree (`return_tree:false` skips it; `settle:\"fast\"|\"none\"` speeds up rapid steps). " +
	"`node_id` is valid only for the latest tree (`stale_node` otherwise). " +
	"Selectors use `{text,desc,hint,text_regex,res_id,class,editable,clickable,within,index}` (nested under `target` in `phone_type`, optional `target` alias in `phone_click`); unknown/conflicting args fail with `invalid_args`. " +
	"Prefer `phone_wait` over polling, `phone_read_list` for lists, `phone_reply_notification` with a unique `operation_id`, and `phone_script`/`phone_run_script` for multi-step flows (on `approval_url`, share link and retry with `approval_id`). " +
	"Once done with the screen, call `phone_release`. " +
	"For workflows and full script API, load the `droidpod` skill (if available) or read MCP resources `droidpod://guide` and `droidpod://script-api`."

type toolSpec struct {
	action   string
	mutating bool
	screen   screenUse
	// local tools run in tsfunnel (the script tools) instead of being one
	// phone action. Their steps are checked one by one, so they are listed
	// for read-only tokens too.
	local bool
}

var toolActions = map[string]toolSpec{
	"phone_status":             {"status", false, screenNone, false},
	"phone_get_tree":           {"get_tree", false, screenRead, false},
	"phone_screenshot":         {"screenshot", false, screenRead, false},
	"phone_wait":               {"wait", false, screenRead, false},
	"phone_list_apps":          {"list_apps", false, screenNone, false},
	"phone_notifications":      {"get_notifications", false, screenNone, false},
	"phone_click":              {"click", true, screenControl, false},
	"phone_clipboard":          {"clipboard", true, screenControl, false},
	"phone_files":              {"files", true, screenNone, false},
	"phone_type":               {"type", true, screenControl, false},
	"phone_scroll":             {"scroll", true, screenControl, false},
	"phone_drag":               {"drag", true, screenControl, false},
	"phone_pinch":              {"pinch", true, screenControl, false},
	"phone_key":                {"key", true, screenControl, false},
	"phone_global_action":      {"global_action", true, screenControl, false},
	"phone_open_app":           {"open_app", true, screenControl, false},
	"phone_open_url":           {"open_url", true, screenControl, false},
	"phone_release":            {"release", false, screenNone, false},
	"phone_reply_notification": {"reply_notification", true, screenNone, false},
	"phone_read_list":          {"read_list", true, screenControl, false},
	// Touches no screen itself, but ends with a restart: whoever is using the
	// phone holds the lease and keeps others from pulling it away.
	"phone_update":     {"update", true, screenControl, false},
	"phone_script":     {"", false, screenControl, true},
	"phone_run_script": {"", false, screenControl, true},
	"phone_scripts":    {"", false, screenNone, true},
}

// readOnlyTools is the tool list for a token without the control scope.
func readOnlyTools() []map[string]any {
	var out []map[string]any
	for _, tool := range mcpTools {
		name, _ := tool["name"].(string)
		if spec, ok := toolActions[name]; ok && !spec.mutating {
			out = append(out, tool)
		}
	}
	return out
}

func schema(required []string, props map[string]any) map[string]any {
	s := map[string]any{"type": "object", "properties": props}
	if len(required) > 0 {
		s["required"] = required
	}
	return s
}

func prop(typ, desc string) map[string]any {
	p := map[string]any{"type": typ}
	if desc != "" {
		p["description"] = desc
	}
	return p
}

func enumProp(desc string, values ...string) map[string]any {
	p := prop("string", desc)
	p["enum"] = values
	return p
}

var screenshotIDProp = prop("string", "JPEG id (requires coord_space:\"screenshot\").")
var returnTreeProp = prop("boolean", "Default true.")
var settleProp = enumProp("Settle wait: normal (default), fast, or none.", "normal", "fast", "none")
var returnScreenshotProp = prop("boolean", "Attach full-screen JPEG after sent action (Android 11+). Never repeat action on screenshot_error.")

// withinProp limits a selector to the inside of a container.
var withinProp = map[string]any{
	"description": "Container: text/\"#res_id\" (row label works) or {text,desc,hint,text_regex,res_id,class,editable,clickable}.",
	"type":        []string{"string", "object"},
}

func selectorProp(desc string) map[string]any {
	return map[string]any{
		"type":        "object",
		"description": desc,
		"properties": map[string]any{
			"text":       prop("string", ""),
			"desc":       prop("string", ""),
			"hint":       prop("string", ""),
			"text_regex": prop("string", ""),
			"res_id":     prop("string", ""),
			"class":      prop("string", ""),
			"editable":   prop("boolean", "Editable state."),
			"clickable":  prop("boolean", "Node or clickable ancestor."),
			"within":     withinProp,
			"index":      prop("integer", ""),
		},
	}
}

var scriptArgsProp = map[string]any{"type": "object", "description": "Frozen global `args`."}

var mcpTools = []map[string]any{
	{
		"name":        "phone_status",
		"description": "Phone & service state (screen/lock/IME/foreground/windows/issues/guard/lease/scripts/last_actions). Check last_actions after `unknown` before retrying.",
		"inputSchema": schema(nil, map[string]any{}),
	},
	{
		"name":        "phone_get_tree",
		"description": "Current screen tree (passwords hidden; JSON returns nodes[].node_id with boolean enabled and checked when checkable, folding row labels). Rarely needed right after an input tool.",
		"inputSchema": schema(nil, map[string]any{
			"format":           enumProp("Default compact.", "compact", "json"),
			"only_interactive": prop("boolean", "Default true."),
			"max_nodes":        prop("integer", "Default 120 (10-300)."),
			"settle":           settleProp,
		}),
	},
	{
		"name":        "phone_screenshot",
		"description": "Visual fallback JPEG (canvas/WebView). Optional grid, centered zoom (center_x/center_y/zoom), or crop (not both). Reuse screenshot_id with coord_space:\"screenshot\" (invalidated on size/orientation/app/window change). Each capture also returns a short-lived file_id for phone_files.",
		"inputSchema": schema(nil, map[string]any{
			"max_width":     prop("integer", "Default 720 (240-1080)."),
			"quality":       prop("integer", "30-95 (default 75)."),
			"grid":          prop("boolean", "Image-pixel grid."),
			"grid_step":     map[string]any{"type": "integer", "minimum": 10, "maximum": 200},
			"center_x":      prop("integer", "Zoom center X."),
			"center_y":      prop("integer", "Zoom center Y."),
			"zoom":          map[string]any{"type": "number", "minimum": 1, "maximum": 16},
			"coord_space":   enumProp("Default screen.", "screen", "screenshot"),
			"screenshot_id": screenshotIDProp,
			"crop": map[string]any{
				"type":     "object",
				"required": []string{"x", "y", "width", "height"},
				"properties": map[string]any{
					"x":             map[string]any{"type": "integer", "minimum": 0},
					"y":             map[string]any{"type": "integer", "minimum": 0},
					"width":         map[string]any{"type": "integer", "minimum": 1},
					"height":        map[string]any{"type": "integer", "minimum": 1},
					"coord_space":   enumProp("Default screen.", "screen", "screenshot"),
					"screenshot_id": screenshotIDProp,
				},
			},
		}),
	},
	{
		"name":        "phone_click",
		"description": "Click once by one mode only: node_id (preferred), top-level selector, target selector alias (same shape as phone_type.target; do not mix with top-level selector keys), or x/y. Multiple matches without index return ambiguous_selector with candidates[].node_id.",
		"inputSchema": schema(nil, map[string]any{
			"node_id":           prop("integer", ""),
			"target":            selectorProp("Selector alias (same shape as phone_type.target; do not mix with top-level selector keys)."),
			"text":              prop("string", ""),
			"desc":              prop("string", ""),
			"hint":              prop("string", ""),
			"text_regex":        prop("string", ""),
			"res_id":            prop("string", ""),
			"class":             prop("string", ""),
			"editable":          prop("boolean", "Editable state."),
			"clickable":         prop("boolean", "Node or clickable ancestor."),
			"within":            withinProp,
			"index":             prop("integer", "0-based reading order."),
			"x":                 prop("integer", ""),
			"y":                 prop("integer", ""),
			"coord_space":       enumProp("Default screen.", "screen", "screenshot"),
			"screenshot_id":     screenshotIDProp,
			"long_click":        prop("boolean", "Do not combine with double_click."),
			"double_click":      prop("boolean", "Do not combine with long_click."),
			"return_screenshot": returnScreenshotProp,
			"return_tree":       returnTreeProp,
			"settle":            settleProp,
		}),
	},
	{
		"name":        "phone_clipboard",
		"description": "Read or replace the phone's clipboard text only when requested. Read briefly takes focus on Android 10+ and refuses sensitive clips. Write overwrites the clipboard and may remain in keyboard history. It does not paste.",
		"inputSchema": schema([]string{"action"}, map[string]any{
			"action": enumProp("", "read", "write"),
			"text":   prop("string", "Required for write only."),
		}),
	},
	{
		"name":        "phone_files",
		"description": "Transfer files between the agent and the phone (needs phone:control, no screen lease). Actions: \"copy\" saves a client-bound file_id (from phone_screenshot, return_screenshot, or POST /files) to \"gallery\" (Pictures/DroidPod, JPEG/PNG/WebP) or \"downloads\" (Download/DroidPod, images/PDF/TXT/CSV); \"write\" saves an inline Base64 file (<= 700 KiB) with unique operation_id for idempotent retries (never overwrites; upload larger files up to 8 MiB via POST /files then copy); \"list\" lists owner-confirmed Android Share Inbox files (location:\"inbox\") or this client's active handles (location:\"handles\"); \"get\" fetches an inbox file or caller handle (inline Base64 <= 700 KiB, or encoding:\"metadata\" + GET /files/{id} for larger files).",
		"inputSchema": schema([]string{"action"}, map[string]any{
			"action":       enumProp("Operation: copy, write, list, or get.", "copy", "write", "list", "get"),
			"source":       prop("string", "For copy: file_id from phone_screenshot, return_screenshot, or POST /files (valid 5 minutes, this client only)."),
			"destination":  enumProp("For copy/write: gallery (Pictures/DroidPod, images only) or downloads (Download/DroidPod).", "gallery", "downloads"),
			"filename":     prop("string", "Required for write, optional for copy: safe filename without path separators."),
			"mime_type":    enumProp("Required for write: declared file MIME type (must match content).", "image/jpeg", "image/png", "image/webp", "application/pdf", "text/plain", "text/csv"),
			"data_base64":  prop("string", "Required for write: Base64 file content (<= 700 KiB raw)."),
			"operation_id": prop("string", "Required for write, optional for copy: client-unique idempotency key."),
			"sha256":       prop("string", "Optional for write: 64-character lowercase hex SHA-256 checksum."),
			"location":     enumProp("For list: inbox (owner-confirmed Share Inbox, default) or handles (this client's active handles).", "inbox", "handles"),
			"query":        prop("string", "Optional for list: filename substring filter."),
			"limit":        map[string]any{"type": "integer", "minimum": 1, "maximum": 50, "description": "Optional for list: default 20 (1-50)."},
			"file_id":      prop("string", "Required for get: inbox_... or caller's file_... handle."),
			"encoding":     enumProp("Optional for get: base64 (default, <= 700 KiB) or metadata (use GET /files/{id} for binary download).", "base64", "metadata"),
		}),
	},
	{
		"name":        "phone_type",
		"description": "Type Unicode text into focused field, node_id, or target selector (put selector keys inside target, never top-level). Replaces unless append:true. Check value_matches; never resend if submit_sent:true; on no_ime_action click Send.",
		"inputSchema": schema(nil, map[string]any{
			"text":         prop("string", "Optional only for node-based submit:true."),
			"node_id":      prop("integer", "Do not combine with target."),
			"target":       selectorProp("Input field selector."),
			"append":       prop("boolean", ""),
			"ime_fallback": prop("boolean", "Android 13+ direct IME fallback when no editable node exists (omit node_id/target; non-password)."),
			"submit":       prop("boolean", "Trigger IME action."),
			"return_tree":  returnTreeProp,
			"settle":       settleProp,
		}),
	},
	{
		"name":        "phone_scroll",
		"description": "Scroll by direction (optionally node_id or until_text -> found/match.node_id) OR swipe by x1,y1,x2,y2 — do not mix modes.",
		"inputSchema": schema(nil, map[string]any{
			"direction":     enumProp("Default down.", "down", "up", "left", "right"),
			"node_id":       prop("integer", "Scrollable node_id."),
			"until_text":    prop("string", "Scroll until visible (ignores input fields)."),
			"exact":         prop("boolean", ""),
			"max_scrolls":   prop("integer", "Default 8 (max 25)."),
			"x1":            prop("integer", ""),
			"y1":            prop("integer", ""),
			"x2":            prop("integer", ""),
			"y2":            prop("integer", ""),
			"duration_ms":   prop("integer", "Default 300 (max 3000)."),
			"coord_space":   enumProp("Default screen.", "screen", "screenshot"),
			"screenshot_id": screenshotIDProp,
			"return_tree":   returnTreeProp,
			"settle":        settleProp,
		}),
	},
	{
		"name":        "phone_drag",
		"description": "Drag from one start (from_node_id, from selector, or x1/y1) to one end (to_node_id, to selector, or x2/y2). Default hold_ms:500 for long-press drags; hold_ms:0 for sliders/canvases.",
		"inputSchema": schema(nil, map[string]any{
			"from_node_id":      prop("integer", ""),
			"from":              selectorProp("Start node selector."),
			"x1":                prop("integer", ""),
			"y1":                prop("integer", ""),
			"to_node_id":        prop("integer", ""),
			"to":                selectorProp("End node selector."),
			"x2":                prop("integer", ""),
			"y2":                prop("integer", ""),
			"coord_space":       enumProp("Default screen.", "screen", "screenshot"),
			"screenshot_id":     screenshotIDProp,
			"hold_ms":           prop("integer", "Default 500 (0-3000)."),
			"duration_ms":       prop("integer", "Default 500 (50-5000)."),
			"return_screenshot": returnScreenshotProp,
			"return_tree":       returnTreeProp,
			"settle":            settleProp,
		}),
	},
	{
		"name":        "phone_pinch",
		"description": "Two-finger pinch zoom (>1 zooms in, <1 zooms out; cannot be 1.0). Centers on node_id, center_x/center_y, or usable screen center.",
		"inputSchema": schema([]string{"scale"}, map[string]any{
			"scale":             map[string]any{"type": "number", "minimum": 0.1, "maximum": 10, "description": ">1 zoom in, <1 zoom out (!= 1.0)."},
			"node_id":           prop("integer", "Do not combine with center_x/center_y."),
			"center_x":          prop("integer", ""),
			"center_y":          prop("integer", ""),
			"coord_space":       enumProp("Default screen.", "screen", "screenshot"),
			"screenshot_id":     screenshotIDProp,
			"duration_ms":       prop("integer", "Default 400 (100-2000)."),
			"return_screenshot": returnScreenshotProp,
			"return_tree":       returnTreeProp,
			"settle":            settleProp,
		}),
	},
	{
		"name":        "phone_key",
		"description": "Send special key (Android 13+; on Android 9–12 enter and backspace only): editor keys need an active non-password editor; dpad_* navigates editor or app focus. Refused on passwords/guards. On Android 9–12, backspace answers sent_count as the number of code points removed, 0 when nothing is before the cursor, and caret_restored: false if the text was removed but the cursor could not be moved back; a field with text and no usable cursor answers unknown_selection.",
		"inputSchema": schema([]string{"key"}, map[string]any{
			"key":         enumProp("", "enter", "backspace", "delete", "tab", "escape", "move_home", "move_end", "page_up", "page_down", "select_all", "dpad_up", "dpad_down", "dpad_left", "dpad_right", "dpad_center"),
			"repeat":      map[string]any{"type": "integer", "minimum": 1, "maximum": 20, "description": "Default 1 (1-20; select_all cannot repeat)."},
			"return_tree": returnTreeProp,
			"settle":      settleProp,
		}),
	},
	{
		"name":        "phone_wait",
		"description": "Wait up to timeout_ms until all conditions hold (text, text_gone, package, or selector keys). When editable is omitted, plain text ignores input fields unless hint/res_id/class is given; editable:true matches fields and editable:false excludes them. text_gone is always a separate whole-screen non-input check. Timeout returns matched:false.",
		"inputSchema": schema(nil, map[string]any{
			"text":        prop("string", ""),
			"text_gone":   prop("string", ""),
			"exact":       prop("boolean", ""),
			"package":     prop("string", ""),
			"desc":        prop("string", ""),
			"hint":        prop("string", ""),
			"text_regex":  prop("string", ""),
			"res_id":      prop("string", ""),
			"class":       prop("string", ""),
			"editable":    prop("boolean", "Editable state (omit keeps default rule)."),
			"clickable":   prop("boolean", "Node or clickable ancestor."),
			"within":      withinProp,
			"timeout_ms":  prop("integer", "Default 5000 (max 10000)."),
			"return_tree": returnTreeProp,
			"settle":      settleProp,
		}),
	},
	{
		"name":        "phone_global_action",
		"description": "System action (back, home, recents, notifications, quick_settings, dismiss_notifications, wake, lock). wake also opens a lock screen that needs no PIN; if credential_required, the user must unlock. lock turns the screen off and locks, and you may be unable to undo it: only when the user asks.",
		"inputSchema": schema([]string{"action"}, map[string]any{
			"action":      enumProp("", "back", "home", "recents", "notifications", "quick_settings", "dismiss_notifications", "wake", "lock"),
			"return_tree": returnTreeProp,
			"settle":      settleProp,
		}),
	},
	{
		"name":        "phone_list_apps",
		"description": "List launchable apps (name, package), optionally filtered by query.",
		"inputSchema": schema(nil, map[string]any{
			"query": prop("string", ""),
		}),
	},
	{
		"name":        "phone_open_app",
		"description": "Launch app by package or display name, wait until it is in front (launched) and return its settled tree, so no phone_wait or phone_get_tree is needed after it. Refuses device_locked, ambiguous_app, blocked_app.",
		"inputSchema": schema([]string{"app"}, map[string]any{
			"app":         prop("string", ""),
			"timeout_ms":  prop("integer", "Longest wait for the app. Default 8000 (max 10000)."),
			"return_tree": returnTreeProp,
			"settle":      settleProp,
		}),
	},
	{
		"name":        "phone_open_url",
		"description": "Open http(s) URL and return the settled tree. If the link ends in an app, pass wait_package: it may pass through a browser first, and the call then waits for that app (launched), so no phone_wait or phone_get_tree is needed after it. App schemes need allow_deep_link:true; intent:/file:/content: and DroidPod's own host are refused.",
		"inputSchema": schema([]string{"url"}, map[string]any{
			"url":             prop("string", ""),
			"allow_deep_link": prop("boolean", ""),
			"wait_package":    prop("string", "Package of the app the link should end in."),
			"timeout_ms":      prop("integer", "Longest wait for wait_package. Default 8000 (max 10000)."),
			"return_tree":     returnTreeProp,
			"settle":          settleProp,
		}),
	},
	{
		"name":        "phone_release",
		"description": "Give up the phone screen when the task is done, so another connected client can use it at once instead of after 30 s without a call. Not needed between steps.",
		"inputSchema": schema(nil, map[string]any{}),
	},
	{
		"name":        "phone_notifications",
		"description": "Recent notifications (works screen-off; omits Sensitive App Guard apps). Replyable items carry reply_key.",
		"inputSchema": schema(nil, map[string]any{
			"package_filter": prop("string", ""),
			"limit":          prop("integer", "Default 30 (max 100)."),
			"only_replyable": prop("boolean", ""),
		}),
	},
	{
		"name":        "phone_reply_notification",
		"description": "Inline reply via reply_key without opening the app. Pass a unique operation_id for idempotent retries (reusing for another message -> operation_id_conflict). Refuses notification_changed, notification_gone, duplicate_suspected.",
		"inputSchema": schema([]string{"reply_key", "message"}, map[string]any{
			"reply_key":       prop("string", ""),
			"message":         prop("string", ""),
			"operation_id":    prop("string", "Idempotency key."),
			"allow_duplicate": prop("boolean", ""),
		}),
	},
	{
		"name":        "phone_read_list",
		"description": "Scroll and merge a list in one call -> items[], count, scrolls, reached_end, stopped_by, truncated. Stops on app_changed, guards, limits, or stop conditions.",
		"inputSchema": schema(nil, map[string]any{
			"direction":      enumProp("Default down.", "down", "up"),
			"max_scrolls":    prop("integer", "Default 10 (0-30)."),
			"max_items":      prop("integer", "Default 100 (1-500)."),
			"within":         withinProp,
			"item_res_id":    prop("string", ""),
			"stop_on_text":   prop("string", ""),
			"exact":          prop("boolean", ""),
			"stop_regex":     prop("string", ""),
			"group_selector": map[string]any{"type": []string{"string", "object"}, "description": "Section header selector."},
			"return_tree":    prop("boolean", "Default false."),
			"settle":         settleProp,
		}),
	},
	{
		"name":        "phone_update",
		"description": "Update the DroidPod app itself to its latest official release. Returns sent with from/to once the download starts, or up_to_date. DroidPod then installs it and restarts: the connection drops for about a minute, and phone_status.update shows the new version or an error_code. Call it between tasks, never during one. state waiting_for_confirmation: Android asks on the phone screen first.",
		"inputSchema": schema(nil, map[string]any{}),
	},
	{
		"name":        "phone_script",
		"description": "Run sync JS (ES5.1+, no async) in one call; `return` sets result. Globals: status, read (unwrapped JSON nodes[].node_id), find, readField, click, type (selector in target), scroll, drag, pinch, key, wait (return_tree:false; throws wait_timeout), globalAction, openApp, openUrl, apps, notifications, replyNotification, readList, sleep, log/console.log, output, args. Pass settle:\"fast\"|\"none\" for faster steps. Non-fatal errors throw catchable Error; timeout, pause, unknown outcome, owner stop, and guards abort immediately. `outcome` tracks inputs only (not_sent on read-only success). On approval_url, share link and retry with approval_id. Read droidpod://script-api (or droidpod skill) for full signatures and patterns.",
		"inputSchema": schema([]string{"code"}, map[string]any{
			"code":        prop("string", "JS body (<= 32 KiB)."),
			"args":        scriptArgsProp,
			"timeout_ms":  prop("integer", "Optional positive timeout in milliseconds. Omit for no script deadline."),
			"approval_id": prop("string", ""),
		}),
	},
	{
		"name":        "phone_run_script",
		"description": "Run saved script by name (same API/result as phone_script). Unapproved/disabled scripts return approval_url; retry with approval_id.",
		"inputSchema": schema([]string{"name"}, map[string]any{
			"name":        prop("string", ""),
			"args":        scriptArgsProp,
			"timeout_ms":  prop("integer", "Optional positive timeout in milliseconds. Omit for no script deadline."),
			"approval_id": prop("string", ""),
		}),
	},
	{
		"name":        "phone_scripts",
		"description": "Manage saved scripts (list, get, save, delete). save/delete need phone:control and owner approval unless policy is full. Name: ^[a-z0-9][a-z0-9_-]{0,63}$.",
		"inputSchema": schema([]string{"action"}, map[string]any{
			"action":      enumProp("", "list", "get", "save", "delete"),
			"name":        prop("string", ""),
			"description": prop("string", "<= 500 chars."),
			"code":        prop("string", "For save."),
			"approval_id": prop("string", ""),
		}),
	},
}
