# Packaging, signing, and the server contract

What has to happen to turn this repo into a shippable, self-updating install — and where
the pending server contract (spec §13 "Still open" q1) plugs into the code when it lands.

**Status (2026-09-08): linux-x64 is implemented and verified end to end.** `:packaging` builds
the §9 layout, `:updater` compiles to a GraalVM native binary, and the demo mock server serves
releases — an install staged at 1.0.0 was observed updating itself to 1.0.1 and launching, over
real HTTP, against `http://192.168.122.183:10001`. Windows/macOS packaging and all code signing
remain a worklist (§5). See "Building a release" below for the two commands.

## 1. Target install layout (§9)

```
<install_dir>/
  recita[.exe]          the :updater entry point (native image or launcher script, §4 below)
  updater.properties   version-check endpoint (see §6)
  runtime/             jlink'd JRE used to run the app (and the updater, in option A)
  app/
    app.jar            the :app uber-jar
    version.json       {"version":1,"appVersion":"x.y.z"} — written at package time
  data/                created at first run; NEVER shipped, NEVER touched by the updater
```

## 1b. Building a release (implemented)

Step-by-step manual for publishing a new version: [`releasing.md`](releasing.md).

> **Since 2026-12-05** only GitHub releases tagged `v<x.y.z>` on `master` and built by CI are published to
> share_web (`tools/release/release.sh <x.y.z> --from-github`). The Gradle tasks below only build;
> `:packaging:publishWindowsRelease` fails with guidance, and `tools/release/publish.sh` refuses share_web
> (it works against another mock server via `SSH_HOST`/`SSH_PORT`).

```bash
./gradlew -PappVersion=1.0.1 :packaging:releaseLinuxX64   # -> packaging/build/release/1.0.1/
SSH_HOST=root@<mock-host> SSH_PORT=<port> tools/release/publish.sh 1.0.1   # -> a mock server (not share_web), no restart needed
```

On a **Windows** host the same release is built with the Windows task (jlink and native-image only
produce output for the host they run on, so each task fails fast on the wrong OS):

```bash
./gradlew -PappVersion=1.0.1 -PserverBaseUrl=https://server.example :packaging:releaseWindowsX64
```

