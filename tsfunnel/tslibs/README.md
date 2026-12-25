# TypeScript declarations for Goja

These 36 files come from [microsoft/typescript-go at 89d5d5b](https://github.com/microsoft/typescript-go/tree/89d5d5b2849a0db0957065889ca58536fa6d2e4a/internal/bundled/libs)
under the [Apache License 2.0](LICENSE). See the upstream [NOTICE](NOTICE.txt).

DroidPod starts with the ES2020 reference graph, including both ES5 decorator
dependencies. It removes Intl, shared memory, locale overloads and the
locale-only ES2020 date and number declarations. Goja interprets the first
argument of a number's toLocaleString as a radix. The synchronous VM disables
eval and the Function and Promise constructors, so only their applicable
interface types remain.

Keep this set separate from the standard libraries in
[libtsgo](https://github.com/HyunSeob/libtsgo). After updating it, run
`go test -run 'TestTS(Declarations|Rejections|Goja)' .` from `tsfunnel`.
