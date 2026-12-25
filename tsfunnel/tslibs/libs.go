// Package tslibs provides the ES2020 declarations available in the script VM.
package tslibs

import "embed"

//go:embed lib.*.d.ts
var Libraries embed.FS
