#!/usr/bin/env bash
# Publish a Recita release (Windows x64 and/or macOS arm64) to the web backend in share_web and check
# that the live version endpoint serves it. Spec: docs/SPEC-release-pipeline.md.
#
#   tools/release/release.sh 1.0.3 --from-github          # both platforms, from the CI draft release
#   tools/release/release.sh 1.0.3 --from-github --dry-run   # download + every local check, no upload
#   tools/release/release.sh 1.0.1 --dry-run              # check a local Windows build, no upload
#
# ONLY GITHUB MASTER RELEASES ARE PUBLISHED. share_web is the production container every clinic
# updates from, so the one path that uploads is --from-github: a v<x.y.z> tag on master, built by
# CI (the release job in .github/workflows/release.yml) into a draft GitHub Release whose assets were
# all uploaded by github-actions[bot]. A local build can still be built and checked (--dry-run,
# --check-only, --verify-live) but never uploaded. This guards the script; the server itself does
# not know where a file came from.
#
# Platforms (a release is a set of per-platform artifacts in one version directory):
#   windows-x86_64   app, runtime, ffmpeg components + install-recita-windows-x64.zip
#   macosx-arm64     app, bundle (target @bundle) components + install-recita-macosx-arm64.dmg
#   --from-github    default: BOTH platforms, all of them must be present and valid.
#   local build      builds only the host platform (Windows); only windows-x86_64 is checked (--dry-run).
#   --no-build       default: windows-x86_64 only; pick others explicitly with --platforms.
#
# Options:
#   --from-github      gh release download v<version> (a draft is fine) into
#                      packaging/build/release/<version>/ (wiped first), then behave like --no-build.
#                      Refuses anything but the production server and a production-baked build.
#   --platforms LIST   comma separated subset, e.g. windows-x86_64,macosx-arm64
#   --server URL       serverBaseUrl baked into the app and the updater (no /api)
#                      default: https://malenia.feld.cvut.cz/koubic
#   --verify-api URL   API base used for the post-publish check. Default: the internal
#                      http://192.168.122.183:10001/api, because malenia's HTTPS address is not
#                      reachable from the build machine. Both reach the same backend.
#   --host ALIAS       ssh alias of the server (default: share_web)
#   --upload-from-here send the files over this machine's own connection instead of letting the
#                      server download them from GitHub
#   --no-build         check what is already in packaging/build/release/<version>/ (with --dry-run)
#   --dry-run          run every local check (and the download), upload nothing
#   --check-only       only the server checks (not yet published, newer than live); no build
#   --allow-dropping-platform
#                      publish even though the live server serves a platform this run does not
#                      include (that platform's updates and installer link then break)
#   --verify-live      only the live-endpoint check of an existing build dir (no ssh, no upload)
#
# Release flow (docs/dev/releasing.md): merge old_ui into master, tag v<x.y.z> on master and push the
# tag, wait for CI's draft release, then run: tools/release/release.sh <x.y.z> --from-github
#
# The server downloads the files from GitHub itself (its connection is much faster than an upload from
# here), through temporary links that this machine requests: no GitHub login ever reaches the server.
# It checks them against the .sha256 files sent from here, which were checked locally. A file the
# server cannot download is uploaded from here instead.
#
# Publishing is atomic: files of ALL selected platforms go to <releases>/.incoming-<v>/, are verified
# there, and only then renamed to <releases>/<v>/. The backend ignores names that are not plain x.y.z,
# so clients never see a half-uploaded release. A published version is never overwritten: bump the
# version instead. If the live check of any platform fails, the release is withdrawn again.
set -euo pipefail

