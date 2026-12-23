// Modified by DroidPod to use the embedded compiler packages.
package printer

import (
	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/ast"
	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/core"
	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/tsoptions"
	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/tspath"
)

// NOTE: EmitHost operations must be thread-safe
type EmitHost interface {
	Options() *core.CompilerOptions
	SourceFiles() []*ast.SourceFile
	UseCaseSensitiveFileNames() bool
	GetCurrentDirectory() string
	CommonSourceDirectory() string
	IsEmitBlocked(file string) bool
	WriteFile(fileName string, text string) error
	GetEmitModuleFormatOfFile(file ast.HasFileName) core.ModuleKind
	GetEmitResolver() EmitResolver
	GetProjectReferenceFromSource(path tspath.Path) *tsoptions.SourceOutputAndProjectReference
	IsSourceFileFromExternalLibrary(file *ast.SourceFile) bool
}
