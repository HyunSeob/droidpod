package main

import (
	"context"
	"crypto/sha256"
	_ "embed"
	"strings"
	"time"

	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo"
	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/ast"
	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/compiler"
	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/core"
	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/scanner"
	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/tsoptions"
	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/vfs"
	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/vfs/iovfs"
	"github.com/dop251/goja"
	"tailscale.com/util/lru"
)

//go:embed script-api.d.ts
var tsAPI string

const (
	tsCheckTimeout   = 2 * time.Second
	tsMaxDiagnostics = 8
	tsScriptPath     = "/script.ts"
	tsAPIPath        = "/api.d.ts"
	tsGlobalsPath    = "/globals.d.ts"
	tsPrefix         = "function __droidpod_run() {\n"
	tsCall           = "\n__droidpod_run();"
	tsSuffix         = "\n}" + tsCall
)

type tsRequest struct {
	Code, Target, APIRev string
	Args                 map[string]any
	Contract             tsContract
}

// Only the program is shared. The arguments are the validated JSON snapshot
// for this invocation, never part of the cached result.
type checkedScript struct {
	program          *goja.Program
	target, argsJSON string
}

type tsDiagnostic struct {
	Line    int    `json:"line"`
	Column  int    `json:"column"`
	Message string `json:"message"`
}

type tsSignature struct {
	target, apiRev string
	argsType       [32]byte
}

type tsKey struct {
	tsSignature
	source [32]byte
}

// Each checker serializes the compiler and its lazy binding caches. Waiting
// callers share the compilation deadline. Execution never holds this gate.
type tsChecker struct {
	gate         chan struct{}
	declarations map[string]*ast.SourceFile
	bases        lru.Cache[tsSignature, *compiler.Program]
	results      lru.Cache[tsKey, *goja.Program]
}

func newTSChecker() *tsChecker {
	c := &tsChecker{gate: make(chan struct{}, 1), declarations: make(map[string]*ast.SourceFile)}
	c.bases.MaxEntries = 6
	c.results.MaxEntries = 32
	return c
}

// The caller verifies policy and supplies the authorized target. Rechecking
// authority, reserving targets and spending an approval belong in admitAndRun,
// including on a cache hit. The 0.x handlers do not enter this path.
type tsPreflight func(context.Context, tsRequest, func(checkedScript) map[string]any) map[string]any

func (c *tsChecker) preflight(ctx context.Context, req tsRequest, admitAndRun func(checkedScript) map[string]any) map[string]any {
	script, failure := c.check(ctx, req)
	if failure != nil {
		return failure
	}
	if ctx.Err() != nil {
		return tsCanceled(ctx)
	}
	return admitAndRun(script)
}

func tsFailure(code, message string, diagnostics ...tsDiagnostic) map[string]any {
	if len(diagnostics) == 0 {
		diagnostics = []tsDiagnostic{{1, 1, message}}
	}
	return map[string]any{
		"ok": false, "stage": "typecheck", "executed": false, "outcome": outcomeNotSent,
		"calls": 0, "mutating_calls": 0, "error_code": code, "error": message, "diagnostics": diagnostics,
	}
}

func tsCanceled(ctx context.Context) map[string]any {
	if ctx.Err() == context.DeadlineExceeded {
		return tsFailure("script_timeout", "Type checking timed out. Nothing ran.")
	}
	return tsFailure("request_cancelled", "Type checking was cancelled. Nothing ran.")
}

