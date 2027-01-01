package main

import (
	"encoding/base64"
	"strings"
	"unicode"

	"github.com/dop251/goja"
)

// Android resolves the volume and checks the actual directory components.
func validSharedPath(path string) bool {
	if len(path) > 4096 || !(path == "/sdcard" || strings.HasPrefix(path, "/sdcard/") || strings.HasPrefix(path, "/storage/")) ||
		strings.Contains(path, "\\") || strings.IndexFunc(path, unicode.IsControl) >= 0 {
		return false
	}
	parts := strings.Split(path[1:], "/")
	for _, part := range parts {
		if part == "" || part == "." || part == ".." || len(part) > 255 {
			return false
		}
	}
	if parts[0] == "storage" {
		parts = parts[2:]
		if len(parts) > 0 && strings.HasPrefix(path, "/storage/emulated/") {
			parts = parts[1:]
		}
	} else {
		parts = parts[1:]
	}
	if len(parts) >= 2 && strings.EqualFold(parts[0], "Android") && (strings.EqualFold(parts[1], "data") || strings.EqualFold(parts[1], "obb")) {
		return false
	}
	return true
}

func (s *scriptRun) installFiles() error {
	receiver := s.vm.CreateObject(nil)
	for _, o := range operations {
		if o.receiver != "files" {
			continue
		}
		if err := receiver.Set(o.name, func(c goja.FunctionCall) goja.Value { return s.fileCall(o, c) }); err != nil {
			return err
		}
	}
	return s.vm.Set("files", receiver)
}

const fileChunkBytes = 128 << 10

func (s *scriptRun) fileCall(o operation, c goja.FunctionCall) goja.Value {
	name := "files." + o.name
	if !s.preflight(name) {
		return goja.Undefined()
	}
	invalid := func() { s.throw(name, "invalid_args", outcomeNotSent, "Expected "+o.method(), nil) }
	p := map[string]any{"op": o.name}
	required, optional := 1, false
	switch o.name {
	case "roots":
		required = 0
	case "write":
		required, optional = 2, true
	case "list", "search", "read":
		optional = true
	case "copy", "move":
		required = 2
	}
	n := len(c.Arguments)
	if n != required && !(optional && n == required+1) {
		invalid()
	}
	for i := 0; i < required; i++ {
		if !goja.IsString(c.Argument(i)) {
			invalid()
		}
		v := c.Argument(i).String()
		switch {
		case i == 0 && o.key == "query":
			if strings.TrimSpace(v) == "" || len(v) > 255 {
				invalid()
			}
			p["query"] = v
		case i == 1 && o.name == "write":
			p["data"] = v
		default:
			if !validSharedPath(v) {
				invalid()
			}
			if i == 0 {
				p["path"] = v
			} else {
				p["to"] = v
			}
		}
	}
	if optional {
		for k, v := range s.objArg(name, o.control, c.Argument(required)) {
			num, integer := wholeNumber(v)
			list := o.name == "list" || o.name == "search"
			switch {
			case k == "path" && o.name == "search":
				if str, ok := v.(string); !ok || !validSharedPath(str) {
					invalid()
				}
			case k == "offset" && integer && num >= 0 && ((list && num <= 100000) || (o.name == "read" && num < 1<<53)):
			case k == "limit" && list && integer && num >= 1 && num <= 100:
			case k == "max_bytes" && o.name == "read" && integer && num >= 1 && num <= fileChunkBytes:
			case k == "encoding" && (o.name == "read" || o.name == "write") && (v == "utf8" || v == "base64"):
			case k == "mode" && o.name == "write" && (v == "create" || v == "replace" || v == "append"):
			default:
				invalid()
			}
			p[k] = v
		}
	}
	if o.name == "write" {
		data := p["data"].(string)
		size := len(data)
		if p["encoding"] == "base64" {
			if size > base64.StdEncoding.EncodedLen(fileChunkBytes) || strings.ContainsAny(data, "\r\n") {
				invalid()
			}
			raw, err := base64.StdEncoding.Strict().DecodeString(data)
			if err != nil {
				invalid()
			}
			size = len(raw)
		}
		if size > fileChunkBytes {
			invalid()
		}
	}
	m := s.call(name, o.action, o.control, p)
	if m == nil {
		return goja.Undefined()
	}
	if m["ok"] != true {
		s.stop("bridge_bad_response", "Invalid shared file receipt.", name)
		return goja.Undefined()
	}
	if o.control && m["outcome"] == outcomeSent {
		return s.vm.ToValue(map[string]any{"outcome": outcomeSent})
	}
	if !o.control && m["result"] != nil {
		return s.vm.ToValue(m["result"])
	}
	s.stop("bridge_bad_response", "Missing file result.", name)
	return goja.Undefined()
}
