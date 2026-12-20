package main

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"math"
	"sort"
	"strconv"
	"strings"
)

// Canonical allowed key sets shared between MCP tools and phone_script actions.
var (
	selectorStringKeys = keySet("text", "desc", "hint", "text_regex", "res_id", "class")
	selectorBoolKeys   = keySet("editable", "clickable")
	selectorBaseKeys   = keySet("text", "desc", "hint", "text_regex", "res_id", "class", "editable", "clickable")
	selectorKeys       = keySet("text", "desc", "hint", "text_regex", "res_id", "class", "editable", "clickable", "within", "index")
	typeSelectorHint   = keySet("desc", "hint", "text_regex", "res_id", "class", "editable", "clickable", "within", "index")

	actionAllowedKeys = map[string]map[string]bool{
		"status":             keySet(),
		"update":             keySet(),
		"get_tree":           keySet("format", "only_interactive", "max_nodes", "settle"),
		"screenshot":         keySet("max_width", "quality", "grid", "grid_step", "center_x", "center_y", "zoom", "coord_space", "screenshot_id", "crop"),
		"files":              keySet("action", "source", "destination", "filename", "mime_type", "data_base64", "operation_id", "sha256", "location", "query", "limit", "file_id", "encoding"),
		"click":              keySet("node_id", "target", "text", "desc", "hint", "text_regex", "res_id", "class", "editable", "clickable", "within", "index", "x", "y", "coord_space", "screenshot_id", "long_click", "double_click", "return_screenshot", "return_tree", "settle"),
		"clipboard":          keySet("action", "text"),
		"type":               keySet("text", "node_id", "target", "append", "ime_fallback", "submit", "return_tree", "settle"),
		"scroll":             keySet("direction", "node_id", "until_text", "exact", "max_scrolls", "x1", "y1", "x2", "y2", "duration_ms", "coord_space", "screenshot_id", "return_tree", "settle"),
		"drag":               keySet("from_node_id", "from", "x1", "y1", "to_node_id", "to", "x2", "y2", "coord_space", "screenshot_id", "hold_ms", "duration_ms", "return_screenshot", "return_tree", "settle"),
		"pinch":              keySet("scale", "node_id", "center_x", "center_y", "coord_space", "screenshot_id", "duration_ms", "return_screenshot", "return_tree", "settle"),
		"key":                keySet("key", "repeat", "return_tree", "settle"),
		"wait":               keySet("text", "text_gone", "exact", "package", "desc", "hint", "text_regex", "res_id", "class", "editable", "clickable", "within", "timeout_ms", "return_tree", "settle"),
		"global_action":      keySet("action", "return_tree", "settle"),
		"list_apps":          keySet("query"),
		"open_app":           keySet("app", "timeout_ms", "return_tree", "settle"),
		"open_url":           keySet("url", "allow_deep_link", "wait_package", "timeout_ms", "return_tree", "settle"),
		"release":            keySet(),
		"get_notifications":  keySet("package_filter", "limit", "only_replyable"),
		"reply_notification": keySet("reply_key", "message", "operation_id", "allow_duplicate"),
		"read_list":          keySet("direction", "max_scrolls", "max_items", "within", "item_res_id", "stop_on_text", "exact", "stop_regex", "group_selector", "return_tree", "settle"),
		"find":               keySet("text", "desc", "hint", "text_regex", "res_id", "class", "editable", "clickable", "within", "index", "max", "settle"),
	}

	localToolAllowedKeys = map[string]map[string]bool{
		"phone_script":     keySet("code", "args", "timeout_ms", "approval_id"),
		"phone_run_script": keySet("name", "args", "timeout_ms", "approval_id"),
		"phone_scripts":    keySet("action", "name", "description", "code", "approval_id"),
	}

	screenshotCropKeys = keySet("x", "y", "width", "height", "coord_space", "screenshot_id")

	fileCopyKeys  = keySet("action", "source", "destination", "filename", "operation_id")
	fileWriteKeys = keySet("action", "filename", "mime_type", "destination", "data_base64", "operation_id", "sha256")
	fileListKeys  = keySet("action", "location", "query", "limit")
	fileGetKeys   = keySet("action", "file_id", "encoding")
)

func keySet(names ...string) map[string]bool {
	m := make(map[string]bool, len(names))
	for _, n := range names {
		m[n] = true
	}
	return m
}

func nonNil(m map[string]any, key string) bool {
	if m == nil {
		return false
	}
	v, ok := m[key]
	return ok && v != nil
}

func hasExplicitNull(m map[string]any, key string) bool {
	if m == nil {
		return false
	}
	v, ok := m[key]
	return ok && v == nil
}

// checkRequiredInt behaves like checkInt except an explicit null value is
// rejected rather than treated as omitted (for targeting keys like node_id or
// coordinates where silently dropping a null target would change semantics).
func checkStrictInt(m map[string]any, key string) (int64, bool, string) {
	if hasExplicitNull(m, key) {
		return 0, false, key + " must be an integer."
	}
	return checkInt(m, key)
}

func rejectUnknownKeys(ctx string, m map[string]any, allowed, targetHint map[string]bool) string {
	if len(m) == 0 {
		return ""
	}
	var unknown []string
	hintTarget := false
	for k := range m {
		if allowed[k] {
			continue
		}
		unknown = append(unknown, k)
		if targetHint != nil && targetHint[k] {
			hintTarget = true
		}
	}
	if len(unknown) == 0 {
		return ""
	}
	sort.Strings(unknown)
	noun := "argument"
	if len(unknown) > 1 {
		noun = "arguments"
	}
	msg := fmt.Sprintf("unknown %s for %s: %s.", noun, ctx, strings.Join(unknown, ", "))
	if hintTarget {
		msg += " Put selector keys inside target: {...}."
	}
	return msg
}

