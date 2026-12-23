// DroidPod sends English diagnostics to MCP. The upstream locale bundles
// are omitted. The default strings live in diagnostics_generated.go.
package diagnostics

import "golang.org/x/text/language"

var matcher = language.NewMatcher([]language.Tag{language.English})
var localeFuncs = []func() map[Key]string{nil}
