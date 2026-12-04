# Releasing a new version

How to build a new Windows release of Recita and publish it, so that every installed client updates
itself on its next start. Background and design: [`docs/SPEC-release-pipeline.md`](../SPEC-release-pipeline.md),
[`updater.md`](updater.md), [`packaging-and-deployment.md`](packaging-and-deployment.md).

## TL;DR

From Git Bash in the repo root, on the Windows build machine:

```bash
./gradlew -PappVersion=1.0.2 -PserverBaseUrl=https://malenia.feld.cvut.cz/koubic :packaging:publishWindowsRelease
```

It ends with `==> published 1.0.2` and `BUILD SUCCESSFUL`. Anything else means nothing was
published, or the release was withdrawn again (see [When it fails](#when-it-fails)).

## How it fits together

```
build machine (Windows)                share_web container                 clinic PC
-----------------------                ---------------------------          ------------------
gradlew publishWindowsRelease   ssh    /srv/task-protocoller/releases/     recita.exe
  1. server checks  ─────────────────▶   1.0.1/  1.0.2/ ...                  GET .../api/version/latest
  2. build release                       read by the web backend  ◀───────── ?platform=windows-x86_64
  3. release.sh: upload, verify, mv      GET /api/version/latest            downloads changed parts,
  4. live check   ◀───────────────────   GET /api/version/download/<v>/..   starts the app
```

- Clients reach the server as `https://malenia.feld.cvut.cz/koubic`. malenia reverse-proxies that
  path to the `share_web` container (also reachable internally as `http://192.168.122.183:10001`).
  Publishing to `share_web` therefore publishes to every clinic.
- The backend reads the releases directory on every request. No restart, no database.
- A release is three components plus an install bundle: `app-windows-x86_64.zip`, `runtime-windows-x86_64.zip`,
  `ffmpeg-windows-x86_64.zip`, `install-recita-windows-x64.zip`. Clients download only the components
  whose checksum changed. An app-only release costs them about 80 MB.

## Prerequisites (once per build machine)

| What | Check |
|---|---|
| Windows x64 host (jlink and native-image build only for the host OS) | — |
| Git for Windows (Git Bash: `bash`, `ssh`, `scp`, `sha256sum`, `curl`) | `bash --version` |
| Python 3 on `PATH` (release.sh uses it to read JSON and zips) | `python --version` |
| VS 2022 Build Tools, C++ workload (native `recita.exe`) | `"/c/Program Files (x86)/Microsoft Visual Studio/Installer/vswhere.exe" -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath` prints a path |
| `ssh share_web` works without a password prompt (`~/.ssh/config` alias, root key) | `ssh -o BatchMode=yes share_web true` |
| VPN MTU 1400 (larger MTU makes big uploads hang) | see the web repo's `docs/container_deployment.md` |

Install the Build Tools without winget (elevated PowerShell):

```powershell
$exe = "$env:TEMP\vs_BuildTools.exe"
Invoke-WebRequest https://aka.ms/vs/17/release/vs_BuildTools.exe -OutFile $exe
Start-Process $exe -Wait -ArgumentList '--quiet','--wait','--norestart','--add','Microsoft.VisualStudio.Workload.VCTools','--includeRecommended'
```

## Releasing step by step

### 1. Pick the version

- See what is live: `curl -s 'http://192.168.122.183:10001/api/version/latest?platform=windows-x86_64'`
  (or the malenia URL from a network that reaches it).
- The new version must be plain `x.y.z` and **strictly newer** than the live one. Clients ignore
  anything else, and the pipeline refuses it.
- **Normal release (the app changed):** pass only `-PappVersion=x.y.z`. The release version follows it.
- **Runtime- or ffmpeg-only release:** keep `appVersion` and pass `-PreleaseVersion=x.y.z`. Clients then
  skip re-downloading `app-<platform>.zip`.
- Never set `releaseVersion` in `gradle.properties`. A pinned value silently overrides every
  `-PappVersion` (it once published app 1.0.1 as release 1.0.0).
- Published versions are immutable. To ship a fix, bump again.

### 2. Make sure the code is what you want to ship

- Work from the branch you release (`old_ui` today), with a clean tree, committed and pushed.
- Run the tests: `./gradlew :app:test :updater:test :shared:test`.

### 3. Publish

```bash
./gradlew -PappVersion=<x.y.z> -PserverBaseUrl=https://malenia.feld.cvut.cz/koubic :packaging:publishWindowsRelease
```

This takes about 1–3 minutes. In order, it:

1. **`checkReleasePublishable`**, seconds, before any build: confirms the server is reachable, the
   version is not published yet, and it is newer than the live release.
2. **`releaseWindowsX64`**: builds `packaging/build/release/<x.y.z>/` with every artifact and a
   `.sha256` sidecar for each.
3. **`tools/release/release.sh --no-build`**:
   1. checks that the build matches the server and version: the updater endpoint and the URL
      baked into `app.jar` must both be `-PserverBaseUrl`
   2. uploads only the declared artifacts to `releases/.incoming-<x.y.z>/` (invisible to clients)
   3. verifies the checksums on the server, then renames the directory to `<x.y.z>/`. This is the
      moment the release goes live.
   4. checks the live endpoint: the release number, every component's checksum and size, and
      the install bundle. If this fails, it **withdraws** the release by renaming it to
      `.failed-<x.y.z>-<timestamp>`.

Expected tail:

```
==> checking the live endpoint (http://192.168.122.183:10001/api)
release 1.0.2
  app: ok  .../api/version/download/1.0.2/app-windows-x86_64.zip  79775494 bytes
  runtime: ok  ...
  ffmpeg: ok  ...
  install-recita-windows-x64.zip: ok  ...
==> published 1.0.2
```

### 4. Check through malenia

The build machine cannot reach malenia, so the pipeline verifies through the internal address.
From a network that reaches malenia, run:

```bash
curl 'https://malenia.feld.cvut.cz/koubic/api/version/latest?platform=windows-x86_64'
```

It must show the new `release`. `url` values are relative (`download/<v>/app-<platform>.zip`). That is
intended: the updater resolves them against its endpoint.

### 5. What happens on clinic PCs

Each install updates itself the next time someone starts it through `recita.exe`. It downloads
the changed components, swaps them in with rollback, and starts the app. The window title shows
the new version (`Recita (v1.0.2)`). If the new app does not start, the next run restores the
previous version and skips that release until a newer one appears.

**`recita.exe` itself is never updated** (it is not a component). Updater changes reach clinics
only through a fresh install bundle (next step).

### 6. New installs

Hand out `packaging/build/release/<x.y.z>/install-recita-windows-x64.zip`. It is also downloadable from
`https://malenia.feld.cvut.cz/koubic/api/version/download/<x.y.z>/install-recita-windows-x64.zip`.

1. Unzip it into a folder the user can write to (the app keeps `data/` next to itself; not
   `Program Files`).
2. Start `recita.exe` (pin a shortcut to it, not to the jar).
3. The first start may show a SmartScreen warning: the binaries are not signed yet.

## Test releases (test container)

To try the update flow without real clients picking up a test build:

```bash
./gradlew -PappVersion=9.0.0 -PallowTestPublish=true :packaging:publishWindowsRelease   # default serverBaseUrl = test container
```

- Without `-PallowTestPublish=true`, any non-`https://` server is refused. A test build on
  `share_web` would be offered to every malenia client and cut them off from their server.
- **Always remove a test release right after the test**, and pick a version far above
  production so it can't be confused with one:
  `ssh share_web 'rm -rf /srv/task-protocoller/releases/9.0.0'`.
- Test installs: unzip that version's `install-recita-windows-x64.zip` into a scratch folder and run its
  `recita.exe`. Its log is `updater.log` next to it.

## Withdrawing a release

```bash
ssh share_web 'ls /srv/task-protocoller/releases/'
ssh share_web 'mv /srv/task-protocoller/releases/1.0.2 /srv/task-protocoller/releases/.withdrawn-1.0.2'
```

- The previous version becomes "latest" immediately.
- Clients that already installed 1.0.2 **stay on it**: the updater never downgrades. To move them
  on, publish a fixed 1.0.3.
- Do not delete and then re-publish the same number with different bytes. Clients that recorded a
  failed launch of it would still skip it, and the others would never notice the change.

## CI draft releases

**Branches.** `old_ui` is the development line, and `master` is the release line.
- A push to `old_ui` builds, tests, and replaces the rolling **`latest-build`** pre-release. Its version is the highest `v*` tag so far, or `1.0.0` before the first tag. That number is never above the next release, so an install from `latest-build` still updates to the next real release.
- A push to `master` builds and tests only.
- A release starts as a merge of `old_ui` into `master`. `master` accepts changes only through a pull request from `old_ui`: branch protection requires a PR and the `only-from-old_ui` check (`.github/workflows/master-guard.yml`), enforced for admins too. A fix therefore has to be on `old_ui` first.
  - Open and merge the PR: `gh pr create -B master -H old_ui -t "Release X.Y.Z" -b ""`, then `gh pr merge --merge`. Prefer a merge commit, so `master` keeps the `old_ui` history.
  - Tag the merge commit and push the tag: `git fetch origin master && git tag -a vX.Y.Z origin/master -m "Recita X.Y.Z" && git push origin vX.Y.Z`.
  - CI refuses a tag that is not on `master`, and so does `release.sh --from-github`.
  - The GitHub Release stays a draft until `release.sh X.Y.Z --from-github` has published it to share_web and the live check passed. Then the script marks it published and Latest.

Tag builds (`vX.Y.Z`) are built by the CI workflow (`.github/workflows/release.yml`): the `windows`
job builds the Windows files above, and the `macos` job (Apple Silicon runner) builds the macOS
files:

| File | What it is |
|---|---|
| `app-macosx-arm64.zip` | component `app` (the same app, built with macOS skiko natives) |
| `Recita-macosx-arm64.app.zip` | component `bundle` (target `@bundle`): the whole signed `Recita.app`. Compared by its `version` (`bundleVersion`), not its checksum, so clients only download it when the bundle really changed |
| `install-recita-macosx-arm64.dmg` | first install on a Mac (drag Recita to Applications) |
| `manifest-macosx-arm64.json` | the macOS manifest (`app` + `bundle`) |

Each has a `.sha256` sidecar. No file name is shared between the platforms; the `release` job
refuses to create the draft if one ever is. Without the signing secrets the Mac build is ad-hoc
signed (pilot: users confirm "Open Anyway" once). See
[`packaging-and-deployment.md`](packaging-and-deployment.md) §1c for the secrets.

The workflow uploads every file to a draft release.
If that upload fails part-way, the draft is left partial. Delete it by hand
(`gh release delete vX.Y.Z`) before re-running the workflow, which refuses to overwrite an
existing release for the tag.

### Publishing a CI release (both platforms)

The CI runners cannot reach share_web, so publishing stays manual, from a machine that has `gh`
(logged in, repo member), `ssh share_web` and Python 3 (Git Bash on Windows works):

```bash
tools/release/release.sh 1.0.3 --from-github --dry-run   # download + every check, uploads nothing
tools/release/release.sh 1.0.3 --from-github             # the real thing
```

`--from-github` runs `gh release download v1.0.3` (the draft is fine) into
`packaging/build/release/1.0.3/` (wiped first), then follows the `--no-build` path for **both**
platforms. Per platform it checks that

- every artifact and its `.sha256` sidecar exist and match (list below);
- the manifest is valid JSON, for this release and platform, names the expected components, and
  every component artifact is present with a matching checksum;
- the baked updater endpoint is production: `updater.properties` in the install bundle (Windows) or
  at `Recita.app/Contents/Resources/updater.properties` inside `Recita-macosx-arm64.app.zip` (Mac),
  and the `serverBaseUrl` baked into `app.jar`, both equal the production server;
- the seed `installed.json` (Windows: in the install zip; Mac: `Recita.app/Contents/Resources/seed/`)
  has `release` = the release, and every component `version` in the manifest (the Mac `bundle`)
  equals the seed's version for that component, else the updater would reject the bundle and
  blacklist the release.

- on Mac, the seed's `app` checksum equals the sha256 of `app-macosx-arm64.zip`;
- every sidecar names its own file and carries that file's hash.

What the script does **not** inspect: the DMG's contents, and `seed/app/app.jar` inside the bundle
(CI builds both from the same app zip and signs them in the same job). `--dry-run` skips every
server check (reachability, "already published", "newer than live", the platform guard below), so
run `--check-only` as well (without `--dry-run`) before the real publish. `gh` must be logged in as
a repo member with write access, because only they can see and download a draft release; run it with
a current release of `gh` (developed against 2.x; the minimum version that downloads drafts was not
verified).

`--from-github` refuses any `--server` other than production, and a CI build baked for anything else
fails the endpoint check. A test-container release must be built locally (see Test releases).

| Platform | Artifacts (each with `.sha256`) |
|---|---|
| `windows-x86_64` | `app-windows-x86_64.zip`, `runtime-windows-x86_64.zip`, `ffmpeg-windows-x86_64.zip`, `install-recita-windows-x64.zip`, `manifest-windows-x86_64.json` |
| `macosx-arm64` | `app-macosx-arm64.zip`, `Recita-macosx-arm64.app.zip`, `install-recita-macosx-arm64.dmg`, `manifest-macosx-arm64.json` |

Then one atomic upload: both platforms go into `releases/.incoming-<v>/`, are checksummed there,
and renamed to `<v>/` in one step, so no client ever sees one platform without the other. After
the rename the live endpoint is checked for **each** platform (`/api/version/latest?platform=...`):
release number, every component's checksum and size, the installer's size, and the component
`version` (the Mac `bundle` must be served with the version the manifest declares). If any platform
fails, the whole release is withdrawn (`.failed-<v>-<timestamp>`).

**Which platforms a run covers.** `--from-github` always means both (override with
`--platforms`). A local build produces only the host platform, so `release.sh <v>` and the Gradle
`publishWindowsRelease` handle `windows-x86_64` only; a version published that way has no Mac
files (clients on Mac get an empty component list). Selecting other platforms with a local build
is refused.

**Never silently drop a platform.** The backend picks "latest" from the newest version directory
whatever the platform, and serves the install links (`/version/download/latest/<installer>`) only
from that directory. A Windows-only 1.0.4 after a both-platform 1.0.3 would therefore leave Mac
with an empty component list (no updates) and a 404 on the DMG's `latest` link. Before building or
uploading, the script asks the live server about every known platform and refuses when one that has
components is missing from this run. `--allow-dropping-platform` overrides that, knowingly.

If the ssh connection drops, or the script is interrupted (Ctrl-C, SIGTERM) after the release was
renamed into place but before its live check passed, the script withdraws it again on exit. If it
cannot reach the server to do so it says so: then check `releases/` by hand.

With `--no-build` choose platforms explicitly, e.g.
`--no-build --platforms windows-x86_64,macosx-arm64` for a directory you assembled yourself.

## Running the script directly

`tools/release/release.sh` also runs on its own (Git Bash):

```bash
tools/release/release.sh 1.0.2 --check-only                  # only the server checks
tools/release/release.sh 1.0.2 --dry-run                     # build + local checks, no upload
tools/release/release.sh 1.0.2 --no-build                    # publish an existing build
tools/release/release.sh 1.0.3 --from-github [--dry-run]     # CI draft release, both platforms
tools/release/release.sh 1.0.3 --verify-live --no-build      # only re-run the live-endpoint check
tools/release/release.sh --help
```

Options: `--from-github`, `--platforms a,b`, `--server URL` (default malenia), `--verify-api URL`
(default internal :10001/api), `--host ALIAS` (default `share_web`). Gradle equivalents: `-PserverBaseUrl`, `-PreleaseVerifyApi`,
`-PbashPath` (if Git Bash is not in `C:\Program Files\Git`).

## When it fails

| Message | Meaning / fix |
|---|---|
| `Refusing to publish a build for 'http://…'` | You forgot `-PserverBaseUrl=https://malenia.feld.cvut.cz/koubic`. For a test release, add `-PallowTestPublish=true`. |
| `x.y.z is already published` | Versions are immutable: bump. |
| `x.y.z is not newer than the live release` | Bump above the live version. |
| `cannot read the live release … (HTTP 000)` | Server unreachable: VPN down, or `share_web` is stopped. Nothing was built or uploaded. |
| `live endpoint answered 200 with an unreadable body` | `--verify-api` points at a non-API path (the frontend answers 200 with HTML), or nginx lost its `/api/` block. |
| `build does not match --server/version` | The details are printed above the message. Usually a stale build published with `--no-build`, or an app version newer than the release (`releaseVersion` pinned somewhere). |
| `releaseWindowsX64 must run on Windows` | Wrong host. |
| `nativeCompile` fails, `cl.exe` / MSVC not found | Install the Build Tools (prerequisites). |
| `… withdrawn to …/.failed-x.y.z-…` | Uploaded but the live check failed, so it was hidden again. Look at the check lines above; delete the `.failed-*` directory once understood. |
| Upload hangs | VPN MTU, see prerequisites. |

## Where things live

| Thing | Location |
|---|---|
| Build output | `packaging/build/release/<x.y.z>/` |
| Pipeline script | `tools/release/release.sh` |
| Gradle tasks | `packaging/build.gradle.kts` (`checkReleasePublishable`, `releaseWindowsX64`, `publishWindowsRelease`) |
| Server URL baked into the app | `-PserverBaseUrl` → `app` resource `org/example/app/server.json` → `ServerEndpoints.kt` |
| Updater endpoint in an install | `<install_dir>/updater.properties` |
| Releases on the server | `share_web:/srv/task-protocoller/releases/<x.y.z>/` |
| Backend code | web repo `backend/src/releases/releaseStore.js`, `backend/src/routes/version.js` |
| nginx block | `share_web:/etc/nginx/sites-enabled/task-protocoller`, `location /api/version/download/` |
| Updater log on a client | `<install_dir>/updater.log` |

Linux: `:packaging:releaseLinuxX64` still exists (on a Linux host), but there is no Linux publish
task, and `release.sh` knows only the Windows and macOS platforms (`platform_artifacts` at its top).