func checkString(m map[string]any, key string) (string, bool, string) {
	if !nonNil(m, key) {
		return "", false, ""
	}
	s, ok := m[key].(string)
	if !ok {
		return "", false, key + " must be a string."
	}
	return s, true, ""
}

func checkBool(m map[string]any, key string) (bool, bool, string) {
	if !nonNil(m, key) {
		return false, false, ""
	}
	b, ok := m[key].(bool)
	if !ok {
		return false, false, key + " must be a boolean."
	}
	return b, true, ""
}

// checkStrictBool distinguishes omitted from explicit false and rejects
// explicit null (for selector filters like editable and clickable).
func checkStrictBool(m map[string]any, key string) (bool, bool, string) {
	if hasExplicitNull(m, key) {
		return false, false, key + " must be a boolean."
	}
	return checkBool(m, key)
}

func asInt64(v any) (int64, bool) {
	switch x := v.(type) {
	case int:
		return int64(x), true
	case int64:
		return x, true
	case int32:
		return int64(x), true
	case float64:
		if math.IsNaN(x) || math.IsInf(x, 0) || math.Trunc(x) != x || x < math.MinInt32 || x > math.MaxInt32 {
			return 0, false
		}
		return int64(x), true
	case json.Number:
		if i, err := x.Int64(); err == nil {
			return i, true
		}
		if f, err := strconv.ParseFloat(x.String(), 64); err == nil && !math.IsNaN(f) && !math.IsInf(f, 0) && math.Trunc(f) == f && f >= math.MinInt32 && f <= math.MaxInt32 {
			return int64(f), true
		}
		return 0, false
	default:
		return 0, false
	}
}

func asFloat64(v any) (float64, bool) {
	switch x := v.(type) {
	case int:
		return float64(x), true
	case int64:
		return float64(x), true
	case float64:
		if math.IsNaN(x) || math.IsInf(x, 0) {
			return 0, false
		}
		return x, true
	case json.Number:
		f, err := x.Float64()
		if err != nil || math.IsNaN(f) || math.IsInf(f, 0) {
			return 0, false
		}
		return f, true
	default:
		return 0, false
	}
}

func checkInt(m map[string]any, key string) (int64, bool, string) {
	if !nonNil(m, key) {
		return 0, false, ""
	}
	n, ok := asInt64(m[key])
	if !ok {
		return 0, false, key + " must be an integer."
	}
	return n, true, ""
}

func checkEnum(m map[string]any, key string, allowed ...string) (string, bool, string) {
	s, ok, errMsg := checkString(m, key)
	if errMsg != "" || !ok {
		return s, ok, errMsg
	}
	for _, a := range allowed {
		if s == a {
			return s, true, ""
		}
	}
	return "", false, fmt.Sprintf("%s must be one of %s.", key, strings.Join(allowed, ", "))
}

func checkSelectorValue(ctx string, v any) string {
	switch x := v.(type) {
	case string:
		if strings.TrimSpace(x) == "" {
			return ctx + " is blank."
		}
		return ""
	case map[string]any:
		if msg := rejectUnknownKeys(ctx, x, selectorBaseKeys, nil); msg != "" {
			return msg
		}
		hasKey := false
		for k := range selectorStringKeys {
			if s, ok, errMsg := checkString(x, k); errMsg != "" {
				return ctx + "." + errMsg
			} else if ok {
				if k == "text_regex" {
					if s != "" {
						hasKey = true
					}
				} else if strings.TrimSpace(s) != "" {
					hasKey = true
				}
			}
		}
		for k := range selectorBoolKeys {
			if _, ok, errMsg := checkStrictBool(x, k); errMsg != "" {
				return ctx + "." + errMsg
			} else if ok {
				hasKey = true
			}
		}
		if !hasKey {
			return ctx + " needs a key: text, desc, hint, text_regex, res_id, class, editable or clickable."
		}
		return ""
	default:
		return ctx + " must be a string or an object."
	}
}

// checkSelectorFields validates selector fields inside m and returns whether any
// matching key (text/desc/hint/text_regex/res_id/class/editable/clickable) or
// modifier (within/index) was supplied.
func checkSelectorFields(ctx string, m map[string]any, allowIndex bool) (hasKey, hasMod bool, errMsg string) {
	for k := range selectorStringKeys {
		s, ok, msg := checkString(m, k)
		if msg != "" {
			return false, false, msg
		}
		if ok {
			if k == "text_regex" {
				if s != "" {
					hasKey = true
				}
			} else if strings.TrimSpace(s) != "" {
				hasKey = true
			}
		}
	}
	for k := range selectorBoolKeys {
		_, ok, msg := checkStrictBool(m, k)
		if msg != "" {
			return false, false, msg
		}
		if ok {
			hasKey = true
		}
	}
	if hasExplicitNull(m, "within") {
		return false, false, ctx + ".within must be a string or an object."
	}
	if nonNil(m, "within") {
		hasMod = true
		if msg := checkSelectorValue(ctx+".within", m["within"]); msg != "" {
			return false, false, msg
		}
	}
	if allowIndex && nonNil(m, "index") {
		hasMod = true
		n, _, msg := checkInt(m, "index")
		if msg != "" {
			return false, false, msg
		}
		if n < 0 {
			return false, false, "index must be 0 or more."
		}
	}
	return hasKey, hasMod, ""
}

