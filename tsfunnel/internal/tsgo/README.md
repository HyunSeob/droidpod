# Embedded TypeScript compiler

This copy comes from [microsoft/typescript-go at 89d5d5b](https://github.com/microsoft/typescript-go/tree/89d5d5b2849a0db0957065889ca58536fa6d2e4a).
The upstream [LICENSE](LICENSE) and [NOTICE.txt](NOTICE.txt) accompany this copy.
The entry point is [ts_checker.go](../../ts_checker.go).

## Updating the snapshot

Use the upstream checkout to list dependencies with
`go list -deps -json ./internal/compiler ./internal/vfs/iovfs`.
Keep only the internal packages' production Go files and rewrite their internal
imports to `github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo/`. Omit upstream
`go:generate` directives and run generators only in the upstream checkout. Reapply the local changes
before running `go mod tidy`, `go vet ./...`, `go test -race ./...` and
the Android cross-build from `tsfunnel`.

- Omit the external content mapper host, IPC and JSON-RPC. Keep just the three
  declarations from `contentmapper/hostimpl.go` needed in `protocol.go`.
- Use English diagnostics from the generated messages. Replace the translation
  bundles and loader with `diagnostics/english.go`.
- Starting from `internal/bundled/libs/lib.es2020.d.ts`, follow the transitive
  reference-lib directives into `libs/`. Include both decorator dependencies
  of ES5. Omit Intl, shared memory and the locale argument overloads, including
  the ES5 namespace and the locale-only ES2020 date and number declarations.
  Goja lacks these globals and interprets the first argument of a number's
  `toLocaleString` as a radix. Keep the interface types for Function and
  Promise, but omit their constructor values and eval. The synchronous
  [VM](../../script_engine.go) disables all three globals. TestTSDeclarations
  checks the bound value declarations against a fresh Goja runtime.
- Preserve the scanner's handling of suppression directives inside a wrapped
  body, including `@ts-nocheck`. Keep the ES2018 target for named regexp
  captures and lowering of `?.` and `??`. Goja handles BigInt literals
  directly, so the grammar check permits them at this target. Before Goja
  compilation, [check the emitted JS tree](../../script_compile.go) for
  repeated logical folding and constant BigInt powers and shifts. This
  catches inlined enum values and covers the plain JS entry point too.
- Keep the submitted file on the parser's bounded `ParseScript` path. Charge
  scans, speculation marks and completed nodes even when rewinding (25,000
  steps total). Poll cancellation and cap recursive type and assignment
  parsing at 256 levels. Use the ordinary parser for the declarations.
- Keep the checker's cumulative limit of 25,000 types, synthesized symbols
  and instantiations combined. Separately charge 250,000 elements across
  mapped members, union flattening, instantiation and type argument lists.
- Keep cancellation polls in expression and contextual checking, constant
  evaluation, instantiation, conditional types, type nodes and recursive
  comparisons. Scope the request context to both checking and emit. Only
  pristine base programs are shared. Discard each request's checker.
- Keep the literal expansion budget in the checker and evaluator (64 KiB per
  expansion, 4 MiB cumulative) and the printer's output check (512 KiB).
  The preflight gate runs the compiler single-threaded. Limit failures
  unwind to that request's recovery handler and never populate the cache.
  The result LRU holds at most 32 programs and 2 MiB of emitted JS source.
  This byte limit does not measure Goja's internal bytecode or heap usage.

The virtual filesystem contains only these declarations and the script roots.
No external TypeScript installation, build tag or runtime download is needed.
