# Releasing a new version

How to release Recita (Windows x64 and macOS arm64) so that every installed client updates itself on
its next start. Background and design: [`docs/SPEC-release-pipeline.md`](../SPEC-release-pipeline.md),
[`updater.md`](updater.md), [`packaging-and-deployment.md`](packaging-and-deployment.md).

**Policy (since 2026-12-05).** Only a GitHub release tagged `v<x.y.z>` **on `master`** and **built by CI**
may be published to `share_web`, the production container every clinic updates from. `release.sh`
uploads only with `--from-github`, and refuses a release or asset that was not created by
`github-actions[bot]`. A local build can be built and checked, never published.

## TL;DR

1. Merge `old_ui` into `master` through a pull request (`gh pr create -B master -H old_ui -t "Release 1.0.3" -b ""`;
   merge it once the required checks and a code-owner review are in).
2. Tag the merge commit on `master` and push the tag:
   `git fetch origin master && git tag -a v1.0.3 origin/master -m "Recita 1.0.3" && git push origin v1.0.3`
3. Wait for the CI `release` job to create the draft GitHub Release `v1.0.3` (both platforms).
4. From a machine with `gh` (authenticated), `ssh share_web` and Python 3:

```bash
tools/release/release.sh 1.0.3 --from-github --dry-run   # download + every local check, uploads nothing
tools/release/release.sh 1.0.3 --check-only              # server checks: not published yet, newer than live
tools/release/release.sh 1.0.3 --from-github             # the real thing
```