PROD_SERVER="https://malenia.feld.cvut.cz/koubic"
SERVER="$PROD_SERVER"
VERIFY_API="http://192.168.122.183:10001/api"
HOST="share_web"
GH_REPO_PIN="t0mka14/NewShare"   # pinned: a fork's master, Actions and releases must never count as ours
RELEASES_DIR="${RECITA_RELEASE_SH_TEST_RELEASES_DIR:-/srv/task-protocoller/releases}"   # override for the script's local tests only
ALL_PLATFORMS=(windows-x86_64 macosx-arm64)
PLATFORMS=()
BUILD=1
FROM_GITHUB=0
DRY_RUN=0
CHECK_ONLY=0
VERIFY_LIVE=0
ALLOW_DROP=0
UPLOAD_FROM_HERE=0
LIVE_PENDING=0   # 1 from the moment the release is renamed into place until its live check passed

die() { echo "release: $*" >&2; exit 1; }
step() { echo; echo "==> $*"; }

# Probe by running it: on Windows a Microsoft Store python3 stub can sit on PATH and fail.
PY=""
for cand in python3 python; do
  if command -v "$cand" >/dev/null 2>&1 && "$cand" -c 'import sys; sys.exit(sys.version_info[0] != 3)' >/dev/null 2>&1; then
    PY="$cand"; break
  fi
done
[[ -n "$PY" ]] || die "python 3 is required"

# Exactly what a release consists of, per platform. Only these are uploaded, so a stale file left in
# the build directory (say an install-*.tar.gz from another host) can never become downloadable.
# Names are what :packaging produces (releaseWindowsX64 / releaseMacosArm64), every one with a
# .sha256 sidecar.
platform_artifacts() {
  case "$1" in
    windows-x86_64) echo "app-$1.zip runtime-$1.zip ffmpeg-$1.zip install-recita-windows-x64.zip manifest-$1.json" ;;
    macosx-arm64) echo "app-$1.zip Recita-$1.app.zip install-recita-$1.dmg manifest-$1.json" ;;
    *) die "unknown platform $1" ;;
  esac
}
# The installer clinics are handed (not a component; checked on the live server by size).
platform_installer() {
  case "$1" in
    windows-x86_64) echo "install-recita-windows-x64.zip" ;;
    macosx-arm64) echo "install-recita-$1.dmg" ;;
  esac
}
# The zip that carries the baked updater.properties and the seed installed.json.
platform_bundle_zip() {
  case "$1" in
    windows-x86_64) echo "install-recita-windows-x64.zip" ;;
    macosx-arm64) echo "Recita-$1.app.zip" ;;
  esac
}

version=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --server) SERVER="${2:?--server needs a URL}"; shift 2 ;;
    --verify-api) VERIFY_API="${2:?--verify-api needs a URL}"; shift 2 ;;
    --host) HOST="${2:?--host needs an ssh alias}"; shift 2 ;;
    --platforms) IFS=',' read -r -a PLATFORMS <<<"${2:?--platforms needs a list}"; shift 2 ;;
    --from-github) FROM_GITHUB=1; shift ;;
    --upload-from-here) UPLOAD_FROM_HERE=1; shift ;;
    --no-build) BUILD=0; shift ;;
    --dry-run) DRY_RUN=1; shift ;;
    --check-only) CHECK_ONLY=1; shift ;;
    --verify-live) VERIFY_LIVE=1; shift ;;
    --allow-dropping-platform) ALLOW_DROP=1; shift ;;
    -h|--help) sed -n '2,/^# version instead/p' "$0"; exit 0 ;;
    -*) die "unknown option $1" ;;
    *) [[ -z "$version" ]] || die "only one version allowed"; version="$1"; shift ;;
  esac