// checkTargetSelector validates a nested target selector (object or non-blank
// text shorthand), shared by phone_type and phone_click.
func checkTargetSelector(ctx string, m map[string]any) (bool, string) {
	if hasExplicitNull(m, "target") {
		return false, "target must be a selector object or non-blank text."
	}
	if !nonNil(m, "target") {
		return false, ""
	}
	switch tv := m["target"].(type) {
	case string:
		if strings.TrimSpace(tv) == "" {
			return false, "target is blank."
		}
	case map[string]any:
		if msg := rejectUnknownKeys(ctx+".target", tv, selectorKeys, nil); msg != "" {
			return false, msg
		}
		hasSelKey, _, msg := checkSelectorFields(ctx+".target", tv, true)
		if msg != "" {
			return false, msg
		}
		if !hasSelKey {
			return false, "target needs a key: text, desc, hint, text_regex, res_id, class, editable or clickable."
		}
	default:
		return false, "target must be a selector object or non-blank text."
	}
	return true, ""
}

func validateToolArgs(toolName string, args map[string]any) *phoneError {
	err := validateToolArgsErr(toolName, args)
	if err == nil {
		return nil
	}
	if epe, ok := err.(*extraPhoneError); ok {
		return &epe.phoneError
	}
	pe, _ := err.(*phoneError)
	return pe
}

func validateToolArgsErr(toolName string, args map[string]any) error {
	spec, ok := toolActions[toolName]
	if !ok {
		return nil
	}
	if spec.local {
		if msg := validateLocalToolArgs(toolName, args); msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		}
		return nil
	}
	if spec.action == "files" {
		return validateFilesArgs(toolName, args)
	}
	if pe := validateActionArgs(spec.action, toolName, args); pe != nil {
		return pe
	}
	return nil
}

func validateLocalToolArgs(toolName string, args map[string]any) string {
	allowed, ok := localToolAllowedKeys[toolName]
	if !ok {
		return ""
	}
	if msg := rejectUnknownKeys(toolName, args, allowed, nil); msg != "" {
		return msg
	}
	switch toolName {
	case "phone_script":
		if _, _, msg := checkString(args, "code"); msg != "" {
			return msg
		}
		if nonNil(args, "args") {
			if _, ok := args["args"].(map[string]any); !ok {
				return "args must be an object."
			}
		}
		if _, _, msg := checkInt(args, "timeout_ms"); msg != "" {
			return msg
		}
		if _, _, msg := checkString(args, "approval_id"); msg != "" {
			return msg
		}
	case "phone_run_script":
		if _, _, msg := checkString(args, "name"); msg != "" {
			return msg
		}
		if nonNil(args, "args") {
			if _, ok := args["args"].(map[string]any); !ok {
				return "args must be an object."
			}
		}
		if _, _, msg := checkInt(args, "timeout_ms"); msg != "" {
			return msg
		}
		if _, _, msg := checkString(args, "approval_id"); msg != "" {
			return msg
		}
	case "phone_scripts":
		action, ok, msg := checkEnum(args, "action", "list", "get", "save", "delete")
		if msg != "" {
			return msg
		}
		if !ok {
			return "action must be list, get, save or delete."
		}
		for _, k := range []string{"name", "description", "code", "approval_id"} {
			if _, _, msg := checkString(args, k); msg != "" {
				return msg
			}
		}
		switch action {
		case "list":
			for _, k := range []string{"name", "description", "code", "approval_id"} {
				if nonNil(args, k) {
					return fmt.Sprintf("%s is not used with action \"list\".", k)
				}
			}
		case "get":
			for _, k := range []string{"description", "code", "approval_id"} {
				if nonNil(args, k) {
					return fmt.Sprintf("%s is not used with action \"get\".", k)
				}
			}
		case "delete":
			for _, k := range []string{"description", "code"} {
				if nonNil(args, k) {
					return fmt.Sprintf("%s is not used with action \"delete\".", k)
				}
			}
		}
	}
	return ""
}

// validateActionArgs checks parameters for both MCP tools and phone_script steps.
func validateActionArgs(action, displayName string, m map[string]any) *phoneError {
	if displayName == "" {
		displayName = action
	}
	if action == "files" {
		if err := validateFilesArgs(displayName, m); err != nil {
			var pe *phoneError
			if epe, ok := err.(*extraPhoneError); ok {
				return &epe.phoneError
			}
			pe, _ = err.(*phoneError)
			return pe
		}
		return nil
	}
	msg := checkActionArgs(action, displayName, m)
	if msg == "" {
		return nil
	}
	return &phoneError{outcomeNotSent, "invalid_args", msg}
}