The real run ends with `==> published 1.0.3` and marks the GitHub Release published and Latest.
Anything else means nothing was published, or the release was withdrawn again (see
[When it fails](#when-it-fails)).

`./gradlew :packaging:publishWindowsRelease` no longer publishes: it fails immediately and prints
this guidance.

## How it fits together

```
GitHub                                  machine running release.sh      share_web container           clinic PC
------                                  ---------------------------     -------------------------     ---------------
PR old_ui -> master                                                     /srv/task-protocoller/        recita[.exe] / Recita.app
tag v1.0.3 on master                                                      releases/                   GET .../api/version/latest
CI: windows + macos jobs                release.sh 1.0.3 --from-github    1.0.2/  1.0.3/ ...           ?platform=<platform>
CI: release job -> draft release ─────▶ 1. download, check (bot-built)
                                        2. server checks          ssh ─▶ .incoming-1.0.3/ -> 1.0.3/
                                        3. live check  ◀──────────────  GET /api/version/latest
GitHub release marked Latest  ◀───────  4. gh release edit --latest
```

- Clients reach the server as `https://malenia.feld.cvut.cz/koubic`. malenia reverse-proxies that
  path to the `share_web` container (also reachable internally as `http://192.168.122.183:10001`).
  Publishing to `share_web` therefore publishes to every clinic.
- The backend reads the releases directory on every request. No restart, no database.
- A release is, per platform, components plus an install bundle (file lists under
  [CI draft releases](#ci-draft-releases)). Clients download only the components whose checksum (Mac
  `bundle`: version) changed. An app-only release costs them about 80 MB.

## Prerequisites

CI builds, so no JDK, MSVC or Windows host is needed to publish. On the machine that runs
`release.sh --from-github`:

| What | Check |
|---|---|
| `gh` CLI, authenticated as a repo member with write access (only they can see and download a draft release) | `gh auth status` |
| `bash`, `ssh`, `scp`, `sha256sum`, `curl` (Git Bash on Windows works) | `bash --version` |
| Python 3 on `PATH` (release.sh uses it to read JSON and zips) | `python3 --version` |
| `ssh share_web` works without a password prompt (`~/.ssh/config` alias, root key) | `ssh -o BatchMode=yes share_web true` |
| VPN MTU 1400 (larger MTU makes big uploads hang) | see the web repo's `docs/container_deployment.md` |

To open the PR and push the tag you also need push rights on the repository. `master` requires the
checks `only-from-old_ui`, `meta`, `windows`, `macos` and a code-owner review (see
`.github/CODEOWNERS`); admins may bypass.

Building a release locally (to check it with `--dry-run`) additionally needs a Windows x64 host with
the VS 2022 Build Tools C++ workload. That is not needed to publish.

## Releasing step by step

### 1. Pick the version

- See what is live: `curl -s 'http://192.168.122.183:10001/api/version/latest?platform=windows-x86_64'`
  (or the malenia URL from a network that reaches it), and the same with `platform=macosx-arm64`.
- The new version must be plain `x.y.z` and **strictly newer** than the live one. Clients ignore
  anything else, and the pipeline refuses it.
- CI derives the version from the tag (`v<x.y.z>` -> `-PappVersion=<x.y.z>`), so app version and
  release version are the same. A runtime- or ffmpeg-only release with a separate `-PreleaseVersion`
  is therefore not available through CI.
- Never set `releaseVersion` in `gradle.properties`. A pinned value silently overrides every
  `-PappVersion` (it once published app 1.0.1 as release 1.0.0).
- Published versions are immutable. To ship a fix, bump again.

### 2. Make sure the code is what you want to ship

- Everything to ship is committed and pushed on `old_ui` (`master` accepts changes only from there).
- CI runs the tests on every `old_ui` and `master` push; run them locally first if you like:
  `./gradlew :app:test :updater:test :shared:test`.

### 3. Merge to master and tag

- Open the PR and merge it with a merge commit (so `master` keeps the `old_ui` history):
  `gh pr create -B master -H old_ui -t "Release X.Y.Z" -b ""`, then `gh pr merge --merge`. Branch
  protection requires `only-from-old_ui`, `meta`, `windows`, `macos` and a code-owner review.
- Tag the merge commit and push the tag:
  `git fetch origin master && git tag -a vX.Y.Z origin/master -m "Recita X.Y.Z" && git push origin vX.Y.Z`.
- CI refuses a tag that is not on `master` (the `meta` job), and so does `release.sh --from-github`.

### 4. Wait for the CI draft release

The tag push starts `.github/workflows/release.yml`: the `windows` and `macos` jobs build and test,
then the `release` job creates the **draft** GitHub Release `vX.Y.Z` with every file
([details](#ci-draft-releases)). Check it with `gh release view vX.Y.Z` (a draft is visible only to
repo members).

### 5. Check, then publish

```bash
tools/release/release.sh X.Y.Z --from-github --dry-run   # download + every local check, uploads nothing
tools/release/release.sh X.Y.Z --check-only              # server checks (--dry-run skips them)
tools/release/release.sh X.Y.Z --from-github             # the real thing
```

The real run, in order ([checks in detail](#publishing-a-ci-release-both-platforms)):

1. refuses unless the tag is on `master` and the GitHub release and every asset were created by
   `github-actions[bot]`;
2. downloads the release into `packaging/build/release/X.Y.Z/` (wiped first) and runs the local
   checks for both platforms;
3. runs the server checks: reachable, not published yet, newer than live, no platform dropped;
4. lets the server download the files from GitHub into `releases/.incoming-X.Y.Z/` (invisible to clients;
   see "How the files reach the server"), verifies the checksums on the server,
   then renames the directory to `X.Y.Z/`. This is the moment the release goes live;
5. checks the live endpoint for each platform; if that fails, it **withdraws** the release by renaming
   it to `.failed-X.Y.Z-<timestamp>`;
6. marks the GitHub Release published and Latest (`gh release edit vX.Y.Z --draft=false --latest`).

Expected tail:

```
==> checking the live endpoint (http://192.168.122.183:10001/api)
release 1.0.2
  app: ok  .../api/version/download/1.0.2/app-windows-x86_64.zip  79775494 bytes
  ...
==> published 1.0.2
```

### 6. Check through malenia

The machine that runs the script may not reach malenia, so the pipeline verifies through the internal
address. From a network that reaches malenia, run:

```bash
curl 'https://malenia.feld.cvut.cz/koubic/api/version/latest?platform=windows-x86_64'
curl 'https://malenia.feld.cvut.cz/koubic/api/version/latest?platform=macosx-arm64'
```

Each must show the new `release`. `url` values are relative (`download/<v>/app-<platform>.zip`). That is
intended: the updater resolves them against its endpoint.

### 7. What happens on clinic PCs

Each install updates itself the next time someone starts it through `recita.exe` (Windows) or
`Recita.app` (Mac). It downloads the changed components, swaps them in with rollback, and starts the
app. The window title shows the new version (`Recita (v1.0.2)`). If the new app does not start, the next
run restores the previous version and skips that release until a newer one appears.

**`recita.exe` itself is never updated** (it is not a component). Updater changes reach clinics
only through a fresh install bundle (next step).

### 8. New installs

Hand out the installer from the release: `install-recita-windows-x64.zip` or
`install-recita-macosx-arm64.dmg` (from the GitHub release, or from
`https://malenia.feld.cvut.cz/koubic/api/version/download/<x.y.z>/<file>`).

1. Windows: unzip it into a folder the user can write to (the app keeps `data/` next to itself; not
   `Program Files`), and start `recita.exe` (pin a shortcut to it, not to the jar). The first start may
   show a SmartScreen warning: the binaries are not signed yet.
2. Mac: drag Recita to Applications. Without signing secrets the build is ad-hoc signed: confirm
   "Open Anyway" once.

## Checking a local build

A local build can never be uploaded, but it can be built and checked:

```bash
./gradlew -PappVersion=1.0.2 :packaging:releaseWindowsX64      # Windows host only
tools/release/release.sh 1.0.2 --dry-run                       # build + local checks, no upload
```

To try the update flow end to end, publish with `tools/release/publish.sh` to a **mock** server
(`SSH_HOST`/`SSH_PORT`, see [`tools/mock-server/README.md`](../../tools/mock-server/README.md)). It
refuses `share_web` (192.168.122.183 / `share_web`).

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
- A push to `old_ui` builds, tests, and replaces the rolling **`latest-build`** pre-release. Its version is the highest `v*` tag so far, or `1.0.0` before the first tag. That number is never above the next release, so an install from `latest-build` still updates to the next real release. `release.sh` never uses it.
- A push to `master` builds and tests only.
- `master` accepts changes only through a pull request from `old_ui` (`.github/workflows/master-guard.yml`, check `only-from-old_ui`), plus the `meta`, `windows` and `macos` checks and a code-owner review; admins may bypass.
- The GitHub Release stays a draft until `release.sh X.Y.Z --from-github` has published it to share_web and the live check passed. Then the script marks it published and Latest.

Tag builds (`vX.Y.Z`) are built by the CI workflow (`.github/workflows/release.yml`): the `windows`
job builds the Windows files, and the `macos` job (Apple Silicon runner) builds the macOS
files:

| File | What it is |
|---|---|
| `app-windows-x86_64.zip`, `runtime-windows-x86_64.zip`, `ffmpeg-windows-x86_64.zip` | components `app`, `runtime`, `ffmpeg` |
| `install-recita-windows-x64.zip` | first install on Windows |
| `manifest-windows-x86_64.json` | the Windows manifest |

macOS:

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

The CI runners cannot reach share_web, so the upload is a manual step, from a machine that has `gh`
(logged in, repo member), `ssh share_web` and Python 3 (Git Bash on Windows works). It is the only way
to publish:

```bash
tools/release/release.sh 1.0.3 --from-github --dry-run   # download + every check, uploads nothing
tools/release/release.sh 1.0.3 --from-github             # the real thing
```

`--from-github` first requires that tag `v1.0.3` is on `master` and that the GitHub release and every
asset were authored/uploaded by `github-actions[bot]`. Then it runs `gh release download v1.0.3` (the draft is fine) into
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
fails the endpoint check. A test-container release cannot be made this way; use a mock server
(see [Checking a local build](#checking-a-local-build)).

| Platform | Artifacts (each with `.sha256`) |
|---|---|
| `windows-x86_64` | `app-windows-x86_64.zip`, `runtime-windows-x86_64.zip`, `ffmpeg-windows-x86_64.zip`, `install-recita-windows-x64.zip`, `manifest-windows-x86_64.json` |
| `macosx-arm64` | `app-macosx-arm64.zip`, `Recita-macosx-arm64.app.zip`, `install-recita-macosx-arm64.dmg`, `manifest-macosx-arm64.json` |

**How the files reach the server.** The server downloads them from GitHub itself (about 20 s for a
release, instead of minutes over a home connection). For each file `release.sh` asks GitHub for a
temporary link, which also works for a draft, and hands it to the server; no GitHub login is ever
sent there. The `.sha256` files come from this machine, after the local checks, so a file that differs
from the checked one is refused. Files the server cannot download are uploaded from here;
`--upload-from-here` does that for all of them.

Then one atomic publish: both platforms go into `releases/.incoming-<v>/`, are checksummed there,
and renamed to `<v>/` in one step, so no client ever sees one platform without the other. After
the rename the live endpoint is checked for **each** platform (`/api/version/latest?platform=...`):
release number, every component's checksum and size, the installer's size, and the component
`version` (the Mac `bundle` must be served with the version the manifest declares). If any platform
fails, the whole release is withdrawn (`.failed-<v>-<timestamp>`).

**Which platforms a run covers.** `--from-github` always means both (override with
`--platforms`). A local build produces only the host platform, so a local `--dry-run` checks
`windows-x86_64` only; selecting other platforms with a local build is refused.

**Never silently drop a platform.** The backend picks "latest" from the newest version directory
whatever the platform, and serves the install links (`/version/download/latest/<installer>`) only
from that directory. A Windows-only 1.0.4 after a both-platform 1.0.3 would therefore leave Mac
with an empty component list (no updates) and a 404 on the DMG's `latest` link. Before building or
uploading, the script asks the live server about every known platform and refuses when one that has
components is missing from this run. `--allow-dropping-platform` overrides that, knowingly.

If the ssh connection drops, or the script is interrupted (Ctrl-C, SIGTERM) after the release was
renamed into place but before its live check passed, the script withdraws it again on exit. If it
cannot reach the server to do so it says so: then check `releases/` by hand.

With `--no-build` (checks only, with `--dry-run`) choose platforms explicitly, e.g.
`--no-build --dry-run --platforms windows-x86_64,macosx-arm64` for a directory you assembled yourself.

## Running the script directly

```bash
tools/release/release.sh 1.0.3 --from-github [--dry-run]     # the only path that uploads
tools/release/release.sh 1.0.2 --check-only                  # only the server checks
tools/release/release.sh 1.0.2 --dry-run                     # local build + local checks, no upload
tools/release/release.sh 1.0.2 --no-build --dry-run          # check an existing build directory
tools/release/release.sh 1.0.3 --verify-live --no-build      # only re-run the live-endpoint check
tools/release/release.sh --help
```

Without `--from-github` and without one of `--dry-run`, `--check-only`, `--verify-live`, the script
refuses with `only GitHub releases tagged on master are published to share_web`.

Options: `--from-github`, `--platforms a,b`, `--server URL` (default malenia; `--from-github` accepts
only that), `--verify-api URL` (default internal :10001/api), `--host ALIAS` (default `share_web`),
`--allow-dropping-platform`. Gradle equivalents for a local check build: `-PserverBaseUrl`,
`-PreleaseVerifyApi`, `-PbashPath` (if Git Bash is not in `C:\Program Files\Git`).

## When it fails

| Message | Meaning / fix |
|---|---|
| `only GitHub releases tagged on master are published to share_web` | You ran a local build without `--from-github`. Tag on master, let CI build, run `release.sh <v> --from-github`. |
| `Local builds are no longer published` (Gradle `publishWindowsRelease`) | Same policy; the task only prints the way. |
| `no GitHub release v<x.y.z>` | CI has not created the draft yet (check the `release` job), or the tag was not pushed. |
| `created by … not by CI (github-actions[bot])` / `assets uploaded by …` | The release or an asset was made by hand. Delete it (`gh release delete vX.Y.Z`), and let CI recreate it from the tag. |
| tag not on master | The tag points at a commit outside `master`. Delete it and tag the merge commit on `master`. |
| `--from-github publishes to production only` | Do not pass `--server` with `--from-github`. |
| `x.y.z is already published` | Versions are immutable: bump. |
| `x.y.z is not newer than the live release` | Bump above the live version. |
| `cannot read the live release … (HTTP 000)` | Server unreachable: VPN down, or `share_web` is stopped. Nothing was built or uploaded. |
| `live endpoint answered 200 with an unreadable body` | `--verify-api` points at a non-API path (the frontend answers 200 with HTML), or nginx lost its `/api/` block. |
| `build does not match --server/version` | The details are printed above the message. Usually a stale build published with `--no-build`, or an app version newer than the release (`releaseVersion` pinned somewhere). |
| `releaseWindowsX64 must run on Windows` | Wrong host for a local check build. |
| `nativeCompile` fails, `cl.exe` / MSVC not found | Local check build only: install the VS 2022 Build Tools C++ workload. |
| `… withdrawn to …/.failed-x.y.z-…` | Uploaded but the live check failed, so it was hidden again. Look at the check lines above; delete the `.failed-*` directory once understood. |
| `the server could not download it, uploading from here` | Not an error: the server could not reach GitHub for that file, so it is uploaded from this machine, only slower. |
| Upload hangs | VPN MTU, see prerequisites. |
| GitHub release is still a draft after `==> published` | The script printed a WARNING that marking it failed; run `gh release edit vX.Y.Z --draft=false --latest`. |

## Where things live

| Thing | Location |
|---|---|
| Build output / downloaded CI release | `packaging/build/release/<x.y.z>/` |
| Pipeline script | `tools/release/release.sh` |
| CI workflow | `.github/workflows/release.yml` (`meta`, `windows`, `macos`, `release`, `latest-build`) |
| Gradle tasks | `packaging/build.gradle.kts` (`checkReleasePublishable`, `releaseWindowsX64`; `publishWindowsRelease` only fails with guidance) |
| Server URL baked into the app | `-PserverBaseUrl` → `app` resource `org/example/app/server.json` → `ServerEndpoints.kt` |
| Updater endpoint in an install | `<install_dir>/updater.properties` |
| Releases on the server | `share_web:/srv/task-protocoller/releases/<x.y.z>/` |
| Backend code | web repo `backend/src/releases/releaseStore.js`, `backend/src/routes/version.js` |
| nginx block | `share_web:/etc/nginx/sites-enabled/task-protocoller`, `location /api/version/download/` |
| Updater log on a client | `<install_dir>/updater.log` |

Linux: `:packaging:releaseLinuxX64` still exists (on a Linux host), but there is no Linux publish
task, and `release.sh` knows only the Windows and macOS platforms (`platform_artifacts` at its top).
