# Updater

Normative source: spec §9 (flow), §11 "Updater" (error taxonomy), §10.1 (required unit-test
items). Implemented in `:updater` (Phase 4); models shared with `:app` live in `:shared`.

Deliberately minimal — this is not a general-purpose updater. No UI beyond a progress window shown only while an update downloads/installs, no delta updates, no
channels, no rollback history beyond one backup generation.

## Install layout

The updater assumes it runs from `<install_dir>`, laid out as:

```
<install_dir>/
  recita[.exe]
  updater.properties      optional — see "Configuration" below
  updater.lock            single-instance lock, never deleted (see "Concurrency")
  updater-ui.jar          the progress window, extracted from the updater binary when an update runs
  installed.json          what the updater believes is installed (see "Components")
  update_pending.json     present only between a replace and a confirmed app launch
  update-staging/         verified payloads, between download and swap; cleared every run
  runtime/bin/java[.exe]  bundled jlink JRE (built by :packaging:jlinkRuntime)
  app/
    app.jar
    version.json          { "version": 1, "appVersion": "x.y.z" }
  app.backup/             present only mid-update or after a failed launch
  data/                   NEVER read or written by the updater (§9 pt 5)
```

`InstallLayout` (`updater/src/main/kotlin/org/example/updater/InstallLayout.kt`) is the single
place these paths are derived from `installDir`.

## Flow (`Updater.run()`)

1. **Startup recovery** — before anything else, decide what to do about a marker/backup left
   from a previous run (see "Failed-launch recovery" below).
2. **Read the ledger** `installed.json` (missing/corrupt ⇒ treated as "nothing known", so every
   component reads as stale and the install re-syncs from the server once).