func checkActionArgs(action, ctx string, m map[string]any) string {
	allowed, ok := actionAllowedKeys[action]
	if !ok {
		return ""
	}
	var hintKeys map[string]bool
	if action == "type" {
		hintKeys = typeSelectorHint
	}
	if msg := rejectUnknownKeys(ctx, m, allowed, hintKeys); msg != "" {
		return msg
	}
	if allowed["settle"] {
		if _, _, msg := checkEnum(m, "settle", "normal", "fast", "none"); msg != "" {
			return msg
		}
	}

	switch action {
	case "status", "update":
		return ""

	case "get_tree":
		if _, _, msg := checkEnum(m, "format", "compact", "json"); msg != "" {
			return msg
		}
		if _, _, msg := checkBool(m, "only_interactive"); msg != "" {
			return msg
		}
		if _, _, msg := checkInt(m, "max_nodes"); msg != "" {
			return msg
		}

	case "screenshot":
		if _, _, msg := checkInt(m, "max_width"); msg != "" {
			return msg
		}
		if _, _, msg := checkInt(m, "quality"); msg != "" {
			return msg
		}
		grid, hasGrid, msg := checkBool(m, "grid")
		if msg != "" {
			return msg
		}
		step, hasStep, msg := checkInt(m, "grid_step")
		if msg != "" {
			return msg
		}
		if hasStep {
			if hasGrid && !grid {
				return "grid_step conflicts with grid:false."
			}
			if step < 10 || step > 200 {
				return "grid_step must be an integer from 10 to 200."
			}
		}
		_, hasCX, msg := checkInt(m, "center_x")
		if msg != "" {
			return msg
		}
		_, hasCY, msg := checkInt(m, "center_y")
		if msg != "" {
			return msg
		}
		hasZoomVal := nonNil(m, "zoom")
		if hasZoomVal {
			z, ok := asFloat64(m["zoom"])
			if !ok || z < 1 || z > 16 {
				return "zoom must be a number from 1 to 16."
			}
		}
		space, hasSpace, msg := checkEnum(m, "coord_space", "screen", "screenshot")
		if msg != "" {
			return msg
		}
		_, hasShotID, msg := checkString(m, "screenshot_id")
		if msg != "" {
			return msg
		}
		hasZoom := hasCX || hasCY || hasZoomVal
		hasCrop := nonNil(m, "crop")
		if hasZoom && hasCrop {
			return "use either crop or center_x, center_y and zoom, not both."
		}
		if hasZoom {
			if !hasCX || !hasCY || !hasZoomVal {
				return "provide center_x, center_y and a zoom factor from 1 to 16."
			}
			if hasShotID && space != "screenshot" {
				return "screenshot_id requires coord_space \"screenshot\"."
			}
		} else if hasSpace || hasShotID {
			return "use center_x, center_y and zoom, or put coord_space and screenshot_id inside crop."
		}
		if hasCrop {
			crop, ok := m["crop"].(map[string]any)
			if !ok {
				return "crop must be an object with x, y, width and height."
			}
			if msg := rejectUnknownKeys(ctx+".crop", crop, screenshotCropKeys, nil); msg != "" {
				return msg
			}
			x, hasX, msg := checkInt(crop, "x")
			if msg != "" {
				return "crop." + msg
			}
			y, hasY, msg := checkInt(crop, "y")
			if msg != "" {
				return "crop." + msg
			}
			w, hasW, msg := checkInt(crop, "width")
			if msg != "" {
				return "crop." + msg
			}
			h, hasH, msg := checkInt(crop, "height")
			if msg != "" {
				return "crop." + msg
			}
			if !hasX || !hasY || !hasW || !hasH || x < 0 || y < 0 || w < 1 || h < 1 {
				return "crop requires integer x >= 0, y >= 0, width >= 1 and height >= 1."
			}
			cSpace, _, msg := checkEnum(crop, "coord_space", "screen", "screenshot")
			if msg != "" {
				return "crop." + msg
			}
			_, hasCShot, msg := checkString(crop, "screenshot_id")
			if msg != "" {
				return "crop." + msg
			}
			if hasCShot && cSpace != "screenshot" {
				return "crop.screenshot_id requires crop.coord_space \"screenshot\"."
			}
		}

	case "click":
		_, hasNodeID, msg := checkStrictInt(m, "node_id")
		if msg != "" {
			return msg
		}
		hasTarget, msg := checkTargetSelector(ctx, m)
		if msg != "" {
			return msg
		}
		hasTopSelAny := false
		for k := range selectorKeys {
			if _, ok := m[k]; ok {
				hasTopSelAny = true
				break
			}
		}
		if hasTarget && hasTopSelAny {
			return "do not mix target with top-level selector keys."
		}
		var hasSelKey, hasSelMod bool
		if !hasTarget {
			hasSelKey, hasSelMod, msg = checkSelectorFields(ctx, m, true)
			if msg != "" {
				return msg
			}
		}
		_, hasX, msg := checkStrictInt(m, "x")
		if msg != "" {
			return msg
		}
		_, hasY, msg := checkStrictInt(m, "y")
		if msg != "" {
			return msg
		}
		space, hasSpace, msg := checkEnum(m, "coord_space", "screen", "screenshot")
		if msg != "" {
			return msg
		}
		_, hasShotID, msg := checkString(m, "screenshot_id")
		if msg != "" {
			return msg
		}
		longClick, _, msg := checkBool(m, "long_click")
		if msg != "" {
			return msg
		}
		doubleClick, _, msg := checkBool(m, "double_click")
		if msg != "" {
			return msg
		}
		if longClick && doubleClick {
			return "cannot combine long_click and double_click."
		}
		for _, bk := range []string{"return_screenshot", "return_tree"} {
			if _, _, msg := checkBool(m, bk); msg != "" {
				return msg
			}
		}
		hasCoords := hasX || hasY
		hasCoordMod := hasSpace || hasShotID
		if hasSelMod && !hasSelKey {
			return "within and index require a selector key: text, desc, hint, text_regex, res_id, class, editable or clickable."
		}
		modes := 0
		if hasNodeID {
			modes++
		}
		if hasSelKey || hasTarget {
			modes++
		}
		if hasCoords {
			modes++
		}
		if modes > 1 {
			return "provide only one target: node_id, a selector (top-level or target), or x and y."
		}
		if hasCoords && (!hasX || !hasY) {
			return "coordinate clicks need both x and y."
		}
		if hasCoordMod && !hasCoords {
			return "use coord_space and screenshot_id with x and y only."
		}
		if hasShotID && space != "screenshot" {
			return "screenshot_id requires coord_space \"screenshot\"."
		}
		if modes == 0 {
			return "provide node_id, a selector (top-level or target), or x and y."
		}

	case "clipboard":
		switch m["action"] {
		case "read":
			if _, ok := m["text"]; ok {
				return "read does not take text."
			}
		case "write":
			if _, ok := m["text"].(string); !ok {
				return "write requires a text string."
			}
		default:
			return "action must be read or write."
		}
	case "files":
		// Handled by validateFilesArgs in validateActionArgs / validateToolArgs.
		return ""
	case "type":
		if hasExplicitNull(m, "text") {
			return "text must be a string."
		}
		_, hasText, msg := checkString(m, "text")
		if msg != "" {
			return msg
		}
		_, hasNodeID, msg := checkStrictInt(m, "node_id")
		if msg != "" {
			return msg
		}
		submit, _, msg := checkBool(m, "submit")
		if msg != "" {
			return msg
		}
		for _, bk := range []string{"append", "ime_fallback", "return_tree"} {
			if _, _, msg := checkBool(m, bk); msg != "" {
				return msg
			}
		}
		hasTarget, msg := checkTargetSelector(ctx, m)
		if msg != "" {
			return msg
		}
		if hasNodeID && hasTarget {
			return "provide either node_id or target, not both."
		}
		if hasTarget {
			if tv, ok := m["target"].(map[string]any); ok {
				if ed, hasEd := tv["editable"].(bool); hasEd && !ed {
					return "phone_type target cannot use editable:false."
				}
			}
		}
		if !hasText && !submit {
			return "text is required unless submit is true."
		}

	case "scroll":
		_, hasDir, msg := checkEnum(m, "direction", "down", "up", "left", "right")
		if msg != "" {
			return msg
		}
		_, hasNodeID, msg := checkStrictInt(m, "node_id")
		if msg != "" {
			return msg
		}
		_, hasUntil, msg := checkString(m, "until_text")
		if msg != "" {
			return msg
		}
		_, hasExact, msg := checkBool(m, "exact")
		if msg != "" {
			return msg
		}
		_, hasMaxScrolls, msg := checkInt(m, "max_scrolls")
		if msg != "" {
			return msg
		}
		_, hasX1, msg := checkStrictInt(m, "x1")
		if msg != "" {
			return msg
		}
		_, hasY1, msg := checkStrictInt(m, "y1")
		if msg != "" {
			return msg
		}
		_, hasX2, msg := checkStrictInt(m, "x2")
		if msg != "" {
			return msg
		}
		_, hasY2, msg := checkStrictInt(m, "y2")
		if msg != "" {
			return msg
		}
		_, hasDur, msg := checkInt(m, "duration_ms")
		if msg != "" {
			return msg
		}
		space, hasSpace, msg := checkEnum(m, "coord_space", "screen", "screenshot")
		if msg != "" {
			return msg
		}
		_, hasShotID, msg := checkString(m, "screenshot_id")
		if msg != "" {
			return msg
		}
		if _, _, msg := checkBool(m, "return_tree"); msg != "" {
			return msg
		}
		hasSwipe := hasX1 || hasY1 || hasX2 || hasY2
		hasDirOpts := hasDir || hasNodeID || hasUntil || hasExact || hasMaxScrolls
		if hasSwipe {
			if hasDirOpts {
				return "do not combine coordinate swipe (x1, y1, x2, y2) with direction, node_id, until_text, exact or max_scrolls."
			}
			if !hasX1 || !hasY1 || !hasX2 || !hasY2 {
				return "coordinate swipes need x1, y1, x2 and y2."
			}
			if hasShotID && space != "screenshot" {
				return "screenshot_id requires coord_space \"screenshot\"."
			}
		} else if hasDur || hasSpace || hasShotID {
			return "coordinate swipes need x1, y1, x2 and y2."
		}

	case "wait":
		hasSelKey, hasSelMod, msg := checkSelectorFields(ctx, m, false)
		if msg != "" {
			return msg
		}
		textGone, hasGone, msg := checkString(m, "text_gone")
		if msg != "" {
			return msg
		}
		pkg, hasPkg, msg := checkString(m, "package")
		if msg != "" {
			return msg
		}
		if _, _, msg := checkBool(m, "exact"); msg != "" {
			return msg
		}
		if n, ok, msg := checkInt(m, "timeout_ms"); msg != "" {
			return msg
		} else if ok && n < 0 {
			return "timeout_ms must be 0 or more."
		}
		if _, _, msg := checkBool(m, "return_tree"); msg != "" {
			return msg
		}
		if hasSelMod && !hasSelKey {
			return "within needs a selector key: text, desc, hint, text_regex, res_id, class, editable or clickable."
		}
		hasCond := hasSelKey || (hasGone && strings.TrimSpace(textGone) != "") || (hasPkg && strings.TrimSpace(pkg) != "")
		if !hasCond {
			return "provide text, text_gone, package or a selector (desc, hint, text_regex, res_id, class, editable, clickable, within)."
		}

	case "drag":
		checkDragEnd := func(label, nodeKey, selKey, xKey, yKey string) (usesCoords bool, errMsg string) {
			_, hasNode, msg := checkStrictInt(m, nodeKey)
			if msg != "" {
				return false, msg
			}
			if hasExplicitNull(m, selKey) {
				return false, selKey + " must be a selector object or non-blank text."
			}
			hasSel := nonNil(m, selKey)
			if hasSel {
				switch sv := m[selKey].(type) {
				case string:
					if strings.TrimSpace(sv) == "" {
						return false, selKey + " is blank."
					}
				case map[string]any:
					if msg := rejectUnknownKeys(ctx+"."+selKey, sv, selectorKeys, nil); msg != "" {
						return false, msg
					}
					hasSelKey, _, msg := checkSelectorFields(ctx+"."+selKey, sv, true)
					if msg != "" {
						return false, msg
					}
					if !hasSelKey {
						return false, selKey + " needs a key: text, desc, hint, text_regex, res_id, class, editable or clickable."
					}
				default:
					return false, selKey + " must be a selector object or non-blank text."
				}
			}
			_, hasX, msg := checkStrictInt(m, xKey)
			if msg != "" {
				return false, msg
			}
			_, hasY, msg := checkStrictInt(m, yKey)
			if msg != "" {
				return false, msg
			}
			hasCoords := hasX || hasY
			modes := 0
			if hasNode {
				modes++
			}
			if hasSel {
				modes++
			}
			if hasCoords {
				modes++
			}
			if modes > 1 {
				return false, fmt.Sprintf("specify drag %s using one of %s, %s, or %s/%s.", label, nodeKey, selKey, xKey, yKey)
			}
			if hasCoords && (!hasX || !hasY) {
				return false, fmt.Sprintf("drag %s coordinates need both %s and %s.", label, xKey, yKey)
			}
			if modes == 0 {
				return false, fmt.Sprintf("provide a drag %s: %s, %s selector, or %s and %s.", label, nodeKey, selKey, xKey, yKey)
			}
			return hasCoords, ""
		}
		fromCoords, msg := checkDragEnd("start", "from_node_id", "from", "x1", "y1")
		if msg != "" {
			return msg
		}
		toCoords, msg := checkDragEnd("end", "to_node_id", "to", "x2", "y2")
		if msg != "" {
			return msg
		}
		space, hasSpace, msg := checkEnum(m, "coord_space", "screen", "screenshot")
		if msg != "" {
			return msg
		}
		_, hasShotID, msg := checkString(m, "screenshot_id")
		if msg != "" {
			return msg
		}
		if !(fromCoords || toCoords) && (hasSpace || hasShotID) {
			return "use coord_space and screenshot_id only with x1/y1 or x2/y2."
		}
		if hasShotID && space != "screenshot" {
			return "screenshot_id requires coord_space \"screenshot\"."
		}
		if hold, hasHold, msg := checkInt(m, "hold_ms"); msg != "" {
			return msg
		} else if hasHold && (hold < 0 || hold > 3000) {
			return "hold_ms must be an integer from 0 to 3000."
		}
		if dur, hasDur, msg := checkInt(m, "duration_ms"); msg != "" {
			return msg
		} else if hasDur && (dur < 50 || dur > 5000) {
			return "duration_ms must be an integer from 50 to 5000."
		}
		for _, bk := range []string{"return_screenshot", "return_tree"} {
			if _, _, msg := checkBool(m, bk); msg != "" {
				return msg
			}
		}

	case "pinch":
		if !nonNil(m, "scale") {
			return "scale must be a number from 0.1 to 10.0 and not equal to 1.0."
		}
		scale, ok := asFloat64(m["scale"])
		if !ok || scale < 0.1 || scale > 10.0 || scale == 1.0 {
			return "scale must be a number from 0.1 to 10.0 and not equal to 1.0."
		}
		_, hasNodeID, msg := checkStrictInt(m, "node_id")
		if msg != "" {
			return msg
		}
		_, hasCX, msg := checkStrictInt(m, "center_x")
		if msg != "" {
			return msg
		}
		_, hasCY, msg := checkStrictInt(m, "center_y")
		if msg != "" {
			return msg
		}
		hasCenter := hasCX || hasCY
		if hasNodeID && hasCenter {
			return "use either node_id or center_x/center_y, not both."
		}
		if hasCenter && (!hasCX || !hasCY) {
			return "provide both center_x and center_y."
		}
		space, hasSpace, msg := checkEnum(m, "coord_space", "screen", "screenshot")
		if msg != "" {
			return msg
		}
		_, hasShotID, msg := checkString(m, "screenshot_id")
		if msg != "" {
			return msg
		}
		if !hasCenter && (hasSpace || hasShotID) {
			return "use coord_space and screenshot_id only with center_x and center_y."
		}
		if hasShotID && space != "screenshot" {
			return "screenshot_id requires coord_space \"screenshot\"."
		}
		if dur, hasDur, msg := checkInt(m, "duration_ms"); msg != "" {
			return msg
		} else if hasDur && (dur < 100 || dur > 2000) {
			return "duration_ms must be an integer from 100 to 2000."
		}
		for _, bk := range []string{"return_screenshot", "return_tree"} {
			if _, _, msg := checkBool(m, bk); msg != "" {
				return msg
			}
		}

	case "key":
		keyName, ok, msg := checkEnum(m, "key",
			"enter", "backspace", "delete", "tab", "escape",
			"move_home", "move_end", "page_up", "page_down", "select_all",
			"dpad_up", "dpad_down", "dpad_left", "dpad_right", "dpad_center")
		if msg != "" {
			return msg
		}
		if !ok {
			return "key is required."
		}
		if rep, hasRep, msg := checkInt(m, "repeat"); msg != "" {
			return msg
		} else if hasRep {
			if rep < 1 || rep > 20 {
				return "repeat must be an integer from 1 to 20."
			}
			if keyName == "select_all" && rep != 1 {
				return "select_all cannot be repeated."
			}
		}
		if _, _, msg := checkBool(m, "return_tree"); msg != "" {
			return msg
		}

	case "global_action":
		_, ok, msg := checkEnum(m, "action", "back", "home", "recents", "notifications", "quick_settings", "dismiss_notifications", "wake", "lock")
		if msg != "" {
			return msg
		}
		if !ok {
			return "action must be one of back, home, recents, notifications, quick_settings, dismiss_notifications, wake, lock."
		}
		if _, _, msg := checkBool(m, "return_tree"); msg != "" {
			return msg
		}

	case "list_apps":
		if _, _, msg := checkString(m, "query"); msg != "" {
			return msg
		}

	case "open_app":
		app, ok, msg := checkString(m, "app")
		if msg != "" {
			return msg
		}
		if !ok || strings.TrimSpace(app) == "" {
			return "app is required."
		}
		if n, ok, msg := checkInt(m, "timeout_ms"); msg != "" {
			return msg
		} else if ok && n < 0 {
			return "timeout_ms must be 0 or more."
		}
		if _, _, msg := checkBool(m, "return_tree"); msg != "" {
			return msg
		}

	case "open_url":
		rawURL, ok, msg := checkString(m, "url")
		if msg != "" {
			return msg
		}
		if !ok || strings.TrimSpace(rawURL) == "" {
			return "url is required."
		}
		if _, _, msg := checkBool(m, "allow_deep_link"); msg != "" {
			return msg
		}
		pkg, hasPkg, msg := checkString(m, "wait_package")
		if msg != "" {
			return msg
		}
		if hasPkg && strings.TrimSpace(pkg) == "" {
			return "wait_package is blank."
		}
		if n, ok, msg := checkInt(m, "timeout_ms"); msg != "" {
			return msg
		} else if ok && n < 0 {
			return "timeout_ms must be 0 or more."
		} else if ok && !hasPkg {
			return "timeout_ms needs wait_package."
		}
		if _, _, msg := checkBool(m, "return_tree"); msg != "" {
			return msg
		}

	case "get_notifications":
		if _, _, msg := checkString(m, "package_filter"); msg != "" {
			return msg
		}
		if _, _, msg := checkInt(m, "limit"); msg != "" {
			return msg
		}
		if _, _, msg := checkBool(m, "only_replyable"); msg != "" {
			return msg
		}

	case "reply_notification":
		rk, ok, msg := checkString(m, "reply_key")
		if msg != "" {
			return msg
		}
		if !ok || rk == "" {
			return "reply_key is required."
		}
		text, ok, msg := checkString(m, "message")
		if msg != "" {
			return msg
		}
		if !ok || text == "" {
			return "message is required."
		}
		if _, _, msg := checkString(m, "operation_id"); msg != "" {
			return msg
		}
		if _, _, msg := checkBool(m, "allow_duplicate"); msg != "" {
			return msg
		}

	case "read_list":
		if _, _, msg := checkEnum(m, "direction", "down", "up"); msg != "" {
			return msg
		}
		if _, _, msg := checkInt(m, "max_scrolls"); msg != "" {
			return msg
		}
		if _, _, msg := checkInt(m, "max_items"); msg != "" {
			return msg
		}
		if hasExplicitNull(m, "within") {
			return ctx + ".within must be a string or an object."
		}
		if nonNil(m, "within") {
			if msg := checkSelectorValue(ctx+".within", m["within"]); msg != "" {
				return msg
			}
		}
		if _, _, msg := checkString(m, "item_res_id"); msg != "" {
			return msg
		}
		if _, _, msg := checkString(m, "stop_on_text"); msg != "" {
			return msg
		}
		if _, _, msg := checkBool(m, "exact"); msg != "" {
			return msg
		}
		if _, _, msg := checkString(m, "stop_regex"); msg != "" {
			return msg
		}
		if nonNil(m, "group_selector") {
			if msg := checkSelectorValue(ctx+".group_selector", m["group_selector"]); msg != "" {
				return msg
			}
		}
		if _, _, msg := checkBool(m, "return_tree"); msg != "" {
			return msg
		}

	case "find":
		hasSelKey, _, msg := checkSelectorFields(ctx, m, true)
		if msg != "" {
			return msg
		}
		if n, ok, msg := checkInt(m, "max"); msg != "" {
			return msg
		} else if ok && n < 1 {
			return "max must be 1 or more."
		}
		if !hasSelKey {
			return "give a selector: text, desc, hint, text_regex, res_id, class, editable or clickable."
		}
	}
	return ""
}