done
[[ -n "$version" ]] || die "usage: release.sh <x.y.z> [--from-github] [--platforms LIST] [--server URL] [--no-build] [--dry-run]"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "version must be plain x.y.z (AppVersion.parse rejects anything else)"
SERVER="${SERVER%/}"
VERIFY_API="${VERIFY_API%/}"
[[ "$SERVER" =~ ^https?:// ]] || die "--server must start with http:// or https://"

[[ $VERIFY_LIVE -eq 0 ]] || BUILD=0
# The production rule (see the header): anything that would upload must come from GitHub.
if [[ $FROM_GITHUB -eq 0 && $DRY_RUN -eq 0 && $CHECK_ONLY -eq 0 && $VERIFY_LIVE -eq 0 ]]; then
  die "only GitHub releases tagged on master are published to $HOST. Tag v$version on master, let CI build the draft release, then run: release.sh $version --from-github (add --dry-run to only check a local build)"
fi
if [[ $FROM_GITHUB -eq 1 ]]; then
  BUILD=0
  [[ ${#PLATFORMS[@]} -gt 0 ]] || PLATFORMS=("${ALL_PLATFORMS[@]}")
  # A CI build is baked for whatever server CI was given; only the production one may reach clients
  # through this path. A test build can only be checked locally (--dry-run), never published.
  [[ "$SERVER" == "$PROD_SERVER" ]] || die "--from-github publishes to production only; refusing --server $SERVER"
fi
[[ ${#PLATFORMS[@]} -gt 0 ]] || PLATFORMS=(windows-x86_64)
for p in "${PLATFORMS[@]}"; do
  case " ${ALL_PLATFORMS[*]} " in *" $p "*) ;; *) die "unknown platform '$p' (known: ${ALL_PLATFORMS[*]})" ;; esac
done
if [[ $BUILD -eq 1 && "${PLATFORMS[*]}" != "windows-x86_64" ]]; then
  die "a local build only produces windows-x86_64; use --from-github (or --no-build) for ${PLATFORMS[*]}"
fi

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
out="$root/packaging/build/release/$version"
ssh_cmd=(ssh -o BatchMode=yes -o ServerAliveInterval=10 "$HOST")
tmp_body="$(mktemp)"
asset_ids="$(mktemp)"   # "id  name" of every checked GitHub asset
# Runs on every exit. If the release went live and its live check never finished (dropped ssh,
# Ctrl-C, SIGTERM), take it out of sight again rather than leaving clients an unchecked release.
cleanup() {
  rm -f "$tmp_body" "$asset_ids"
  if [[ ${LIVE_PENDING:-0} -eq 1 ]]; then
    LIVE_PENDING=0
    echo "release: interrupted before the live check finished; withdrawing $version" >&2
    park || echo "release: withdrawing FAILED: remove $RELEASES_DIR/$version by hand" >&2
  fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Prints a temporary download link (valid for minutes, needs no login) for a GitHub release asset,
# also one of a draft. The login goes to curl on stdin, so it never shows up in a process list.
github_link() {
  local token link
  token=$(gh auth token) || return 1
  link=$(printf 'header = "Authorization: Bearer %s"\n' "$token" \
    | curl -K - -sS --max-time 30 -o /dev/null -w '%{redirect_url}' -H "Accept: application/octet-stream" \
        "https://api.github.com/repos/$GH_REPO_PIN/releases/assets/$1") || return 1
  # Only a plain GitHub download address may go into the server's curl config.
  [[ "$link" =~ ^https://[a-z0-9.-]+\.githubusercontent\.com/[^[:space:]\"\\]+$ ]] || return 1
  printf '%s' "$link"
}
# fetch_on_server <asset id> <server dir> <file name>: the server downloads the asset itself.
fetch_on_server() {
  local link
  link=$(github_link "$1") || { echo "release: no download link for $3" >&2; return 1; }
  printf 'url = "%s"\n' "$link" | "${ssh_cmd[@]}" "cd '$2' && curl -K - -fsS --proto =https --retry 2 \
    --connect-timeout 15 --speed-limit 100000 --speed-time 30 -o '$3'"
}
# transfer <server dir> <asset list: "id  name" lines> <local files...>
# Checksum files always come from here: they are what the server checks its downloads against.
transfer() {
  local dir="$1" ids="$2" f name id sums=(); shift 2
  if [[ $UPLOAD_FROM_HERE -eq 1 ]]; then scp -o BatchMode=yes -q "$@" "$HOST:$dir/"; return; fi
  for f in "$@"; do [[ "$f" != *.sha256 ]] || sums+=("$f"); done
  scp -o BatchMode=yes -q "${sums[@]}" "$HOST:$dir/" || return 1
  for f in "$@"; do
    [[ "$f" != *.sha256 ]] || continue
    name="${f##*/}"
    id=$(awk -v n="$name" '$2 == n { print $1 }' "$ids")
    if [[ "$id" =~ ^[0-9]+$ ]] && fetch_on_server "$id" "$dir" "$name"; then
      echo "  $name: downloaded by the server"
    else
      echo "  $name: the server could not download it, uploading from here"
      scp -o BatchMode=yes -q "$f" "$HOST:$dir/" || return 1
    fi
  done
}

# Numeric x.y.z comparison: prints -1, 0 or 1.
vcmp() { "$PY" -c 'import sys; a,b=(tuple(map(int,v.split("."))) for v in sys.argv[1:3]); print((a>b)-(a<b))' "$1" "$2"; }

# sha256 sidecars are in sha256sum format; macOS has only shasum.
sha_check() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum -c --quiet "$@"; else shasum -a 256 -c --quiet "$@"; fi
}

# The live endpoint check for one platform: release number, every component (checksum, size, and
# the declared `version` when the manifest has one), and the installer. Exit 1 on any problem.
live_check() {
  local platform="$1"
  "$PY" -I - "$VERIFY_API" "$platform" "$version" "$out" "$(platform_installer "$platform")" <<'EOF'
import json, os, sys, urllib.error, urllib.parse, urllib.request
api, platform, version, out, installer = sys.argv[1:6]
endpoint = f"{api}/version/latest"

def size(url):
    """Content-Length by HEAD; a server without HEAD (the mock server) is asked with GET instead."""
    try:
        r = urllib.request.urlopen(urllib.request.Request(url, method="HEAD"), timeout=30)
    except urllib.error.HTTPError as e:
        if e.code not in (405, 501): raise
        r = urllib.request.urlopen(url, timeout=30)
    with r:
        return int(r.headers["Content-Length"])

with urllib.request.urlopen(f"{endpoint}?platform={platform}", timeout=30) as r:
    body = json.load(r)
manifest = json.load(open(f"{out}/manifest-{platform}.json"))
ok = body.get("release") == version
print(f"[{platform}] release {body.get('release')}")
served = {c["id"]: c for c in body.get("components", [])}
for comp in manifest["components"]:
    cid, artifact = comp["id"], comp["artifact"]
    c = served.get(cid)
    local = open(f"{out}/{artifact}.sha256").read().split()[0].lower()
    if c is None:
        print(f"  {cid}: MISSING from the response"); ok = False; continue
    url = urllib.parse.urljoin(endpoint, c["url"])  # the updater resolves it the same way
    length = size(url)
    good = c["checksum"] == local and length == os.path.getsize(f"{out}/{artifact}")
    # A manifest `version` is the component's identity (the updater compares it, not the checksum):
    # a server that drops or alters it would make clients re-download or never update.
    if "version" in comp and c.get("version") != comp["version"]:
        print(f"  {cid}: served version {c.get('version')!r} != manifest {comp['version']!r}")
        good = False
    ok &= good
    print(f"  {cid}: {'ok' if good else 'MISMATCH'}  {url}  {length} bytes")
# The installer is not a component, but it is what clinics are handed: check it too.
url = urllib.parse.urljoin(endpoint, f"download/{version}/{installer}")
good = size(url) == os.path.getsize(f"{out}/{installer}")
ok &= good
print(f"  {installer}: {'ok' if good else 'MISMATCH'}  {url}")
sys.exit(0 if ok else 1)
EOF
}

# Local checks of one platform's files in $out. Dies (details on stderr) on any problem.
check_platform() {
  local platform="$1" f
  local artifacts; read -r -a artifacts <<<"$(platform_artifacts "$platform")"
  for f in "${artifacts[@]}"; do
    [[ -f "$out/$f" && -f "$out/$f.sha256" ]] || die "[$platform] missing $f or its .sha256"
  done
  (cd "$out" && for f in "${artifacts[@]}"; do sha_check "$f.sha256" || exit 1; done) \
    || die "[$platform] local checksums do not match"
  # The server URL is baked in at build time, so a test build must never be published by mistake;
  # the manifest, the seed ledger and the app version must also agree with the release version.
  "$PY" -I - "$out" "$SERVER" "$version" "$platform" "$(platform_bundle_zip "$platform")" "${artifacts[@]}" <<'EOF' \
    || die "[$platform] build does not match --server/version (rebuild, or fix the CI release)"
import hashlib, io, json, sys, zipfile
out, server, version, platform, bundle, *artifacts = sys.argv[1:]
problems = []
key = lambda v: tuple(int(p) for p in v.split("."))

def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()

# Manifest: valid, for this release and platform, every component artifact present with a matching sidecar.
manifest = json.load(open(f"{out}/manifest-{platform}.json"))
if manifest.get("version") != 1: problems.append(f"manifest version is {manifest.get('version')}")
if manifest.get("release") != version: problems.append(f"manifest release is {manifest.get('release')}")
if manifest.get("platform") != platform: problems.append(f"manifest platform is {manifest.get('platform')}")
components = manifest.get("components") or []
if not components: problems.append("manifest has no components")
for c in components:
    art = c.get("artifact")
    if art not in artifacts:
        problems.append(f"manifest component {c.get('id')} names {art}, not one of this platform's artifacts"); continue
# Every artifact's sidecar must be about THAT file: its hash is the file's, and it names the file.
for art in artifacts:
    toks = open(f"{out}/{art}.sha256").read().split()
    if len(toks) != 2 or toks[1].lstrip("*") != art:
        problems.append(f"{art}.sha256 names {toks[1:] or 'nothing'}, not {art}")
    if not toks or toks[0].lower() != sha256(f"{out}/{art}"):
        problems.append(f"{art} does not match its .sha256")
ids = {c.get("id") for c in components}
want = {"windows-x86_64": {"app", "runtime", "ffmpeg"}, "macosx-arm64": {"app", "bundle"}}[platform]
if ids != want: problems.append(f"manifest components are {sorted(ids)}, expected {sorted(want)}")

with zipfile.ZipFile(f"{out}/{bundle}") as z:
    if platform == "windows-x86_64":
        props_name, seed_name = "updater.properties", "installed.json"
    else:
        props_name = "Recita.app/Contents/Resources/updater.properties"
        seed_name = "Recita.app/Contents/Resources/seed/installed.json"
    props = z.read(props_name).decode()
    seed = json.loads(z.read(seed_name))
endpoint = next((l.split("=", 1)[1].strip() for l in props.splitlines() if l.startswith("endpoint=")), None)
with zipfile.ZipFile(f"{out}/app-{platform}.zip") as z:
    with zipfile.ZipFile(io.BytesIO(z.read("app.jar"))) as jar:
        baked = json.loads(jar.read("org/example/app/server.json"))["serverBaseUrl"]
    app_version = json.loads(z.read("version.json"))["appVersion"]
if endpoint != f"{server}/api/version/latest": problems.append(f"updater endpoint is {endpoint}")
if baked != server: problems.append(f"app.jar serverBaseUrl is {baked}")
# app_version may lag the release on a runtime- or natives-only release (releaseVersion bumped
# alone), but it can never be ahead of it: that means the release version was not bumped.
if key(app_version) > key(version):
    problems.append(f"app version {app_version} is newer than release {version} (releaseVersion not bumped?)")
if seed.get("release") != version: problems.append(f"seed installed.json release is {seed.get('release')}")
seeded = seed.get("components") or {}
# A component `version` in the manifest must equal the one the bundle's seed ledger claims, or the
# updater rejects the bundle and blacklists the release.
for c in components:
    if "version" in c:
        got = (seeded.get(c["id"]) or {}).get("version")
        if got != c["version"]:
            problems.append(f"seed installed.json {c['id']} version is {got}, manifest says {c['version']}")
if platform == "macosx-arm64":
    app_zip = next((c.get("artifact") for c in components if c.get("id") == "app"), None)
    if app_zip in artifacts and (seeded.get("app") or {}).get("checksum") != sha256(f"{out}/{app_zip}"):
        problems.append("seed installed.json app checksum is not the sha256 of the app zip")
for p in problems: print("  " + p, file=sys.stderr)
print(f"[{platform}] updater endpoint {endpoint}\n  app serverBaseUrl {baked}\n  app version {app_version}")
sys.exit(1 if problems else 0)
EOF
}

step "release $version for ${PLATFORMS[*]}, server $SERVER"

if [[ $VERIFY_LIVE -eq 1 ]]; then
  [[ -d "$out" ]] || die "no build output at $out"
  step "checking the live endpoint ($VERIFY_API)"
  for p in "${PLATFORMS[@]}"; do live_check "$p" || die "[$p] the live endpoint does not serve $version correctly"; done
  exit 0
fi

if [[ $DRY_RUN -eq 0 ]]; then
  step "checking the server before building"
  "${ssh_cmd[@]}" "test -d '$RELEASES_DIR'" || die "$HOST:$RELEASES_DIR does not exist (see the web repo's docs/container_deployment.md)"
  if "${ssh_cmd[@]}" "test -e '$RELEASES_DIR/$version'"; then
    die "$version is already published on $HOST; releases are immutable, bump the version"
  fi
  for p in "${PLATFORMS[@]}"; do
    # Only a 404 means "nothing published yet". Any other failure must stop the run: otherwise a
    # server hiccup would silently skip the "newer than live" guard.
    code=$(curl -s -m 20 -o "$tmp_body" -w '%{http_code}' "$VERIFY_API/version/latest?platform=$p") || code=000
    case "$code" in
      200) live=$("$PY" -c 'import sys,json; print(json.load(open(sys.argv[1]))["release"])' "$tmp_body") \
             || die "live endpoint answered 200 with an unreadable body" ;;
      404) live="" ;;
      *) die "cannot read the live release from $VERIFY_API (HTTP $code); refusing to guess" ;;
    esac
    if [[ -n "$live" && "$(vcmp "$version" "$live")" != "1" ]]; then
      die "$version is not newer than the live release $live; clients would ignore it"
    fi
    echo "[$p] live release: ${live:-none}"
  done
  # latestRelease() and the install-bundle links follow the NEWEST version directory whatever the
  # platform, so a release without platform X leaves X with no components and no installer link.
  for p in "${ALL_PLATFORMS[@]}"; do
    case " ${PLATFORMS[*]} " in *" $p "*) continue ;; esac
    code=$(curl -s -m 20 -o "$tmp_body" -w '%{http_code}' "$VERIFY_API/version/latest?platform=$p") || code=000
    case "$code" in
      404) continue ;;
      200) n=$("$PY" -c 'import sys,json; print(len(json.load(open(sys.argv[1])).get("components", [])))' "$tmp_body") \
             || die "live endpoint answered 200 with an unreadable body" ;;
      *) die "cannot read the live release for $p from $VERIFY_API (HTTP $code); refusing to guess" ;;
    esac
    if [[ "$n" != "0" && $ALLOW_DROP -eq 0 ]]; then
      die "the live server serves $p but this run does not include it: publishing $version would leave $p without updates and without an installer link. Include it (--platforms / --from-github) or pass --allow-dropping-platform"
    fi
  done
fi
if [[ $CHECK_ONLY -eq 1 ]]; then
  [[ $DRY_RUN -eq 0 ]] || die "--check-only and --dry-run together check nothing"
  step "$version can be published"; exit 0
fi

if [[ $FROM_GITHUB -eq 1 ]]; then
  command -v gh >/dev/null 2>&1 || die "--from-github needs the gh CLI"
  step "downloading release v$version from GitHub into $out"
  # Always a fresh directory: a stale file from an earlier download must never be checked or uploaded.
  # Only master is released: the tag must point at a commit that master contains (the CI release
  # job refuses other tags too; this also catches a release created by hand).
  tag_on_master=$(cd "$root" && gh api "repos/$GH_REPO_PIN/compare/v$version...master" --jq .status) \
    || die "cannot compare tag v$version with master on GitHub"
  case "$tag_on_master" in
    ahead|identical) ;;
    *) die "tag v$version is not on master (GitHub compare: $tag_on_master); releases are tagged on master only" ;;
  esac
  # Built by CI, not uploaded by hand: the release and every asset must come from github-actions[bot].
  # A draft has no /releases/tags/<tag> URL, so look it up in the release list. The asset digests
  # captured here are checked against the downloaded bytes below, so the files uploaded are exactly
  # the files whose origin was checked (no swap between this check and the download).
  rel_lines=$(gh api --paginate "repos/$GH_REPO_PIN/releases" \
      --jq ".[] | select(.tag_name == \"v$version\") | @json") \
    || die "cannot read GitHub release v$version"
  expected_digests="$(mktemp)"; rel_file="$(mktemp)"
  printf '%s\n' "$rel_lines" >"$rel_file"
  "$PY" -I - "$version" "$expected_digests" "$rel_file" "$asset_ids" <<'EOF' || die "GitHub release v$version is not a CI release (see above)"
