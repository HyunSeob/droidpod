// Modified by DroidPod to use the embedded compiler packages.
package sourcemap

import "github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/core"

type Source interface {
	Text() string
	FileName() string
	ECMALineMap() []core.TextPos
}