func validateFilesArgs(ctx string, m map[string]any) error {
	if msg := rejectUnknownKeys(ctx, m, actionAllowedKeys["files"], nil); msg != "" {
		return &phoneError{outcomeNotSent, "invalid_args", msg}
	}
	act, hasAct, msg := checkString(m, "action")
	if msg != "" {
		return &phoneError{outcomeNotSent, "invalid_args", msg}
	}
	if !hasAct {
		return &phoneError{outcomeNotSent, "invalid_args", `action must be "copy", "write", "list", or "get".`}
	}
	switch act {
	case "copy":
		if msg := rejectUnknownKeys(ctx, m, fileCopyKeys, nil); msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		}
		source, hasSource, msg := checkString(m, "source")
		if msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		}
		if !hasSource || strings.TrimSpace(source) == "" || !isValidFileID(source) {
			return &phoneError{outcomeNotSent, "invalid_args", "source must be a valid non-blank file_id."}
		}
		dest, hasDest, msg := checkEnum(m, "destination", fileDestGallery, fileDestDownloads)
		if msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		}
		if !hasDest || dest == "" {
			return &phoneError{outcomeNotSent, "invalid_args", `destination must be "gallery" or "downloads".`}
		}
		if fn, hasFn, msg := checkString(m, "filename"); msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		} else if hasFn {
			if errMsg := validateFilename(fn); errMsg != "" {
				return &phoneError{outcomeNotSent, "invalid_args", errMsg}
			}
		}
		if op, hasOp, msg := checkString(m, "operation_id"); msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		} else if hasOp {
			trimmed := strings.TrimSpace(op)
			if trimmed == "" || len(trimmed) > 128 {
				return &phoneError{outcomeNotSent, "invalid_args", "operation_id must be 1 to 128 non-blank characters."}
			}
		}
		return nil

	case "write":
		if msg := rejectUnknownKeys(ctx, m, fileWriteKeys, nil); msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		}
		fn, hasFn, msg := checkString(m, "filename")
		if msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		}
		if !hasFn {
			return &phoneError{outcomeNotSent, "invalid_args", "filename is required for write."}
		}
		if errMsg := validateFilename(fn); errMsg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", errMsg}
		}
		dest, hasDest, msg := checkEnum(m, "destination", fileDestGallery, fileDestDownloads)
		if msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		}
		if !hasDest || dest == "" {
			return &phoneError{outcomeNotSent, "invalid_args", `destination must be "gallery" or "downloads".`}
		}
		mimeVal, hasMime, msg := checkString(m, "mime_type")
		if msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		}
		if !hasMime || strings.TrimSpace(mimeVal) == "" {
			return &phoneError{outcomeNotSent, "invalid_args", "mime_type is required for write."}
		}
		normMIME := normalizeFileMIME(mimeVal)
		if !isMIMEAllowedForDestination(normMIME, dest) {
			return &phoneError{outcomeNotSent, "invalid_file_type",
				fmt.Sprintf("file type %q is not allowed for destination %q.", normMIME, dest)}
		}
		op, hasOp, msg := checkString(m, "operation_id")
		if msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		}
		trimmedOp := strings.TrimSpace(op)
		if !hasOp || trimmedOp == "" || len(trimmedOp) > 128 {
			return &phoneError{outcomeNotSent, "invalid_args", "operation_id is required (1 to 128 characters)."}
		}
		b64, hasB64, msg := checkString(m, "data_base64")
		if msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		}
		if !hasB64 || strings.TrimSpace(b64) == "" {
			return &phoneError{outcomeNotSent, "invalid_args", "data_base64 is required for write."}
		}
		cleanB64 := strings.Map(func(r rune) rune {
			if r == '\n' || r == '\r' || r == ' ' || r == '\t' {
				return -1
			}
			return r
		}, b64)
		raw, err := base64.StdEncoding.DecodeString(cleanB64)
		if err != nil {
			return &phoneError{outcomeNotSent, "invalid_args", "data_base64 is not valid Base64."}
		}
		if len(raw) == 0 {
			return &phoneError{outcomeNotSent, "invalid_args", "File content must not be empty."}
		}
		if len(raw) > maxInlineFileBytes {
			return &extraPhoneError{
				phoneError: phoneError{
					outcomeNotSent,
					"file_too_large",
					fmt.Sprintf("Inline file is %d bytes (limit %d). Upload larger files via POST /files then call phone_files copy.", len(raw), maxInlineFileBytes),
				},
				Extra: map[string]any{"size_bytes": len(raw), "max_bytes": maxInlineFileBytes},
			}
		}
		if !matchesMIMEContent(normMIME, raw) {
			return &phoneError{outcomeNotSent, "invalid_file_type",
				fmt.Sprintf("File content does not match declared mime_type %q.", normMIME)}
		}
		if sha, hasSha, msg := checkString(m, "sha256"); msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		} else if hasSha {
			if !isValidSHA256Hex(sha) {
				return &phoneError{outcomeNotSent, "invalid_args", "sha256 must be a 64-character lowercase hex string."}
			}
			if sha256HexBytes(raw) != sha {
				return &phoneError{outcomeNotSent, "checksum_mismatch", "Decoded file SHA-256 does not match the provided sha256."}
			}
		}
		return nil

	case "list":
		if msg := rejectUnknownKeys(ctx, m, fileListKeys, nil); msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		}
		if _, _, msg := checkEnum(m, "location", fileLocInbox, fileLocHandles); msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		}
		if _, _, msg := checkString(m, "query"); msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		}
		if n, hasLim, msg := checkInt(m, "limit"); msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		} else if hasLim && (n < 1 || n > 50) {
			return &phoneError{outcomeNotSent, "invalid_args", "limit must be between 1 and 50."}
		}
		return nil

	case "get":
		if msg := rejectUnknownKeys(ctx, m, fileGetKeys, nil); msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		}
		fid, hasFid, msg := checkString(m, "file_id")
		if msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		}
		if !hasFid || !isValidFileID(fid) {
			return &phoneError{outcomeNotSent, "invalid_args", "file_id must be a valid handle."}
		}
		if _, _, msg := checkEnum(m, "encoding", "base64", "metadata"); msg != "" {
			return &phoneError{outcomeNotSent, "invalid_args", msg}
		}
		return nil

	default:
		return &phoneError{outcomeNotSent, "invalid_args", `action must be "copy", "write", "list", or "get".`}
	}
}