import json, sys
version, out, rel_file, ids_file = sys.argv[1:5]
rels = [json.loads(l) for l in open(rel_file).read().splitlines() if l.strip()]
bot = "github-actions[bot]"
def fail(msg):
    print(f"release: {msg}", file=sys.stderr); sys.exit(1)
if not rels: fail(f"no GitHub release v{version} (CI creates it as a draft when the tag is pushed)")
if len(rels) > 1: fail(f"more than one GitHub release is tagged v{version}; delete the extra ones")
rel = rels[0]
author = (rel.get("author") or {}).get("login")
if author != bot: fail(f"release v{version} was created by {author!r}, not by CI ({bot})")
assets = rel.get("assets") or []
if not assets: fail(f"release v{version} has no assets")
lines = []
for a in assets:
    uploader = (a.get("uploader") or {}).get("login")
    if uploader != bot: fail(f"asset {a.get('name')!r} was uploaded by {uploader!r}, not by CI ({bot})")
    digest = a.get("digest") or ""
    if not digest.startswith("sha256:"): fail(f"asset {a.get('name')!r} has no sha256 digest on GitHub")
    lines.append(f"{digest[7:].lower()}  {a['name']}")
open(out, "w").write("\n".join(lines) + "\n")
open(ids_file, "w").write("".join(f"{a['id']}  {a['name']}\n" for a in assets))
EOF
  rm -rf "$out"; mkdir -p "$out"
  (cd "$root" && gh release download "v$version" -R "$GH_REPO_PIN" -D "$out") || die "gh release download v$version failed"
  # Exactly the checked assets, byte for byte: nothing missing, nothing extra.
  "$PY" -I - "$out" "$expected_digests" <<'EOF' || die "downloaded files differ from the assets checked on GitHub; nothing was published"
