// Package tsgo provides the read-only ES2020 declaration tree for DroidPod.
package tsgo

import "embed"

//go:embed libs/lib.*.d.ts
var Libraries embed.FS
