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

## MCP API design

Give each tool one clear responsibility. Expose general-purpose operations that
agents can combine into workflows, including ones we did not anticipate. Keep
workflow choices with the caller.

For example, cropping changes the image a screenshot produces. Publishing that
image to a gallery is a separate operation. If every producer grows an option
for every destination, each new destination requires changes across producers.
Each combination also needs its own permission checks, error handling and tests.
With a shared representation, a new producer or destination can work with the
others without changing their APIs.

When reviewing a tool or option, ask these questions.

- Does it refine the current operation or introduce an independent effect?
- Could another tool use the same operation or consume the same result?
- Can the caller tell which permissions are needed, what succeeded and what
  is safe to retry?

For example, a future file export tool could accept a client-bound, short-lived
reference to content from several sources. A screenshot would remain a read.
Writing to shared storage would require `phone:control` and report its own
outcome. This is a design example, not an available API.

Combining operations can make sense when separate calls would lose a necessary
guarantee. Document that guarantee and how partial failures are reported.

### Tool arguments and defaults

The [MCP tools specification](https://modelcontextprotocol.io/specification/2026-07-28/server/tools)
defines discovery through `tools/list`, an object `inputSchema` for each tool and
server-side validation of tool inputs. JSON Schema 2020-12 is the default dialect.
Under [JSON Schema object rules](https://json-schema.org/understanding-json-schema/reference/object#required),
`required` controls presence. A missing optional integer is valid. An explicit
`null` has its own type and fails an integer schema. A
[`default` annotation](https://json-schema.org/understanding-json-schema/reference/annotations)
documents a value and leaves the instance unchanged.

**DroidPod review checklist**

1. Describe when to call the tool, what it changes, how to read the result and
   how to recover. Encode types, inclusive bounds, enums, required keys, modes
   and dependencies in the schema. Close option objects at every level with
   `additionalProperties: false`. Keep user data such as values inside script
   `args` open, including arrays and nulls. Keep `allOf`, `anyOf` and `oneOf`
   below the schema root for [host compatibility](https://github.com/anthropics/claude-code/issues/84056).
   DroidPod places cross-field rules under an object `if`/`then` guard so
   standard validators can still check them.
2. Apply defaults only to missing keys. Check presence before reading the value.
   Validate zero, false and empty strings as supplied. Document conditional
   defaults such as the screenshot grid in the property description. Use
   `default` only when filling the missing key is valid in every mode. Test
   clients that fill all published defaults. Allow null only with a
   documented meaning, a matching type such as `["integer","null"]` and handler
   tests. No current tool option accepts null.
3. Check `mcp_tools.go`, `mcp_conditions.go` and `mcp_validate.go` together.
   Enforce the same rules before a phone RPC, screen lease or approval request.
   Validate each script step before dispatch. Keep Android checks and defaults
   aligned. JSON Schema counts code points for `maxLength`. Document and check
   stricter UTF-8 byte limits for scripts and UTF-16 limits for regexes in
   code. Check live bounds and Android regex syntax on the device. Name the
   failed option and explain how to fix it. Preserve the outcome of earlier
   steps.
4. Start with a valid call in each mode. Test omission, null, wrong types,
   both bounds and their neighbors, empty strings, false, conflicts and extra
   keys, including nested objects. Check the JS shorthands and intentional
   defaults (`read` uses JSON and `wait` skips the tree). Verify refusal before
   effects. Refresh the [recording and examples](../contract/README.md), review
   the diff with an independent schema validator and update the tool and script
   guides. Keep migration examples in documentation and resources that callers
   request. Give a rejected call a correction specific to the failed option.
   Keep upgrade instructions out of initialization, discovery, the installed
   skill and successful responses.

### Request timeouts and tool deadlines

[MCP cancellation and timeouts](https://modelcontextprotocol.io/specification/2026-07-28/basic/utilities/cancellation#timeouts)
recommend that senders time out each request, cancel on expiry and stop waiting.
Middleware should allow per-request configuration and retain an overall limit
even if progress extends the wait. MCP specifies no universal `timeout_ms`
tool argument, default or meaning for zero.

DroidPod exposes a duration when callers need to control the operation.
Document the unit, scope, bounds, omission behavior and expiry result.
A zero wait checks once. A missed condition returns `matched:false` through
MCP and throws `wait_timeout` in JS. Both script run tools accept a positive
whole number of milliseconds up to 9223372036854 (the largest whole milliseconds
in a Go duration). Omission sets no script deadline. Expiry stops the run with
`script_timeout`. The owner can still stop it with `script_interrupted`.
Propagate cancellation and test it with and without a deadline. Keep individual
Android RPC budgets (normally 15 seconds, 45 for `read_list`) and the client's
request timeout independent. A cancelled request may have sent an input.
Inspect the screen or `phone_status.last_actions` before retrying.

**Release review for stricter inputs.** New capability? No. Could existing
calls break? Yes, including null placeholders, clamped values and unused
action keys. Different defaults when omitted? No. This is **Minor** under
[Versions and releases](#versions-and-releases). See the
[caller migration examples](tools.md#arguments-and-migration).

## Android tests

From the repository root, run `./android-app/test.sh` for JVM and local link tests.
Run `./android-app/test-robolectric.sh` for the activity and service tests. The second
command also requires Maven and the Android build prerequisites below.

### Checking AMOLED black screen on a phone

Test on Android 13 and a newer release. Use a harmless app that counts taps and shows
the result of a swipe. Record the panel with a second camera to catch brief flashes.

1. Start the curtain under **Settings → Display**. Check the standby label, the agent
   name during control and the new position after 30 seconds. Repeat with the normal
   control indicator off. A local single tap should leave the counter unchanged.
2. Send a coordinate tap, double tap, swipe, hold-and-drag and pinch. Check the target
   app after each. Rotate during a gesture and verify that a local tap near each edge
   stays on the curtain. Double-tap locally to exit, then verify access still works.
3. Repeat captures with the curtain up. Check for no flash even on failure. Expect
   `unsupported` on Android 13. On Android 14+, verify the full-screen app image and
   coordinate mapping, then open a keyboard or dialog and verify capture is refused.
4. In separate sessions, press Volume Down twice, lock the phone, let it sleep, open
   a protected app and stop the service. Check that the curtain stays off on return.
   The shortcut must leave access paused until the owner resumes it. Check that the
   previous hardware shortcut setting still applies after exit.

## Build from source

Requirements: Go (the version in [`tsfunnel/go.mod`](../tsfunnel/go.mod); older toolchains download it
automatically), JDK 17, and the Android SDK with `platforms;android-36` and `build-tools;36.0.0` (any
installed version from 34 up is picked automatically). No Gradle.

```bash
# 1. Test, then cross-compile the embedded server for arm64-v8a with CGO off.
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

**64-bit x86 (`x86_64`) devices and emulators.** For an Android `x86_64` system image, use
Go's `android/amd64` target and the NDK compiler for API 28. On Linux with `ANDROID_NDK_HOME` set:

```bash
cd tsfunnel
CGO_ENABLED=1 GOOS=android GOARCH=amd64 \
  CC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/x86_64-linux-android28-clang" \
  go build -trimpath -ldflags="-s -w" -o libtsfunnel.so .

cd ../android-app
TARGET_ABI=x86_64 ./build.sh
```

**Signing.** Without further configuration the APK is signed with a debug key that `build.sh` creates in
`android-app/debug.keystore`. Android only installs an update over an app signed with the same key, so keep
that file. To sign with your own key:

```bash
KEYSTORE_PATH=/path/to/release.keystore KEYSTORE_PASS=... KEY_ALIAS=... KEY_PASS=... ./build.sh
```

## Sensitive App Guard

The phone owner decides which apps to protect. We do not accept requests or pull requests to add
individual apps, package prefixes or regional catalogs. Apps launch, change packages and disappear.
Tracking those changes worldwide is outside the scope of DroidPod.

Contributions to the picker, rule matching and enforcement are welcome. Test with explicit rules.
The historical list in `DroidPodApplication` exists solely to preserve protection during upgrades.
Keep that snapshot frozen. Fresh installs must start with an empty list.

## Versions and releases

DroidPod uses `MAJOR.MINOR.PATCH`. While the major version is 0, the minor number tells people to look before
they update, and the patch number tells them they need not.

**Patch or minor.** Whoever opens a pull request that changes the app decides, by ticking a box in its
description. Ask three questions. One yes makes it minor:

1. **New?** Can people do something they could not do before: a tool, an option, a setting, a screen, a script
   function?
2. **Breaking?** Could an agent, a saved script or a webhook receiver that works today stop working: a name or a
   meaning changes, something is removed, something accepted is now refused? This covers tool names and arguments,
   result fields, error codes, the script API, the OAuth endpoints and the webhook payload.
3. **Different by default?** Does a default, a permission, or what DroidPod protects or allows change?

| Change | Choice | Why |
| --- | --- | --- |
| Certificates could not be issued over mobile data (#27) | Patch | It now does what the docs say |
| Custom editors are accepted in `ime_fallback` (#41) | Patch | A case that should have worked |
| Spanish translation (#28) | Patch | More of what is there |
| A result gets one more field, or an error gets its own code | Patch | Nobody has to change anything |
| The owner can choose the protected apps (#40) | Minor | New (1) |
| A tool gets an option (#34) | Minor | New (1) |
| `id` becomes `node_id`, unknown arguments are refused (#37) | Minor | Breaking (2) |
| `wake` opens a lock screen that needs no PIN (#45) | Minor | Different by default (3) |

When a pull request does both, or you are not sure, it is minor: a number that is too high does no harm. Docs,
tests and CI alone need no choice. `1.0.0` is never picked automatically. It comes when the names in question 2
are stable enough to promise, and after testing on more than a few devices.

The `release-choice` check ([`release-choice.yml`](../.github/workflows/release-choice.yml)) fails until one box
is ticked, and `main` takes no commit without it. It also fails a patch that changes the recorded tools, MCP
resources or capabilities, Android permissions or SDK levels
([`scripts/release-bump.py`](../scripts/release-bump.py)). It cannot tell whether the answer is right otherwise,
so review the choice like the code.

**Releasing.** Once a day, at 00:23 UTC (09:23 in Korea), [`release.yml`](../.github/workflows/release.yml)
releases what was merged since the last release, and does nothing when the app has not changed. It is a patch
release when every pull request in it is a patch, and a minor release otherwise. To see what comes next, or to
release now:

```bash
git fetch origin --tags && python3 scripts/release-bump.py next --head origin/main
gh workflow run release.yml                 # the same decision, right away
gh workflow run release.yml -f bump=minor   # or patch, or major: your decision
```

The workflow sets the version in every file that holds it ([`scripts/bump-version.py`](../scripts/bump-version.py)),
raises `versionCode`, tests, builds, and publishes to GitHub Releases and the MCP Registry. Do not change versions
in a pull request. If a run fails halfway, the next one finishes that version first. The notes list the titles of
merged pull requests, so write titles that a user can understand. Phones look for a new release once a day and
offer it to the owner and to paired agents, so a release starts spreading at once.

Fixes go into the next release only; older versions get no updates of their own.

**What installed apps rely on.** `Updater` and `UpdateRules` in the app read releases without asking an API, so
these must stay as they are, or phones already out there stop finding updates:

- The newest full release is at `releases/latest` and its tag is `vX.Y.Z`.
- It holds `droidpod-<tag>.apk`, `droidpod-<tag>-armeabi-v7a.apk` and `droidpod-<tag>-x86_64.apk`.
  `SHA256SUMS.txt` lists all three. The updater picks the first supported ABI in Android's preferred order
  and requires the checksum for that exact filename.
- `versionName` is the tag without `v`, and `versionCode` is higher than in every earlier release.
- It is signed with the same key, whose certificate is `UpdateRules.RELEASE_CERT`. Android installs an update
  only over the same signature, so without that key no installed copy can be updated: keep a backup of it.

A copy signed with any other key, such as your own build, shows that it cannot update itself.

**CI and signing.** [`ci.yml`](../.github/workflows/ci.yml) vets, tests and builds `arm64-v8a`,
`armeabi-v7a` and `x86_64` APKs on every push and pull request to `main`. [`release.yml`](../.github/workflows/release.yml)
publishes all three APKs with `SHA256SUMS.txt`. With the repository secrets `ANDROID_KEYSTORE_B64` (the keystore,
base64), `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD` it ships
the three files above signed with that key. Without them it adds `-debug` before `.apk` on each file
(for example, `droidpod-<tag>-x86_64-debug.apk`) and signs with a throwaway key. Those builds cannot
update in place from official releases.
