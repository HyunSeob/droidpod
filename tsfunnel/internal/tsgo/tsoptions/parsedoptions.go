// Modified by DroidPod to use the embedded compiler packages.
package tsoptions

import (
	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/contentmapper"
	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/core"
)

type ParsedOptions struct {
	CompilerOptions *core.CompilerOptions `json:"compilerOptions"`
	WatchOptions    *core.WatchOptions    `json:"watchOptions"`
	TypeAcquisition *core.TypeAcquisition `json:"typeAcquisition"`

	FileNames         []string                 `json:"fileNames"`
	ProjectReferences []*core.ProjectReference `json:"projectReferences"`
	ContentMappers    []*contentmapper.Mapper  `json:"contentMappers"`
}
