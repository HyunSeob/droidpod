package main

import (
	"encoding/json"
	"errors"
	"maps"
	"slices"
	"strings"
)

// tsContract describes saved JSON arguments. No caller-supplied TypeScript
// fragments enter a declaration. A nil contract selects inline inference.
type tsContract map[string]tsField

type tsField struct {
	Type       string // string, number, boolean, null, array or object
	Optional   bool
	Properties tsContract
	Items      *tsField
}

var errTSArgs = errors.New("args must match the saved argument contract")
var errTSShape = errors.New("argument type is too large or deeply nested")

// Use the exact JSON value the VM will receive. Keys are JSON-quoted, sorted
// and types widened, so e.g. changing a URL does not invalidate a check.
func tsArgs(args map[string]any, contract tsContract) (shape, data string, err error) {
	if args == nil {
		args = map[string]any{}
	}
	raw, err := json.Marshal(args)
	if err != nil || len(raw) > maxScriptResultBytes {
		return "", "", errors.New("args must be a bounded JSON object")
	}
	var values map[string]any
	if json.Unmarshal(raw, &values) != nil {
		return "", "", errors.New("invalid JSON arguments")
	}
	var schema *tsField
	if contract != nil {
		schema = &tsField{Type: "object", Properties: contract}
	}
	// Even a one-digit array item needs two bytes with its separator.
	// Allow every node in a bounded JSON payload. The separate depth and
	// deduplicated shape limits still apply, as does this work bound when
	// expanding absent optional fields from a saved contract.
	budget := maxScriptResultBytes / 2
	shape, err = tsJSONType(values, schema, true, 0, &budget)
	if len(shape) > maxScriptCodeBytes {
		return "", "", errTSShape
	}
	return shape, string(raw), err
}

// present=false builds a declared type for an absent optional property or
// empty array. Even on a cache hit all supplied values must be validated.
func tsJSONType(value any, schema *tsField, present bool, depth int, budget *int) (string, error) {
	*budget--
	if depth > 32 || *budget < 0 {
		return "", errTSShape
	}
	kind := "null"
	switch value.(type) {
	case string:
		kind = "string"
	case float64:
		kind = "number"
	case bool:
		kind = "boolean"
	case []any:
		kind = "array"
	case map[string]any:
		kind = "object"
	}
	if schema != nil {
		if present && kind != schema.Type {
			return "", errTSArgs
		}
		kind = schema.Type
	}
	switch kind {
	case "string", "number", "boolean", "null":
		return kind, nil
	case "array":
		values, _ := value.([]any)
		types := map[string]bool{}
		var item *tsField
		if schema != nil {
			item = schema.Items
			if item == nil {
				return "", errTSArgs
			}
		}
		if len(values) == 0 {
			if item == nil {
				return "ReadonlyArray<unknown>", nil
			}
			t, err := tsJSONType(nil, item, false, depth+1, budget)
			if err != nil {
				return "", err
			}
			types[t] = true
		}
		unionBytes := 0
		for _, v := range values {
			t, err := tsJSONType(v, item, true, depth+1, budget)
			if err != nil {
				return "", err
			}
			if !types[t] {
				unionBytes += len(t) + 1
				if unionBytes > maxScriptCodeBytes {
					return "", errTSShape
				}
				types[t] = true
			}
		}
		return "ReadonlyArray<" + strings.Join(slices.Sorted(maps.Keys(types)), "|") + ">", nil
	case "object":
		values, _ := value.(map[string]any)
		keys := maps.Keys(values)
		if schema != nil {
			for k := range values {
				if _, ok := schema.Properties[k]; !ok {
					return "", errTSArgs
				}
			}
			keys = maps.Keys(schema.Properties)
		}
		var b strings.Builder
		b.WriteString("{")
		for _, k := range slices.Sorted(keys) {
			v, ok := values[k]
			var field *tsField
			if schema != nil {
				f := schema.Properties[k]
				if present && !ok && !f.Optional {
					return "", errTSArgs
				}
				field = &f
			}
			t, err := tsJSONType(v, field, ok, depth+1, budget)
			if err != nil {
				return "", err
			}
			name, _ := json.Marshal(k)
			b.WriteString("readonly ")
			b.Write(name)
			if field != nil && field.Optional {
				b.WriteByte('?')
			}
			b.WriteString(":" + t + ";")
			if b.Len() > maxScriptCodeBytes {
				return "", errTSShape
			}
		}
		return b.String() + "}", nil
	default:
		return "", errTSArgs
	}
}