3. **Version check**: `GET <endpoint>?platform=<platform>` → `VersionCheckResponse { release,
   components[] }`. Unreachable, non-2xx, or a body that doesn't parse ⇒ `VersionCheckResult
   .Unreachable` — proceeds exactly like "no update" (§9 pt 4, §11 "version check unreachable ⇒
   proceed without updating"). A malformed `release` string in an otherwise-valid response is
   *also* treated as "not newer" (§10.1), not as an error. A release listed in the ledger's
   `failedReleases` is skipped (see "Failed-launch recovery").
4. **If newer**, for the components whose checksum differs from the ledger's:
   - The progress window starts here (`progress.downloading(release)`), after the plan and the
     free-space check — see "Progress window". Runs that stop earlier never show anything.
   - Download to a temp file inside `install_dir` (same filesystem, for a cheap same-volume
     `ATOMIC_MOVE` later if ever needed). Download failure ⇒ discard, keep current app.
   - Verify SHA-256 against `checksum`. Mismatch ⇒ discard, keep current app (§11).
   - macOS bundle: `progress.verifying()` while the bundle is extracted and checked (no measurable
     progress); then `progress.installing()` and `progress.beforeSwap(targets)`. If a target about
     to be replaced overlaps the window's own runtime in either direction (`runtime/` — or the whole
     `.app` in bundle mode — lies under the target, or the target lies under it), the window is
     **closed first**: an open file blocks the rename on Windows, and on macOS the bundle would be
     moved from under it. App- or ffmpeg-only updates keep the window up.
   - Write `update_pending.json` (the marker) — **before anything moves**; see the next section.
   - `Replacer.backup()`: rename `app/` → `app.backup/` (deletes any pre-existing stale
     backup first, defensively).
   - `Replacer.replace()`: unzip the downloaded package into a fresh `app/`. The package
     contains the whole new `app/`, including its `version.json`. On **any** failure
     (corrupt zip, zip-slip attempt, IO error) the replacer rolls back internally —
     `app/` is restored from `app.backup/` before `replace()` returns `false` (§11
     "replacement failure ⇒ rollback").
     A package that unzips to zero files is rejected as corrupt: `ZipInputStream` reports
     non-zip bytes as an immediate end-of-stream rather than throwing, so without that check a
     bad artifact with a matching checksum would install an empty `app/` and report success.
   - On success the marker stays put and `app.backup/` is deliberately **not** deleted; both
     survive until the next updater run confirms the new version launched successfully. If the
     apply was abandoned and rolled back, the marker is removed again — nothing is pending.
5. **Close, then launch**: the progress window is closed (`progress.close()`, in the hand-off step,
   and in any case when `run()` ends) **before** the launch, so the `execv` on macOS never carries
   an open pipe or a child process across the hand-off. Then **launch**: `runtime/bin/java -jar app/app.jar` via `ProcessBuilder`, working directory
   `install_dir`, output/error discarded, **not waited on** (§9 pt 3 — the updater exits
   right after starting the app). If `runtime/` doesn't exist (dev/unpackaged layout), falls
   back to the launching JVM's own `java` (`java.home`) — or, when there is no `java.home`
   because the updater is itself a native image, to whatever `java` is on `PATH`.

Every branch above funnels into exactly one `launcher.launch()` call at the end of `run()` —
there is no path that leaves the user without a launched app.

## Components

A release is a set of components, each one zip whose contents *are* its target directory:

| id | target | typically changes |
|---|---|---|
| `app` | `app` | most releases |
| `runtime` | `runtime` | rarely |
| `ffmpeg` | `native/ffmpeg/<platform>` | rarely |

By default the **`checksum` is the identity**. It identifies an artifact exactly, and the updater
records it in `installed.json` at install time, so "is this stale?" is one string comparison — with
no versioning scheme to invent for pieces that share none (the JDK, ffmpeg's `7.1-1.5.11`, and the app).

The one exception is an optional descriptor **`version`** (an opaque token matching
`^[A-Za-z0-9._-]{1,64}$`, compared for equality only). It exists for artifacts that are not
reproducible — the signed macOS bundle zip changes bytes on every build — so checksum identity would
re-download them every release. When a descriptor carries a valid `version`, the ledger's `version`
is compared instead of its checksum. The checksum still verifies the download, and the ledger records
both. A malformed `version` is ignored with a warning (checksum identity applies). Manifests,
ledgers and markers without versions decode unchanged.

Consequences worth knowing:

- **Only stale components are downloaded.** A release that only rebuilds the runtime leaves
  `app-<platform>.zip` byte-identical, so the app is not re-fetched. That is why `releaseVersion` is separate
  from `appVersion` in `gradle.properties`: bumping the release alone is what makes such a release
  expressible.
- **Nothing is swapped until every stale payload is downloaded and verified.** Otherwise an
  `app.jar` could land while the runtime it needs never arrived. If any component fails, none are
  applied; if a swap fails midway, every component already swapped is rolled back in reverse.
- **`target` is a path from the network** and is validated by `ComponentTarget` before use —
  absolute paths, `..`, anything escaping the install directory, anything under `data/`, and the
  updater's own files (`updater.properties`, `installed.json`, `update_pending.json`, `updater.log`,
  `update-staging`, `updater.lock`, `updater-ui.jar` and its `.tmp`) are rejected, and one bad target aborts the whole release rather than applying part of it.
- **Executable bits are restored after unzipping.** `java.util.zip` cannot read unix modes, so
  `runtime/bin/java` and `ffmpeg` would otherwise arrive non-executable and the launch would fail
  confusingly. `Replacer` marks anything directly under a `bin/` directory, plus `ffmpeg`.
- **Components are platform-specific**, so the updater sends `?platform=` (`HostPlatform`, the same
  vocabulary as `:app`'s `HostOs.nativeDirName`). An unknown platform gets no components rather
  than another platform's runtime.

## Failed-launch recovery (§11 "restore backup on next run")

This is the one genuinely stateful piece of the design, so it's worth spelling out precisely.

- **Before the first file is moved**, the updater writes `update_pending.json`
  (`{ "version": 1, "appliedVersion": "...", "appliedAt": "..." }`) at `install_dir` — **not**
  under `data/`. It therefore means "an apply was in flight", covering both "swapped, launch
  unconfirmed" and "died partway through the swap"; both want the same remedy from the next run.

  Writing it *after* the replacement instead — as this originally did — is what made the second
  case destructive: a backup with no marker reads as `DELETE_STALE_BACKUP`, so the next run
  deleted the only intact copy of `app/` while `app/` itself held a partial unzip. Regression
  test: `UpdaterTest."an apply interrupted mid-unzip is rolled back, not treated as a stale
  backup"`.
