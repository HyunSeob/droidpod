[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Developing DroidPod

## Architecture

```
MCP client (Claude / ChatGPT / Meta Muse / ...)
  │  HTTPS · Streamable HTTP MCP · OAuth 2.0 (PKCE S256 or Device Flow, dynamic client registration)
  ▼
Tailscale Funnel edge (:443)          relays the encrypted TCP stream; TLS ends on the phone
  │  WireGuard / DERP                 (Tailnet Only mode skips the edge: tailnet devices connect directly)
  ▼
Android phone ── one APK (me.hyunseob.droidpod)
  ├─ libtsfunnel.so          Go: tsnet + Funnel + ACME, OAuth server, MCP server, webhook sender
  │     ├─ 127.0.0.1:18787   → RPC to the app
  │     └─ 127.0.0.1:18788   ← control from the app: clients, revoke, pause, webhook deliveries
  │        (both sealed with a per-launch secret that never travels: other apps on the phone
  │         can neither call them nor pose as either end)
  └─ BridgeService           foreground service, supervises libtsfunnel.so
        ├─ PhoneAccessibilityService   screen tree, click / type / scroll / wait, screenshot
        └─ NotificationBridgeService   live notifications, inline (RemoteInput) replies, webhook push
```

## Android tests

From the repository root, run `./android-app/test.sh` for JVM and local link tests.
Run `./android-app/test-robolectric.sh` for the activity and service tests. The second
command also requires Maven and the Android build prerequisites below.

## Build from source

Requirements: Go (the version in [`tsfunnel/go.mod`](../tsfunnel/go.mod); older toolchains download it
automatically), JDK 17, and the Android SDK with `platforms;android-36` and `build-tools;36.0.0` (any
installed version from 34 up is picked automatically). No Gradle.

```bash
# 1. Test, then cross-compile the embedded server. CGO must stay off.
cd tsfunnel
go vet ./... && go test -race ./...
CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -ldflags="-s -w" -o libtsfunnel.so .

# 2. Build and sign the APK → android-app/build/droidpod.apk
cd ../android-app
./build.sh

# 3. Install (keeps the Tailscale login and all settings on updates)
adb install -r build/droidpod.apk
```

`build.sh` finds the SDK through `ANDROID_HOME` / `ANDROID_SDK_ROOT` (falling back to
`~/Library/Android/sdk` on macOS and `~/Android/Sdk` on Linux) and the JDK through `JAVA_HOME` (falling
back to Homebrew's `openjdk@17` on macOS and the `javac` on your `PATH` elsewhere).

**32-bit ARM (`armeabi-v7a`) devices.** For spare phones running a 32-bit Android build, cross-compile
`tsfunnel` with an Android NDK clang (`android/arm` requires CGO external linking) and pass
`TARGET_ABI=armeabi-v7a` to `build.sh` (which checks that `libtsfunnel.so` matches `TARGET_ABI`):

```bash
cd tsfunnel
CGO_ENABLED=1 GOOS=android GOARCH=arm GOARM=7 \
  CC=<ndk>/toolchains/llvm/prebuilt/<host>/bin/armv7a-linux-androideabi28-clang \
  go build -ldflags="-s -w" -o libtsfunnel.so .

cd ../android-app
TARGET_ABI=armeabi-v7a ./build.sh
```

**Signing.** Without further configuration the APK is signed with a debug key that `build.sh` creates in
`android-app/debug.keystore`. Android only installs an update over an app signed with the same key, so keep
that file. To sign with your own key:

```bash
KEYSTORE_PATH=/path/to/release.keystore KEYSTORE_PASS=... KEY_ALIAS=... KEY_PASS=... ./build.sh
```

## Versions and releases

DroidPod uses `MAJOR.MINOR.PATCH`. While the major version is 0:

| Bump | When |
| --- | --- |
| Minor (`0.7.x` → `0.8.0`) | A new tool, tool option or app feature; a change that can break a client or a saved script; a change to permissions, defaults or what the security model allows |
| Patch (`0.8.0` → `0.8.1`) | Bug fixes, speed, translations and additions to the built-in protected app list, with nothing above |

When a release holds both kinds, it is a minor release. A change can break a client or a saved script when it
renames, removes or changes the meaning of anything they read or send: tool names and arguments, result
fields, error codes, the script API, the OAuth endpoints or the webhook payload. `1.0.0` comes when those are
stable enough to promise, and after testing on more than a few devices.

**Releasing.** Merging to `main` releases nothing. Collect changes, then release when there is something worth
asking people to install; release an urgent fix right away. Phones look for a new release once a day and offer it
to the owner and to paired agents, so a release starts spreading at once.

1. See what changed since the last release. `contract/` records what tools accept; result fields show up in the
   golden files.

   ```bash
   git fetch origin --tags
   last=$(git describe --tags --abbrev=0 origin/main)
   git log --first-parent --oneline "$last..origin/main"
   git diff "$last..origin/main" -- contract android-app/test-robolectric/golden
   ```

2. Pick the bump from the table and run the workflow, here or from the Actions tab:

   ```bash
   gh workflow run release.yml -f bump=minor
   ```

[`release.yml`](../.github/workflows/release.yml) sets the version in every file that holds it
([`scripts/bump-version.py`](../scripts/bump-version.py)), raises `versionCode`, tests, builds, and publishes
to GitHub Releases and the MCP Registry. Do not change versions in a pull request. If a run fails halfway, run
it again: a version that is not fully published is published as it is, without another bump. The notes list
merged pull requests and any commit made without one, so write titles that a user can understand.

Fixes go into the next release only; older versions get no updates of their own.

**What installed apps rely on.** `Updater` and `UpdateRules` in the app read releases without asking an API, so
these must stay as they are, or phones already out there stop finding updates:

- The newest full release is at `releases/latest` and its tag is `vX.Y.Z`.
- It holds `droidpod-<tag>.apk`, `droidpod-<tag>-armeabi-v7a.apk` and `SHA256SUMS.txt`, which lists both.
- `versionName` is the tag without `v`, and `versionCode` is higher than in every earlier release.
- It is signed with the same key, whose certificate is `UpdateRules.RELEASE_CERT`. Android installs an update
  only over the same signature, so without that key no installed copy can be updated: keep a backup of it.

A copy signed with any other key, such as your own build, shows that it cannot update itself.

**CI and signing.** [`ci.yml`](../.github/workflows/ci.yml) vets, tests and builds both `arm64-v8a` and
`armeabi-v7a` APKs on every push and pull request to `main`. [`release.yml`](../.github/workflows/release.yml)
publishes both APKs with `SHA256SUMS.txt`. With the repository secrets `ANDROID_KEYSTORE_B64` (the keystore,
base64), `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD` it ships
`droidpod-<tag>.apk` (`arm64-v8a`) and `droidpod-<tag>-armeabi-v7a.apk` (`armeabi-v7a`) signed with that key;
without them it ships `droidpod-<tag>-debug.apk` and `droidpod-<tag>-armeabi-v7a-debug.apk`, signed with a
throwaway key that cannot be updated in place.