func (c *tsChecker) check(parent context.Context, req tsRequest) (script checkedScript, failure map[string]any) {
	ctx, cancel := context.WithTimeout(parent, tsCheckTimeout)
	defer cancel()
	select {
	case c.gate <- struct{}{}:
		defer func() { <-c.gate }()
	case <-ctx.Done():
		return checkedScript{}, tsCanceled(ctx)
	}
	defer func() {
		if recover() != nil {
			// A compiler fault never authorizes a retry as plain JavaScript.
			clear(c.declarations)
			c.bases.Clear()
			script, failure = checkedScript{}, tsFailure("type_error", "TypeScript compilation failed. Nothing ran.")
		}
		if ctx.Err() != nil {
			script, failure = checkedScript{}, tsCanceled(ctx)
		}
	}()
	if ctx.Err() != nil {
		return checkedScript{}, tsCanceled(ctx)
	}
	if err := validateScriptCode(req.Code); err != nil {
		return checkedScript{}, tsFailure("type_error", err.Error())
	}
	var globals string
	switch req.Target {
	case "phone", "browser", "both":
		if req.Target != "browser" {
			globals += "declare const phone: DroidPod.Phone;\n"
		}
		if req.Target != "phone" {
			globals += "declare const browser: DroidPod.Browser;\n"
		}
	default:
		return checkedScript{}, tsFailure("type_error", "Expected target phone, browser or both.")
	}
	shape, data, err := tsArgs(req.Args, req.Contract)
	if err != nil {
		return checkedScript{}, tsFailure("type_error", err.Error())
	}
	key := tsKey{
		tsSignature: tsSignature{target: req.Target, apiRev: req.APIRev, argsType: sha256.Sum256([]byte(shape))},
		source:      sha256.Sum256([]byte(req.Code)),
	}
	prog := c.results.Get(key)
	if prog == nil {
		globals += "declare const args: " + shape + ";\n"
		prog, failure = c.compile(ctx, key.tsSignature, globals, req.Code)
		if failure != nil {
			return checkedScript{}, failure
		}
		if ctx.Err() != nil {
			return checkedScript{}, tsCanceled(ctx)
		}
		c.results.Set(key, prog)
	}
	return checkedScript{prog, req.Target, data}, nil
}

// Only the three virtual roots and bundled declarations exist. No OS file
// system, Node package lookup, content mapper or external compiler is used.
type tsFiles struct {
	vfs.FS
	roots map[string]string
}

func (f tsFiles) FileExists(name string) bool {
	_, ok := f.roots[name]
	return ok || f.FS.FileExists(name)
}

func (f tsFiles) ReadFile(name string) (string, bool) {
	if text, ok := f.roots[name]; ok {
		return text, true
	}
	return f.FS.ReadFile(name)
}

type tsHost struct {
	compiler.CompilerHost
	declarations map[string]*ast.SourceFile
}

func (h tsHost) GetSourceFile(opts ast.SourceFileParseOptions) *ast.SourceFile {
	name := opts.FileName
	if name == tsScriptPath || name == tsGlobalsPath {
		return h.CompilerHost.GetSourceFile(opts)
	}
	if sf := h.declarations[name]; sf != nil {
		return sf
	}
	sf := h.CompilerHost.GetSourceFile(opts)
	if sf != nil {
		h.declarations[name] = sf
	}
	return sf
}

func (c *tsChecker) host(globals, body string) tsHost {
	fs := tsFiles{iovfs.From(tsgo.Libraries, true), map[string]string{
		tsScriptPath: tsPrefix + body + tsSuffix, tsAPIPath: tsAPI, tsGlobalsPath: globals,
	}}
	return tsHost{compiler.NewCompilerHost("/", fs, "/libs", nil, nil, nil), c.declarations}
}