- `:app`'s `Main.kt` deletes that file once startup has gotten far enough to be considered
  successful (after the root Decompose component is constructed, before the Compose window is
  shown). The assumption, documented at the call site, is that the updater always launches the
  app with working directory `install_dir` (§9 layout), so
  `Path.of(System.getProperty("user.dir")).resolve("update_pending.json")` is the marker.
  **If packaging ever changes what CWD the launched `app.jar` sees, this must move to a path
  passed explicitly (e.g. a JVM system property or argument) instead of relying on CWD.**
- On its *next* run, the updater checks the marker/backup combination via a pure decision
  table (`BackupDecision.decide`, table-tested in `BackupDecisionTest`):

  | marker present | backup present | action |
  |---|---|---|
  | yes | yes | restore `<target>.backup` → `<target>` (the last update's launch was never confirmed) |
  | yes | no  | nothing to restore (anomaly — backup missing); marker is still deleted |
  | no  | yes | delete the stale backup (last update *was* confirmed; backup is just leftover) |
  | no  | no  | nothing to do |

  The table is unchanged from the single-component design — it is simply applied **once per
  target**, which is why `BackupDecision` and its table test needed no edits.

  The marker itself is always deleted once handled, regardless of which branch ran.

- **The failed release is recorded**, not just rolled back. Without that, recovery restores the
  backup and the very next `decideUpdate()` re-offers the same broken release, re-applies it, and
  fails again — rolling back and re-breaking on every launch, forever. The marker names the
  release and the ledger's `failedReleases` remembers it, so it is skipped until the server offers
  a different one. A *fixed* release under a new version still installs, so nobody is pinned to an
  old build; re-publishing different bytes under the *same* version is not detectable, and the
  escape hatch is to bump the version (or delete `installed.json`).

## Configuration

Two things vary per deployment; both are resolved once in `UpdaterConfig`, precedence high to
low:

- **Install dir**: `--install-dir=<path>` CLI arg, else the process's working directory
  (assumed to be `install_dir`, matching §9's launch convention).
- **Version-check endpoint**: `--endpoint=<url>` CLI arg, else `endpoint=<url>` in
  `updater.properties` next to the install dir, else none. "None" is handled identically to
  "unreachable" — the update check is skipped and the existing app launches. The real server
  contract (§13 open question 1) is still pending; this only fixes *where* the URL comes from
  so the contract can land later without touching call sites in `Updater`/`HttpVersionFetcher`.
- **Component URLs** may be relative to the version endpoint (the web backend emits
  `download/<v>/<artifact>`). `HttpVersionFetcher` resolves each against the endpoint URI without its
  query string (`URI.resolve`: the last path segment, `latest`, is replaced), so
  `https://host/koubic/api/version/latest` + `download/1.0.1/app-windows-x86_64.zip` becomes
  `https://host/koubic/api/version/download/1.0.1/app-windows-x86_64.zip`. Absolute URLs pass through; a component
  whose resolved URL is not http/https is skipped with a log line. Downloader and ledger only ever
  see absolute URLs.

## macOS bundle mode

When the updater is the main executable of an app bundle (`<X>.app/Contents/MacOS/<exe>` on macOS,
detected by `MacBundle.detect` from `ProcessProperties.getExecutableName()` in the native image, or
`ProcessHandle` on a JVM), it runs in **bundle mode**. Anywhere else, nothing below applies and
Windows/Linux behaviour is unchanged.

```
Recita.app/Contents/{MacOS/recita, runtime/, native/ffmpeg/, Resources/{sami.icns, updater.properties,
                     seed/{app/, installed.json}}}
~/Library/Application Support/Recita/   = install dir = the app's user.dir (app/, data/, installed.json, ...)
```

- **Configuration**: the install dir is `~/Library/Application Support/Recita` (created if missing),
  and the endpoint comes from `<bundle>/Contents/Resources/updater.properties`. `--install-dir=` and
  `--endpoint=` still win.
- **Seeding** (`BundleSeeder`, run by `Updater` *after* recovery, before the version check): if
  `<support>/app/app.jar` is missing, or the bundle's `seed/app/version.json` is strictly newer than
  the installed `app/version.json`, `seed/app` is copied in (into `app.seeding/`, then renamed into place).
  An unreadable version on either side never replaces an existing app (`SeedDecision`, never downgrade).
  Ledger merge (`SeedLedgerMerge`): `@bundle` entries always follow the running bundle's seed entry.
  The `app` entry and the release are taken only when the app was seeded, and the release never moves
  backwards. Other seed entries are ignored. In the seed ledger, `checksum`/`installedAt` are optional.
  If the `@bundle` entry changes but the app was not seeded (for example, an older DMG dragged over a
  newer install), the ledger's release is cleared, so the next check compares components.
  A failed copy leaves the installed app untouched.
  **Packaging contract (Increment 3):** the seed `installed.json`'s `bundle.version` must equal the
  manifest's `bundleVersion` for that build. If they differ, every start re-downloads the bundle,
  or skips a bundle update that was needed.
- **`@bundle` target**: `ComponentTarget` resolves the special target `@bundle` to the running
  bundle's root, and only in bundle mode. Outside it, and for every other `@…` target, the release
  is rejected. The bundle is compared by `version`.
- **Skip the whole release**: if the plan needs `@bundle` but the bundle is translocated
  (`/AppTranslocation/` in its path) or its folder or the bundle itself isn't writable, nothing is
  downloaded or applied. This is logged, the release is not blacklisted, and the installed app launches.
- **Bundle swap** (`BundleInstaller` / `DittoBundleInstaller`): after the SHA-256 check, the zip is
  extracted with `/usr/bin/ditto -x -k` into `.<name>.staging` beside the bundle (never
  `java.util.zip`, which loses symlinks, modes and signatures). It must contain exactly one `*.app`
  with `Contents/Info.plist`, and `codesign --verify --deep --strict` must pass. If the current
  bundle has a TeamIdentifier (`codesign -dv`), the new one must have the same. A failure to read the
  current signature fails closed. Finally the new bundle's own updater must pass
  `Contents/MacOS/recita --self-test` (exit 0 within 60 s; the flag touches no file), because an
  updater that cannot start could never recover anything. All of this happens before the marker is
  written. The swap then renames the bundle to `.<name>.backup` and moves the new one into place.
  The marker, rollback and recovery are the same as for every other component. The marker records
  `previousVersion` and the swapped bundle's absolute `bundleRoot`. If the user moved the app
  before recovery ran, recovery restores the recorded path when it is a `*.app` with a backup.
  Otherwise it leaves the bundle alone and keeps the marker.
- **Release policy for bundle failures**: a **checksum mismatch is retried** at the next launch,
  as for every component (a captive portal or a truncated transfer looks the same). The
  downloader also fails a body shorter than its `Content-Length`. Once the checksum has matched,
  the bytes are what was published, so a bundle failing anything after that **blacklists the
  release**: extraction, structure, codesign, team, self-test, or a seed `installed.json` whose
  `@bundle` version differs from the descriptor's `version`. That last check stops a re-seed loop:
  seed merge → release cleared → bundle swapped again, on every start. A *local* failure (cannot prepare, rename
  refused, App Management) does not. Instead it records `bundleSwapFailedAt` in the ledger, and
  releases that need the bundle are skipped for 24 h, so the bundle is not re-downloaded on every
  start. App-only releases continue normally. A successful swap clears the cool-down.
- **Relaunch**: after a successful bundle swap the updater runs
  `/usr/bin/open -n <bundle> --args --post-bundle-swap` and exits without launching java. The new
  bundle's updater sees `--post-bundle-swap` and only launches: the marker is still waiting for the
  app's confirmation. If a later run's recovery restores the previous bundle, it relaunches through
  the restored bundle with `open -n` too. If `open` fails, the app is launched directly.
- **Launch** (`MacExecLauncher`): `chdir(<support>)` and then `execv(<bundle>/Contents/runtime/bin/java,
  -Xdock:name=Recita -Xdock:icon=<bundle>/Contents/Resources/sami.icns
  -Dshare.ffmpeg.path=<bundle>/Contents/native/ffmpeg --enable-native-access=ALL-UNNAMED -jar
  <support>/app/app.jar)`, through GraalVM `@CFunction` bindings (`updater/src/main/java/.../mac/MacExec.java`).
  This is tried only in a native image on macOS. If execv returns, the same command is started as a
  child process with the same working directory. The bindings are `@Platforms(DARWIN)` behind a
  build-time-folded `Platform.includedIn(DARWIN)`, so Windows and Linux images never link them.
- **No `/` install dir** (`Bootstrap`): on macOS, if the executable looks like it is inside an app
  bundle but detection rejected it, or the install dir would be the filesystem root (a Finder launch
  has `/` as its working directory), the updater writes `~/Library/Logs/Recita/updater.log` and exits
  1 without launching anything.

## Crash safety (all platforms)

- **Nothing is deleted under a meaningful name.** `Replacer.discard`, `restore` and `moveAside` first
  rename the tree atomically to a `.<name>.trash-<uuid>` sibling, then delete it. A crash mid-delete
  therefore never leaves a half-deleted `app/`, `Recita.app` or `app.backup/`. Leftover trash is
  removed at the next start: anything matching `.*.trash-*` in the install dir, plus that
  component's own trash beside each component and beside the bundle.
- **Stale backups are removed before the marker is written.** A backup next to a marker can
  therefore only have been made by that apply.
- **The marker is durable**: temp file → `force(true)` → atomic rename → fsync of the directory,
  the same as `installed.json` (`AtomicFiles`). The install dir and the bundle's parent are fsynced
  before the first swap rename.
- **An empty or unparseable marker restores every backup that exists.** It also drops those ledger
  entries and clears the release, so the next check re-syncs.
- **Blacklisting needs evidence.** Recovery blacklists the marker's release only if something was
  actually swapped (a backup existed, or a new component is on disk). A crash between writing the
  marker and the first rename blacklists nothing.
- **A rollback that cannot finish keeps the marker**, so the next start's recovery restores what
  is still swapped. Recovery then blacklists the release, because something was swapped.
- **Duplicate component ids, or targets that repeat or nest, reject the whole release.**
- **macOS `fsync` is not `F_FULLFSYNC`**: what that leaves uncovered and why it is accepted is in
  `AtomicFiles`.
- **Known window:** between renaming the bundle to its backup and moving the new one in, a crash
  leaves no app at the bundle's path, only `.Recita.app.backup`. The fix is
  `renamex_np(RENAME_SWAP)`, an atomic exchange, through one more `@CFunction`. Not done yet.

## Progress window

Without feedback a slow update looks like a click that did nothing. While an update downloads and
installs, a small window shows what is going on. Sources: `updater/.../ProgressWindow.kt`
(`ProcessProgressWindow`), `UpdateProgress.kt` (the interface and `DownloadMeter`), and the
`:updater-ui` module (plain Java, no dependencies).

**Process model.** The window is a separate process: `java -jar <install_dir>/updater-ui.jar`
(with `-Xmx48m -XX:+UseSerialGC -XX:TieredStopAtLevel=1`; on macOS also `-Xdock:name=Recita`, the
bundle's icon and `-Dapple.awt.application.name=Recita`), working directory the install dir,
stdout/stderr discarded. Java is the bundled JRE only: macOS bundle mode uses the bundle's
`Contents/runtime/bin/java`; otherwise `runtime/bin/javaw.exe` on Windows (never `java.exe`, which
would open a console) or `runtime/bin/java`. No PATH or `java.home` fallback.

**Protocol** (stdin, one ASCII line per command; `ProgressCommand` in `:updater-ui`):

| line | meaning |
|---|---|
| `DOWNLOADING <release>` | label "Downloading update <release>" (the release is sanitised: printable ASCII, no spaces, 64 chars) |
| `PROGRESS <permille>` | overall download progress 0..1000; turns the bar back to determinate |
| `VERIFYING` / `INSTALLING` | indeterminate bar with the matching label |
| `CLOSE` | close the window and exit; end of stdin does the same |

Unknown lines are tolerated in both directions. `DownloadMeter` turns per-download byte counts
into one never-decreasing fraction: the manifest carries no sizes, so each component gets an equal
share of the bar, filled by its `Content-Length`.

**Show delay.** The window process starts at once, but the window appears only after
`--show-delay-ms` (400 ms), so a fast update finishes without flashing it up.

**The download thread never blocks on the window.** Commands are `offer`ed to a bounded queue
(64) drained by one daemon writer thread; `PROGRESS` is throttled to 10 per second. A hung child
can only block the writer thread, and further commands are dropped.

**Why not AWT inside the native image, nor a native toolkit.** AWT in a native image needs
reachability metadata, shared libraries and fonts without a `java.home`, and on Windows/Linux the
updater binary is never replaced by an update, so a bug there would be permanent. A native window
through `@CFunction` means per-OS code testable only on real machines. The jlink runtime already
ships `java.desktop` (the app needs it), so the window costs a few kilobytes of Java.

**Text.** Five strings in `Messages`, English or Czech by the system display locale
(`Locale.Category.DISPLAY`, language `cs`).
They are in code, not in the app's string set: the window runs outside the app with no config.

**Fallbacks.** No bundled runtime, a missing embedded jar, a failed extraction or start, or the
first write error (the child died) each log one line and mean "no window"; the update proceeds
unchanged. The window process reads stdin from its first instant: its main thread makes no AWT
call, the window is set up on a separate thread, and commands arriving before it exists are
condensed (last `DOWNLOADING` plus the last command after it) and replayed. So a headless JVM
(`GraphicsEnvironment.isHeadless()`), a hanging toolkit start-up or a crashed window never stop it
draining stdin. `Updater` wraps every progress call, and `Bootstrap` falls back to no progress if
the window cannot even be created, so a broken display can never cost the launch. Logging inside
`ProcessProgressWindow` never throws either: a full disk cannot skip a kill.

**`close()`** sends `CLOSE`, closes stdin, waits up to 3 s for the process, then `destroyForcibly`
and waits up to 2 s; once the process is gone it also closes the updater's end of the pipe, so no
descriptor crosses the macOS `execv`. It is idempotent. SIGPIPE: a write to a dead child raises SIGPIPE, which the
JVM and the GraalVM native image catch with a no-op handler (verified on the Linux image by
`kill -PIPE` and `kill -9` of the window mid-download); macOS is unverified, see "Manual
verification".

**Jar extraction.** `updater-ui.jar` is embedded in the native image as
`org/example/updater/ui/progress-ui.jar` and extracted to `<install_dir>/updater-ui.jar` (outside
`app/`, `runtime/` and the staging dir, so no swap touches it) through a temp file and rename, only
when the bytes differ. If the rename fails but a jar exists (Windows: a leftover window holds it),
the existing one is used.

## Concurrency

`UpdaterLock` takes an OS file lock (`FileChannel.tryLock`) on `<install_dir>/updater.lock` before
anything that touches the install dir (recovery, seeding, swaps). It is an OS lock, not a "file
exists" convention, so a crash or kill never leaves a stale lock. The file is never deleted (that
would reopen the unlink/relock race).

- **A second instance exits quietly:** `Busy` logs one line and exits 0 without launching
  anything; the first updater launches the app once. A lock that cannot be examined at all
  (`Unavailable`) logs a warning and the updater continues without it.
- **Windows/Linux:** the holder keeps the lock until it has started the app and exits; the app does
  not inherit it.
- **macOS bundle mode:** `fcntl` locks survive `execv`, so the lock is **released just before the
  hand-off** (`beforeHandOff`). A relaunch through a restored bundle is a full updater run that
  needs the lock itself. The `--post-bundle-swap` branch takes no lock: it is started by the
  holder, which released it, and only launches.
- **Known limitation:** this guards updater against updater, not updater against a running app. A
  click while the app is open still runs recovery and a possible update under it.

## Download timeouts

`HttpDownloader` (`Downloader.kt`) previously had only a 10 s connect timeout, so a server that accepted a
connection and went silent hung the updater, and the app never started. Now:

| limit | default | covers |
|---|---|---|
| headers | 30 s | request sent until response headers arrive |
| stall | 30 s | longest gap between two body chunks (time in the listener does not count) |
| overall | 45 min | the whole download, a backstop against a trickle that never quite stalls |

Any of them fails the download like any other failure: the partial file is discarded, the current
app keeps running, and the next launch retries. 30 s tolerates a slow clinic network without
making a dead connection hang the start; 45 min is far
longer than any real component needs, and no user waits more than that.

## Why `java.net.http` instead of Ktor

`:updater` is a candidate for native-image packaging later (§9 mentions GraalVM native-image
as one option). To keep that door open, the module avoids Ktor entirely and uses the JDK's
built-in `HttpClient` for both the version check and the download. The only non-JDK runtime
dependency is `kotlinx-serialization-json`, needed to decode `VersionCheckResponse` /
`AppVersionFile` / `UpdateMarker`.

## Error handling (§11 "Updater")

| §11 error | Where handled |
|---|---|
| version check unreachable | `HttpVersionFetcher` → `VersionCheckResult.Unreachable` → `Updater` skips the update |
| download failed/incomplete | `Downloader.download()` returns `false` → `Updater` discards, keeps current app |
| download stalled / timed out (headers, no data, overall) | `Downloader` logs it and returns `false`, same as a failed download (see "Download timeouts") |
| checksum mismatch | `Sha256.matches()` → `Updater` discards, keeps current app |
| replacement failure (rollback) | `Replacer.replace()` catches `IOException`, restores backup internally, returns `false` |
| app failed to launch post-update (restore backup on next run) | `update_pending.json` marker + `BackupDecision` (see above) |

## Testing

`updater/src/test/kotlin/org/example/updater/`: `BackupDecisionTest` (decision table),
`Sha256Test` (known-answer digest), `ReplacerTest` (backup/replace/rollback/zip-slip against
`@TempDir` fake install layouts), `ProcessAppLauncherTest` (bundled-vs-fallback java path
selection, no process actually spawned), `HttpVersionFetcherTest` (JSON parsing against a real
loopback `com.sun.net.httpserver.HttpServer` — no mocking framework, no external network),
`UpdaterConfigTest`, and `UpdaterTest` (the full flow end-to-end through `FakeAppLauncher` /
`FakeDownloader`, real filesystem operations against `@TempDir`). Bundle mode: `MacBundleTest`
(detection, translocation, writability, launch command, seed decision table), `BundleSeederTest`,
`ComponentTargetTest`, `UpdaterBundleModeTest` (version identity, skip-whole-release, swap,
rollback, recovery through `FakeBundleInstaller`), `DittoBundleInstallerTest` (scripted
ditto/codesign/open/self-test, plus the real process runner's timeout), `MacExecLauncherTest`
(execv fallback), `BootstrapTest` (start-up wiring, post-swap, the macOS `/` guard),
`ReplacerTrashTest` (trash-rename rule) and `LedgerJsonCompatibilityTest`. Progress and
concurrency: `ProgressWindowTest` (command line, java lookup, protocol, queue and fallbacks),
`DownloadMeterTest`, `UpdaterLockTest`, and the timeout/listener cases in `HttpDownloaderTest`.
The window itself is tested in `:updater-ui` (`ProgressCommandTest`).
`AppVersionTest` (parsing, comparison, malformed-version handling) and `ComponentDescriptorJsonTest`
live in `:shared` next to the models.

```bash
./gradlew :updater:test :updater-ui:test :shared:test
```

## Packaging (implemented 2026-09-08)

`./gradlew :updater:nativeCompile` produces a standalone GraalVM native binary at
`updater/build/native/nativeCompile/recita` (~28 MB; `ldd` shows only `libz` and `libc`, no
`libjvm`). GraalVM Community 25 is downloaded on demand by the foojay toolchain resolver — nothing
is installed system-wide. No `META-INF/native-image` config is needed: the module's only non-JDK
dependency is `kotlinx-serialization-json` and every call site uses an explicit `X.serializer()`,
so nothing is reached reflectively. `--no-fallback` enforces that.

Two things worth knowing:

- `System.getProperty("java.home")` **is null in a native image**, which is why
  `resolveJavaExecutable` takes a nullable `javaHome` and falls back to `PATH`. The §9 layout
  always has `runtime/`, so this is the half-assembled-install path — but before the fix it was
  an NPE, not a fallback.
- Gradle's JDK auto-provisioning does not preserve symlinks, so GraalVM's `bin/native-image`
  arrives as a zero-byte file. `:updater:repairGraalvmLaunchers` restores it from `lib/svm/bin/`
  and runs before `nativeCompile`. Without it the build fails with an opaque "A problem occurred
  starting process".

**Windows (`recita.exe`).** The same `nativeCompile` on a Windows host produces
`updater/build/native/nativeCompile/recita.exe` (~27 MB). It needs the MSVC toolchain (Visual
Studio 2022 Build Tools, "Desktop development with C++" workload) because native-image links with
`link.exe`. The image is linked as a **GUI-subsystem** executable
(`-H:NativeLinkerOption=/SUBSYSTEM:WINDOWS` + `/ENTRY:mainCRTStartup`, PE Subsystem = 2) so no
console window appears; the updater never writes to stdout/stderr, only to `updater.log`.
`repairGraalvmLaunchers` is Linux-only and skips itself on Windows. The launched app runs via
`runtime/bin/javaw.exe`. Build with `./gradlew :packaging:releaseWindowsX64`.

**Embedded progress window.** `:updater`'s `processResources` takes the `:updater-ui` jar (the
`progressUiJar` configuration) as `org/example/updater/ui/progress-ui.jar`, and the native image
includes it through its `reachability-metadata.json`. `:packaging`'s `computeBundleVersion` hashes
`updater-ui/src/main` and `updater-ui/build.gradle.kts`, so a UI change bumps the macOS bundle.
The jlink runtime lists `java.desktop` for the app and the window both. The window's icon is the
app's artwork scaled to 64x64 by `:updater-ui:scaledIcon`.

See `docs/dev/packaging-and-deployment.md` §1b for the full install layout and release flow.

## Known gaps / explicitly out of scope here

- **macOS packaging**, and all code signing (Authenticode / macOS notarization), remain untouched.
  linux-x64 and windows-x64 are built and verified. Bundle mode (above) is implemented and unit-tested
  on Linux, but execv, ditto, codesign, `open -n` and translocation have not yet run on a real Mac.
- **Windows/Linux keep the old updater.** `recita[.exe]` is not a release component, so existing
  installs run their old updater (no progress window, no download timeouts, no lock) until they
  are reinstalled. macOS gets all of it through bundle updates.
- **The endpoint is derived from `serverBaseUrl`.** `updater.properties` is generated by `:packaging`
  as `-PupdateEndpoint` if given, else `${serverBaseUrl}/api/version/latest` (root `serverBaseUrl`
  property, default malenia `https://malenia.feld.cvut.cz/koubic`; `-PserverBaseUrl=http://192.168.122.183:10001`
  targets the plain-HTTP test container).
  The same property is baked into `app.jar` for config/upload/check-in/logs.
- **CWD assumption for the marker path** (see above) — revisit if packaging launches the app
  differently.

## Manual verification (progress window, lock, timeouts)

No separate Mac checklist document exists yet; these items complement the real-Mac list in
`docs/HANDOFF-2026-12-04-ci-mac-release.md`. Use `tools/mock-server/server.py --download-kbps N`
to make an update slow enough to see, and `--stall-after-bytes N` for the timeout.

macOS (watch `~/Library/Application Support/Recita/updater.log`):

- The Dock shows "Recita" (with the app icon, not "java") for the progress window.
- The window closes **before** the `execv` hand-off and before the bundle swap: no progress
  window remains while the app starts, and no leftover `java` process
  (`pgrep -fl updater-ui`).
- SIGPIPE: kill the window (`pkill -f updater-ui.jar`) mid-download. The updater must carry on and
  finish the update (the Linux image does; macOS is unverified).
- A second click while an update runs exits quietly and opens no second window.
- `--stall-after-bytes`: the update is abandoned after about 30 s and the current app launches.

Windows:

- A forced runtime update (a release with a changed `runtime` component) swaps successfully: the
  window is closed before the swap, so `runtime/bin/javaw.exe` is not held open.
- The app window gets focus after the progress window closes.
- No console window appears at any point.
