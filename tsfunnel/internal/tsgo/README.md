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
  of ES5. Omit the ambient eval and Function constructor values from ES5.
  The [VM](../../script_engine.go) also removes access at run time.
- Preserve the scanner's handling of suppression directives inside a wrapped
  body, including `@ts-nocheck`, and the checker's cancellation polls in
  instantiation, conditional types, type nodes and recursive comparisons.
  Canceled checker instances are discarded.

The virtual filesystem contains only these declarations and the script roots.
No external TypeScript installation, build tag or runtime download is needed.