func (c *tsChecker) compile(ctx context.Context, sig tsSignature, globals, body string) (*goja.Program, map[string]any) {
	// Keep pristine templates only. UpdateProgram replaces the body and
	// allocates a fresh checker, even after a prior request was cancelled.
	base := c.bases.Get(sig)
	if base == nil {
		base = compiler.NewProgram(compiler.ProgramOptions{
			Host: c.host(globals, ""), SingleThreaded: core.TSTrue,
			Config: &tsoptions.ParsedCommandLine{ParsedConfig: &tsoptions.ParsedOptions{
				FileNames: []string{tsAPIPath, tsGlobalsPath, tsScriptPath},
				CompilerOptions: &core.CompilerOptions{
					Strict: core.TSTrue, NoUncheckedIndexedAccess: core.TSTrue, SkipLibCheck: core.TSTrue,
					Target: core.ScriptTargetES2015, Lib: []string{"lib.es2020.d.ts"},
					ModuleDetection: core.ModuleDetectionKindLegacy, RemoveComments: core.TSTrue,
					SingleThreaded: core.TSTrue,
				},
			}},
		})
		if ctx.Err() != nil {
			return nil, tsCanceled(ctx)
		}
		if len(base.GetProgramDiagnostics()) != 0 || len(base.GetSyntacticDiagnostics(ctx, nil)) != 0 {
			return nil, tsFailure("type_error", "TypeScript declarations are unavailable.")
		}
		base.BindSourceFiles()
		c.bases.Set(sig, base)
	}
	if ctx.Err() != nil {
		return nil, tsCanceled(ctx)
	}
	p, _, _ := base.UpdateProgram(tsScriptPath, c.host(globals, body), nil)
	sf := p.GetSourceFile(tsScriptPath)
	if ds := p.GetSyntacticDiagnostics(ctx, sf); len(ds) != 0 {
		return nil, tsErrors(sf, ds)
	}
	if d := tsForbidden(sf); d != nil {
		return nil, tsFailure("type_error", d.Message, *d)
	}
	if ctx.Err() != nil {
		return nil, tsCanceled(ctx)
	}
	ds := p.GetSemanticDiagnostics(ctx, sf)
	if ctx.Err() != nil {
		return nil, tsCanceled(ctx)
	}
	if len(ds) != 0 {
		return nil, tsErrors(sf, ds)
	}
	if len(p.GetGlobalDiagnostics(ctx)) != 0 {
		return nil, tsFailure("type_error", "TypeScript globals are unavailable.")
	}

	var js string
	result := p.Emit(ctx, compiler.EmitOptions{
		TargetSourceFiles: []*ast.SourceFile{sf},
		WriteFile: func(name, text string, _ *compiler.WriteFileData) error {
			if strings.HasSuffix(name, ".js") {
				js = text
			}
			return nil
		},
	})
	if ctx.Err() != nil {
		return nil, tsCanceled(ctx)
	}
	if result == nil || result.EmitSkipped || len(result.Diagnostics) != 0 || js == "" {
		return nil, tsFailure("type_error", "TypeScript emit failed. Nothing ran.")
	}
	prog, err := compileScript(js)
	if err != nil {
		return nil, tsFailure("type_error", "The emitted script cannot run in Goja.")
	}
	return prog, nil
}

func tsPosition(sf *ast.SourceFile, pos int, message string) tsDiagnostic {
	// The wrapper's single opening line cancels the conversion to one-based
	// lines. Clamp EOF errors in the suffix to the end of the submitted body.
	pos = max(len(tsPrefix), min(pos, len(sf.Text())-len(tsSuffix)))
	line, col := scanner.GetECMALineAndUTF16CharacterOfPosition(sf, pos)
	return tsDiagnostic{line, int(col) + 1, clipRunes(message, 512)}
}

func tsErrors(sf *ast.SourceFile, ds []*ast.Diagnostic) map[string]any {
	var out []tsDiagnostic
	for _, d := range ds[:min(len(ds), tsMaxDiagnostics)] {
		out = append(out, tsPosition(sf, d.Pos(), d.String()))
	}
	return tsFailure("type_error", out[0].Message, out...)
}

func tsForbidden(sf *ast.SourceFile) *tsDiagnostic {
	if len(sf.CommentDirectives) > 0 {
		d := tsPosition(sf, sf.CommentDirectives[0].Loc.Pos(), "TypeScript diagnostic suppression directives are disabled.")
		return &d
	}
	stmts := sf.Statements.Nodes
	// The only top-level statements must be our complete function and
	// its fixed invocation. Reject any early closing brace in the body.
	if len(stmts) != 2 || !ast.IsFunctionDeclaration(stmts[0]) || stmts[0].Body().End() != len(sf.Text())-len(tsCall) {
		return &tsDiagnostic{1, 1, "Submit only a function body."}
	}
	var bad *tsDiagnostic
	var walk ast.Visitor
	walk = func(n *ast.Node) bool {
		message := ""
		switch n.Kind {
		case ast.KindImportKeyword, ast.KindImportDeclaration, ast.KindImportEqualsDeclaration:
			message = "External modules are disabled."
		case ast.KindIdentifier, ast.KindStringLiteral, ast.KindNoSubstitutionTemplateLiteral:
			if n.Kind != ast.KindIdentifier && !ast.IsElementAccessExpression(n.Parent) {
				break
			}
			if n.Text() == "eval" || n.Text() == "Function" {
				message = "Dynamic code construction is disabled."
			}
		}
		if message != "" {
			d := tsPosition(sf, scanner.GetTokenPosOfNode(n, sf, false), message)
			bad = &d
			return true
		}
		return n.ForEachChild(walk)
	}
	walk(stmts[0].Body())
	return bad
}