import hashlib, os, sys
out, expected = sys.argv[1:3]
want = dict(reversed(l.split("  ", 1)) for l in open(expected).read().splitlines() if l)
have = set(os.listdir(out))
bad = sorted(set(want) ^ have)
for name in sorted(set(want) & have):
    h = hashlib.sha256()
    with open(os.path.join(out, name), "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""): h.update(chunk)
    if h.hexdigest() != want[name]: bad.append(name)
for name in bad: print(f"release: {name}: missing, unexpected or changed", file=sys.stderr)
sys.exit(1 if bad else 0)
EOF
  rm -f "$expected_digests" "$rel_file"
elif [[ $BUILD -eq 1 ]]; then
  step "building (gradle :packaging:releaseWindowsX64)"
  (cd "$root" && ./gradlew --console=plain -PappVersion="$version" -PserverBaseUrl="$SERVER" :packaging:releaseWindowsX64)
fi

step "checking the build in $out"
[[ -d "$out" ]] || die "no build output at $out"
upload=()
for p in "${PLATFORMS[@]}"; do
  check_platform "$p"
  for f in $(platform_artifacts "$p"); do upload+=("$out/$f" "$out/$f.sha256"); done
done

if [[ $DRY_RUN -eq 1 ]]; then
  step "dry run: nothing uploaded; would upload ${#upload[@]} files"; ls -l "$out"; exit 0
fi

incoming="$RELEASES_DIR/.incoming-$version"
step "transferring to $HOST:$incoming"
"${ssh_cmd[@]}" "rm -rf '$incoming' && install -d -m 755 '$incoming'"
transfer "$incoming" "$asset_ids" "${upload[@]}" || die "transfer failed; nothing was published"

step "verifying on the server, then publishing"
"${ssh_cmd[@]}" "set -e; cd '$incoming' && sha256sum -c --quiet ./*.sha256 && chmod 644 ./*" \
  || die "server-side checksum verification failed; nothing was published ($incoming is left for inspection)"

# The release is visible from the moment of the mv. If the live check fails, take it out of
# sight again (a non-x.y.z name is ignored by the backend) instead of leaving clients a broken one.
park() {
  local parked=".failed-$version-$(date +%Y%m%d-%H%M%S)"
  "${ssh_cmd[@]}" "cd '$RELEASES_DIR' && mv '$version' '$parked'" && PARKED="$parked"
}
withdraw() {
  LIVE_PENDING=0
  park \
    && die "the live endpoint does not serve $version correctly; withdrawn to $RELEASES_DIR/$PARKED" \
    || die "the live endpoint does not serve $version correctly AND withdrawing failed: remove $RELEASES_DIR/$version by hand"
}

# The rename is its own ssh call. If the connection drops after the mv took effect we cannot tell
# from the exit code, so ask the server: renamed => the release is live and must be checked.
LIVE_PENDING=1
if ! "${ssh_cmd[@]}" "set -e; cd '$RELEASES_DIR' && test ! -e '$version' && mv '.incoming-$version' '$version'"; then
  rc=0
  "${ssh_cmd[@]}" "cd '$RELEASES_DIR' && test -d '$version' && test ! -e '.incoming-$version'" || rc=$?
  if [[ $rc -eq 1 ]]; then LIVE_PENDING=0; die "the rename failed; nothing was published"; fi
  if [[ $rc -ne 0 ]]; then
    echo "release: cannot tell whether $version went live (ssh rc $rc); will try to withdraw" >&2
    die "state unknown: check $HOST:$RELEASES_DIR by hand"   # cleanup parks it if it is there
  fi
  echo "release: ssh failed after the rename; $version is live, checking it" >&2
fi
"${ssh_cmd[@]}" "ls -l '$RELEASES_DIR/$version'" || true

step "checking the live endpoint ($VERIFY_API)"
live_ok=1
# A live check that cannot even run (network error, HTTP error) counts as failed, never as skipped.
for p in "${PLATFORMS[@]}"; do live_check "$p" || live_ok=0; done
[[ $live_ok -eq 1 ]] || withdraw
LIVE_PENDING=0

step "published $version"
if [[ $FROM_GITHUB -eq 1 ]]; then
  # The GitHub Release stays a draft until the server serves it; now make it the Latest release.
  (cd "$root" && gh release edit "v$version" -R "$GH_REPO_PIN" --draft=false --latest) \
    || echo "release: WARNING: $version is live, but marking GitHub release v$version as published failed; run: gh release edit v$version --draft=false --latest" >&2
fi
echo "Clients reach it through $SERVER. From a network that reaches it, check:"
for p in "${PLATFORMS[@]}"; do echo "  curl '$SERVER/api/version/latest?platform=$p'"; done