It needs the MSVC toolchain for `recita.exe` (Visual Studio 2022 Build Tools with the "Desktop
development with C++" workload; check with `vswhere -requires
Microsoft.VisualStudio.Component.VC.Tools.x86.x64`). The artifacts are the same, named
`*-windows-x86_64.zip`, with `install-recita-windows-x64.zip` (the §9 layout at the archive root, `.exe`
updater, no unix modes) in place of the tar.gz. `recita.exe` is a GUI-subsystem binary.

`appVersion` (in `gradle.properties`, overridable with `-P`) is the single version source: it
feeds every module's Gradle `version`, the generated `app/version.json`, the resource
`BuildInfo.appVersion` reads for the window title, and jpackage's `packageVersion`. It is
validated as strict `x.y.z` in the root build script, because a value `AppVersion.parse` rejects
would read as "no local version installed" and make every remote version look newer forever.

A release is a set of independently downloadable **components** plus a manifest, all with
`.sha256` sidecars in `sha256sum -c` format:

| Artifact | What it is |
|---|---|
| `app-<platform>.zip` | `app.jar` + `version.json` |
| `runtime-linux-x86_64.zip` | The jlink JRE |
| `ffmpeg-linux-x86_64.zip` | The ffmpeg binary and its shared libraries |
| `manifest-linux-x86_64.json` | Which components this release has and where each installs. No URLs or checksums — the server owns both. |
| `install-recita-linux-x64.tar.gz` | The whole §9 layout for a first-time install, including a seeded `installed.json`. No JDK needed on the target. |

**Every component zip's entries sit at the archive root**, because the updater unzips a component
straight into its target directory — an enclosing folder would produce `runtime/runtime/bin/java`.
Each packaging task asserts this; it is silent and destructive otherwise.

`appVersion` and `releaseVersion` are separate for one concrete reason: a release that only
rebuilds the runtime keeps `app-<platform>.zip` byte-identical, and identical bytes are exactly what lets the
updater skip re-downloading 77 MB. `releaseVersion` follows `appVersion` unless passed with
`-PreleaseVersion`, so an app change only needs `-PappVersion`. Pass `-PreleaseVersion` (newer
than the live release, `appVersion` unchanged) for a runtime- or natives-only release. Never pin it
in `gradle.properties`: that silently overrides every `-PappVersion` (it once published app 1.0.1
as release 1.0.0). `release.sh` refuses a build whose app version is newer than its release.

Notes worth knowing before changing any of this:

- **`jdeps` cannot analyse the Compose uber jar** (`Module org.slf4j not found, required by
  ch.qos.logback.classic` — flattened `module-info` entries), even with `--ignore-missing-deps`.
  `jlinkRuntime` therefore unions whatever jdeps manages with an explicit module list and
  tolerates jdeps failing outright. `jdk.crypto.ec` is in that list because it is
  ServiceLoader-provided and structurally invisible to bytecode analysis.
- **Archive tasks normalise unix permissions.** Both `stageInstallDir` and `packageInstallBundle`
  map each file's mode from its source, or the shipped `recita` launcher and `runtime/bin/java` arrive
  non-executable. `stageInstallDir` asserts the three that matter.
- **Gradle's JDK auto-provisioning does not preserve symlinks**, so GraalVM's
  `bin/native-image` extracts as a zero-byte file while the real 25 MB launcher sits in
  `lib/svm/bin/`. `:updater:repairGraalvmLaunchers` restores the links and runs before
  `nativeCompile`.
- **`data/` is deliberately not shipped.** `DefaultAppDirectories` creates `config/`, `sessions/`
  and `logs/` under `<user.dir>/data` on first run, and §9 pt 5 forbids the updater from touching
  it. Shipping the directory is the one way to accidentally ship state with a release.

## 1c. macOS arm64: Recita.app (implemented, CI only so far)

Design: spec §9 / decision 68 and [`updater.md`](updater.md) "macOS bundle mode". Built by the
`macos` job of `.github/workflows/release.yml` (runner `macos-15`, Apple Silicon), or on any arm64
Mac with Xcode command-line tools:

```bash
./gradlew -PappVersion=1.0.3 -PserverBaseUrl=https://malenia.feld.cvut.cz/koubic :packaging:releaseMacosArm64
```

Output in `packaging/build/release/<version>/` (each with a `.sha256` sidecar):

| Artifact | What it is |
|---|---|
| `app-macosx-arm64.zip` | `app.jar` + `version.json`, component `app` (checksum identity), as on Windows |
| `Recita-macosx-arm64.app.zip` | The signed `Recita.app` (ditto zip, `Recita.app/` at the top), component `bundle`, target `@bundle`, **version identity** |
| `install-recita-macosx-arm64.dmg` | First install: `Recita.app` + an `Applications` link |
| `manifest-macosx-arm64.json` | Components `app` and `bundle` (the latter with `"version": "<bundleVersion>"`). No runtime/ffmpeg components: both live inside the bundle |

Bundle layout (asserted by `stageMacApp`, matching `MacBundle`/`MacExecLauncher`):

```
Recita.app/Contents/
  Info.plist           packaging/macos/Info.plist: cz.cvut.recita, CFBundleExecutable recita,
                       LSMinimumSystemVersion 12.0, mic/camera usage strings,
                       CFBundleShortVersionString = CFBundleVersion = the release it was built in,
                       RecitaBundleVersion = bundleVersion
  MacOS/recita         the native updater
  runtime/             jlinkRuntime
  native/ffmpeg/macosx-arm64/ffmpeg + dylibs
  Resources/sami.icns, updater.properties, seed/{app/app.jar, app/version.json, installed.json}
```

The task chain: `computeBundleVersion` → `stageMacApp` → `checkMacBundleVersion` → `signMacApp` →
`selfTestMacApp` → `notarizeMacApp` (opt-in) → `packageMacBundleZip` + `packageMacDmg` →
`releaseChecksums` → `releaseMacosArm64`. Things worth knowing:

- **`bundleVersion`** (`build/generated/mac/bundle-version.txt`) is a 16-hex-digit SHA-256 prefix
  over what can change the bundle's bytes: the jlink runtime's `release` file (JDK build and the
  final module list), the GraalVM toolchain version, the GraalVM/Kotlin/kotlinx-serialization/ffmpeg
  versions from `libs.versions.toml`, the updater endpoint, the signing identity and notarization
  switch, and the files in `updater/src/main`,
  `shared/src/main`, `updater/build.gradle.kts`, `packaging/macos/` and `app/icons/sami.icns`. It
  does **not** depend on `appVersion`/`releaseVersion`, so an app-only release leaves the bundle
  alone: clients don't re-download about 100 MB, and an unsigned build doesn't ask again for
  microphone/camera permission. Expect a bundle update when Temurin 25 gets a patch release (the
  JDK build is an input on purpose: it carries security fixes). `bundle-version-inputs.txt` next
  to it lists every hashed line, so two builds can be diffed. If something the hash can't see
  changes (the jlink flags), bump `bundleVersionSalt` in `packaging/build.gradle.kts`.
- **`checkMacBundleVersion`** fails the build unless `Info.plist`, the seed `installed.json` and
  the manifest all carry the same `bundleVersion`. The updater rejects a bundle whose seed
  disagrees with the manifest and blacklists that release, so this mismatch must never ship.
- **Seed `installed.json`**: `release`, an `app` entry (checksum of `app-macosx-arm64.zip`) and
  `{"target":"@bundle","version":"<bundleVersion>"}`. No `installedAt`: the seeder stamps it.
- **Signing** is inside-out: every Mach-O under `Contents/runtime` and `Contents/native` (detected
  by magic bytes, deepest first), then `runtime/bin/java`, then `MacOS/recita`, then the bundle,
  and finally `codesign --verify --deep --strict`. The default identity `-` is ad-hoc. It still
  signs the whole bundle, because the updater accepts a new bundle only if that verification
  passes. With `-PmacSignIdentity=…`, every signature gets `--options runtime --timestamp`, and
  the executables (`java` and the other JDK executables, `ffmpeg`, `recita`) and the bundle get
  `packaging/macos/recita.entitlements`.
- **`selfTestMacApp`** runs `Contents/MacOS/recita --self-test`, the check the installed updater
  runs on every new bundle. `packageMacBundleZip` then repeats the client's steps on its own zip
  (`ditto -x -k`, `codesign --verify --deep --strict`, self-test of the extracted copy).
- **Notarization** (`-PmacNotarize=true`, needs a real identity) submits a zip of the app with
  `xcrun notarytool submit --wait` and staples the app *before* the bundle zip and DMG are built,
  so both carry the ticket. Then it notarizes and staples the DMG. Credentials come from the
  environment (`NOTARY_KEY_PATH`, `NOTARY_KEY_ID`, `NOTARY_ISSUER`) and are never logged.
  A rejection prints `notarytool log`.

### CI signing secrets (repository → Settings → Secrets and variables → Actions)

Without them the `macos` job builds the ad-hoc-signed pilot ("Open Anyway" on first launch).
Signing is enabled only when all three signing secrets exist, and notarization only when all
three notary secrets exist.

| Secret | Content | How to create it |
|---|---|---|
| `MACOS_CERT_P12` | base64 of a `.p12` holding the **Developer ID Application** certificate and its private key | Apple Developer account → Certificates → "+" → Developer ID Application (from a CSR made in Keychain Access). Install it, export certificate + key from Keychain Access as `.p12` with a password, then `base64 -i cert.p12 \| pbcopy` |
| `MACOS_CERT_PASSWORD` | the `.p12` export password | chosen at export |
| `MACOS_SIGN_IDENTITY` | the identity name, for example `Developer ID Application: Czech Technical University (TEAMID)` | `security find-identity -v -p codesigning` on the Mac that holds it |
| `NOTARY_KEY_P8` | the content of the App Store Connect API key file `AuthKey_<id>.p8` (the whole PEM text) | App Store Connect → Users and Access → Integrations → App Store Connect API → generate a key with the "Developer" role. The file downloads once only |
| `NOTARY_KEY_ID` | that key's Key ID | shown next to the key |
| `NOTARY_ISSUER` | the Issuer ID (a UUID) | shown at the top of the keys page |

The job imports the certificate into a temporary keychain under `$RUNNER_TEMP` and deletes it
(and the key file) in an `if: always()` step. The signing identity and the notarization switch
are `bundleVersion` inputs, so the first signed build moves installed pilot clients to the signed
bundle automatically. Their updater accepts it (an ad-hoc bundle has no TeamIdentifier to
compare), and users get one more permission prompt. After that the TeamIdentifier is pinned: a
bundle signed by a different team is rejected.

## 2. Building the app

- **Uber-jar:** the Compose plugin already provides it — `./gradlew :app:packageUberJarForCurrentOS`
  (output under `app/build/compose/jars/`). Rename/copy to `app/app.jar` in the layout.
  The alternative `:app:packageMsi` / `:app:packageDmg` / `createDistributable` tasks exist
  (`app/build.gradle.kts` `nativeDistributions` block) but produce jpackage bundles with an
  *embedded* runtime — that conflicts with §9's shared `runtime/` + updater-replaceable
  `app/` split. Use the uber-jar path unless the §9 layout is renegotiated.
- **`version.json` + window title:** currently the window title hardcodes `AppVersion(1, 0, 0)`
  (`Main.kt`) and nothing generates `app/version.json`. Packaging must: set the Gradle
  project version as the single version source, generate `version.json` from it (a small
  Gradle task), and feed the same value to the app (simplest: a generated resource read at
  startup; replace the hardcoded constructor). Keep the `AppVersionFile` model (`:shared`)
  as the schema.

## 3. jlink runtime

Build per target OS, on that OS (jlink runtimes are platform-specific):

```bash
jdeps --print-module-deps --ignore-missing-deps app/app.jar   # compute the module list
jlink --add-modules <list>,jdk.unsupported --output runtime --strip-debug --no-header-files --no-man-pages
```

Notes: Skiko (Compose's renderer) needs `jdk.unsupported`; audio needs `java.desktop`
(pulls javax.sound); the updater additionally needs `java.net.http` if it runs on this
runtime. Verify by launching the packaged app from a clean VM — a missing module fails
fast at startup.

## 4. The updater executable

Two options, in order of pragmatism:

- **Option A — jar on the shared runtime (recommended first ship):** build `:updater` as a
  jar, ship `updater.bat`/`updater.sh` (or a tiny launcher) running
  `runtime/bin/java -jar updater.jar`. Zero native-image work; the §9 "native executable"
  wording is satisfied later.
- **Option B — GraalVM native-image (§9's stated goal):** `:updater` was deliberately kept
  dependency-light for this (`java.net.http`, kotlinx-serialization with compile-time
  serializers, no Ktor/logback). Use the `org.graalvm.buildtools.native` Gradle plugin on a
  GraalVM JDK; run the agent once (`-agentlib:native-image-agent`) against the test flow to
  collect any reflection/resource config kotlinx-serialization still wants, commit the
  generated config under `updater/src/main/resources/META-INF/native-image/`. Build per OS.

## 5. Code signing / notarization

- **Windows:** sign `recita.exe` (or the launcher), `app.jar` is not signed but the
  installer is — build an MSI/installer around the §1 layout and sign it with
  `signtool sign /fd SHA256 ...` using an EV or Azure Trusted Signing certificate.
  Unsigned installers trip SmartScreen on clinic machines.
- **macOS: implemented, see §1c.** The notes below predate it.
  `codesign --deep --options runtime` everything executable (updater, `runtime/bin/*`)
  with a Developer ID Application certificate; **the app records audio, so the bundle's
  `Info.plist` needs `NSMicrophoneUsageDescription`** and, with hardened runtime, the
  `com.apple.security.device.audio-input` entitlement — without these macOS silently
  delivers no samples (which our silence heuristic §8.5 will surface as a mic warning, a
  confusing failure mode). Then `xcrun notarytool submit` + `xcrun stapler staple`.
  Distribution as a `.dmg` or `.pkg` wrapping the §1 layout.
- Re-sign on every release; the updater replaces `app/` contents, so on macOS prefer
  updating the whole signed bundle (or keep `app.jar` outside the sealed bundle — decide
  during the first macOS release; flag: notarization + self-update interact badly if the
  jar lives inside the signed `.app`).

## 6. Where the server contract lands (§13 open q1)

Every pending server decision has exactly one code seam. When the contract is agreed,
implement top to bottom and delete this table's "placeholder" column from reality:

| Contract item | Seam (the only place to touch) | Placeholder today |
|---|---|---|
| Config fetch URL | `AppContainer(configApi = KtorConfigApi(baseUrl=…, configPath=…))` — composition-root arg | `WEB_SERVER_BASE_URL` + `/site-config/{token}?installationId=…&appVersion=…` (decisions 45, 62) |
| Upload URL + multipart shape | `KtorUploadApi(baseUrl=…, uploadPath=…)`; form-field names + response mapping inside `KtorUploadApi.uploadSession` | `/upload`, text parts `installationId`/`sessionId`/`zipSha256`/`siteToken`/`appVersion`, then `zip` (decision 62) |
| Device check-in | `KtorDeviceCheckinApi(baseUrl=…, checkinPath=…)` | `/device-checkin`, JSON body (decision 62) |
| Credentials in path/body vs `Authorization` header | the `configPath` closure + the form fields / JSON body in `KtorUploadApi`/`KtorDeviceCheckinApi`. §11 still applies: the token and the ID never reach logs either way | token in URL path and body; ID in query, form field and body |
| Updater version endpoint | `updater.properties` beside the install dir or `--endpoint=` CLI arg (`UpdaterConfig.kt`); server must serve `VersionCheckResponse` JSON (`:shared`) | none configured ⇒ updater launches app without checking |
| Config authenticity / signing | `JsonConfigurationRepository.applyFetched` — the single ingestion point; verify a signature before the cache write | none |
| Internal CA / cert pinning | build a configured engine and inject it: `KtorConfigApi(engine = CIO.create { https { … } })` — no class changes needed | JVM default trust store |
| Response envelope changes (e.g. wrapped config JSON) | unwrap in `KtorConfigApi` before returning `ConfigFetchResult.Success(json)` — downstream stays byte-oriented | body = raw config |

The other open §13 questions (data retention/GDPR erasure procedure, `patientCode`
pseudonymity) are *policy* questions; if retention tooling is ever mandated, it lands as a
new use case in `domain/session/` plus a session-browser action — nothing existing needs
to change shape.

## 7. Release checklist

1. Bump the project version (single source, §2 above); update `docs/Project_Specification.md`
   §13 if any decision changed.
2. `./gradlew :app:test :updater:test :shared:test` — all green.
3. Per OS: build uber-jar → jlink runtime → updater → assemble §1 layout → sign/notarize.
4. Smoke-test on a clean machine: fresh install, config fetch, record a session, process,
   upload against staging, then publish an update package and watch the updater apply it
   (including one deliberately corrupted checksum to see it refuse).
5. Upload the package; update the server's `/api/version/latest` entry (`version`,
   `downloadUrl`, `checksum` = SHA-256 of the package).

## 8. The ffmpeg native payload (camera capture)

VIDEO tasks capture through a bundled `ffmpeg` subprocess (spec §13 decision 23). Its binaries
are **not** in `app.jar`:

```
<install_dir>/
  runtime/
  native/ffmpeg/<platform>/    ffmpeg[.exe] + av*/sw* shared libraries, ~58 MB per platform
  app/app.jar                  <- the updater replaces this; the natives stay put
```

`app/build.gradle.kts` declares a detached `videoNatives` configuration and an
`unpackVideoNatives` task that pulls the prebuilt LGPL shared builds from
`org.bytedeco:ffmpeg:<version>:<classifier>` and strips what is not needed (`ffprobe`, the
JavaCPP `jni*` shims, `META-INF`). bytedeco is used purely as a checksummed CDN — no bytedeco
class is ever loaded, and nothing is added to the compile classpath. Packaging must copy
`app/build/native/ffmpeg/<host platform>/` to `<install_dir>/native/ffmpeg/<platform>/`.

Version this directory independently in the updater manifest. It changes only when ffmpeg is
upgraded, and keeping it out of `app.jar` is what stops every routine app update from carrying
~25 MB of unchanged natives.

Dev runs and tests find the binaries through the `share.ffmpeg.path` system property, which
`unpackVideoNatives` wires into `run`, `test` and the preview harnesses. `FfmpegBinaryLocator`
falls back to `PATH`, so a machine without the payload still works for development; camera
tests skip rather than fail when no binary is found.

The jlink module list in §3 is unaffected — the capture path is a subprocess plus pipe I/O and
adds no JDK module requirements.
