// Modified by DroidPod to use the embedded compiler packages.
package printer

import (
	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/ast"
	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/tspath"
)

type SourceFileMetaDataProvider interface {
	GetSourceFileMetaData(path tspath.Path) *ast.SourceFileMetaData
}
