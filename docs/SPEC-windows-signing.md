# Spec: Windows code signing with Azure Artifact Signing (2026-12-18)

## Goal
Windows release builds are Authenticode-signed by our Azure Artifact Signing identity, so that clinic
machines show a verified publisher instead of "Unknown publisher" when they first run `recita.exe`.
Artifact Signing is the service that used to be called Trusted Signing.

## Signing account (given)
| Field | Value |
|---|---|
| Endpoint | `https://plc.codesigning.azure.net` (Poland Central) |
| CodeSigningAccountName | `SAMI` |
| CertificateProfileName | `Recita1` |

These values are not secret. They go in the repository (a `metadata.json` template) or in repository variables.

## Decisions (made with the user)
- **Auth:** GitHub OIDC with a federated credential. No client secret.
  - The credential's subject is the GitHub environment `windows-signing`, so one credential covers tags, `old_ui` and manual runs.
- **What gets signed:** `recita.exe` (our native-image launcher) and `ffmpeg.exe` (bytedeco, currently unsigned).
  - The jlink'd Temurin runtime is left alone. Increment 2 checks that it already carries Eclipse's signature.
- **Which builds sign:** every CI build (`v*` tags, the `old_ui` latest-build, workflow_dispatch).
- **Failure mode:** the same as the Mac job.
  - Without the Azure config, the build is unsigned.
  - When the repository variable `WINDOWS_SIGNING_REQUIRED=true` is set, missing config or a failed signing fails the job.

## Approach
Signing runs **inside Gradle** behind a property (`-PwinSign=true`), like `-PmacSignIdentity`.
- A new task `signWindowsBinaries` copies `recita.exe` and `ffmpeg.exe` to `packaging/build/win-signed/`, then signs and verifies the copies.
- `stageInstallDir` and `packageFfmpegZip` take their files from there when signing is on.

Signing command:
`signtool sign /v /debug /fd SHA256 /tr http://timestamp.acs.microsoft.com /td SHA256 /dlib <Azure.CodeSigning.Dlib.dll> /dmdf <metadata.json> <files>`
- `/debug` prints the credential chain and the metadata the dlib used. It prints no tokens.
- `metadata.json` sets `ExcludeCredentials` to every DefaultAzureCredential source except `AzureCliCredential`. GitHub runners are Azure VMs, so without this the dlib's managed-identity probe could stall or pick the wrong identity.
- Verification is `signtool verify /pa` plus PowerShell `Get-AuthenticodeSignature`. The PowerShell check needs status Valid and a timestamp, and in CI the signer subject must match `-PwinSignSubject`. The script is passed with `-EncodedCommand`, because Java does not escape inner quotes on Windows.
- `signtool` comes from the Windows SDK on `windows-latest` (needs 10.0.22621.755 or later).
- The dlib comes from the NuGet package `Microsoft.ArtifactSigning.Client`, pinned to a version with a checksum.
- The dlib authenticates through DefaultAzureCredential. It picks up the Azure CLI login that `azure/login` (OIDC) leaves behind.

**CI runs Gradle twice.** The first call builds and tests, unsigned. After `azure/login`, a second `-PwinSign=true` call reuses the up-to-date native-image and jlink outputs, signs the files, and rebuilds the zips, manifest and checksums. The GitHub OIDC token that `azure/login` exchanges lasts only minutes (AADSTS700024), so signing must start right after the login, not after a 30-minute build. CI also fetches the code-signing access token straight after the login.

*Rejected:* `azure/artifact-signing-action` as a separate step.
- `recita.exe` is built and zipped in the same Gradle call, so the step would have to sit in the middle of it.
- Signing the native-image output in place would change that task's output, and Gradle would rebuild it.
- The action would still need a second packaging pass; calling `signtool` from Gradle keeps every packaging rule in one place.

## Acceptance criteria
1. In a CI Windows build with signing configured, `signtool verify /pa /v` passes for:
   - `recita.exe` inside `install-recita-windows-x64.zip`;
   - `native/ffmpeg/windows-x86_64/ffmpeg.exe` inside both the install zip and `ffmpeg-windows-x86_64.zip`.
   The signer is the `Recita1` identity, and each signature has an RFC 3161 timestamp.
2. A build without `-PwinSign` produces the same file set as today. The Linux and macOS jobs are unchanged.
3. Without the Azure config and without `WINDOWS_SIGNING_REQUIRED`, the job is green and unsigned, and the log says "Windows signing: off".
   With `WINDOWS_SIGNING_REQUIRED=true` and no config, or with a signing error, the job fails.
4. No secret value appears in the repository or the logs.
   - Secrets hold only `AZURE_CLIENT_ID` and `AZURE_TENANT_ID` (azure/login runs with `allow-no-subscriptions`).
   - The windows job gets `id-token: write` only for itself, and runs in environment `windows-signing`.
5. The manifest, `installed.json` and the `.sha256` sidecars are computed from the signed files, so the checksums match what is served.
   - `release.sh --from-github` passes on a signed draft release.
6. `release.sh --from-github` checks the signatures on Linux (`osslsigncode verify`) and refuses an unsigned Windows release when signing is required.
7. Docs are updated: `docs/dev/releasing.md`, `docs/dev/packaging-and-deployment.md`, and the SmartScreen note in `docs/SPEC-release-pipeline.md`.

## Verification plan
- Criteria 1 and 3: CI runs on a feature branch via workflow_dispatch, one with the config and one without (the job log shows `signtool verify`). Then download the artifact and check it with `osslsigncode verify` locally.
- Criterion 2: diff the zip file lists of an unsigned build against the current `latest-build`.
- Criterion 5: `release.sh X.Y.Z --from-github --dry-run` against the signed draft.
- Real machine: download the install zip in a browser on Windows, unzip it and run `recita.exe`. File → Properties → Digital Signatures shows the identity. SmartScreen names the publisher, or does not appear.
- An independent review agent reviews the Gradle task and the workflow diff (per the working-style memory).

## Assumptions (veto any)
- A1. The `SAMI` account's identity validation is complete, and `Recita1` is a **Public Trust** profile. A Private Trust profile would not help with SmartScreen.
- A2. SmartScreen reputation for Artifact Signing builds up per identity over time. The first downloads may still see a warning that names the publisher. This is expected.
- A3. **Existing installs keep their unsigned `recita.exe`.** The updater manifest only ships `app`, `runtime` and `ffmpeg`, never the launcher, so only new installs get the signed launcher. That is acceptable, because SmartScreen only checks downloaded (MOTW) files.
- A4. The `ffmpeg-windows-x86_64.zip` checksum changes once, so every client re-downloads ffmpeg once (about 30 MB).
- A5. Cost: the Basic plan (about $9.99/month, 5,000 signatures) covers us. That's 2 files per build.
- A6. The dlib (Microsoft.ArtifactSigning.Client 1.0.147 or later) needs the **.NET 10** runtime. The windows-latest image ships it, and CI checks that it is there rather than installing it.

## Increments
1. **Azure and GitHub setup.** The user does this from a checklist that I write.
   - Create an app registration and a federated credential with subject `repo:<owner>/<repo>:environment:windows-signing`.
   - Assign the role "Artifact Signing Certificate Profile Signer" on `Recita1`.
   - Create the GitHub environment `windows-signing`, with branch/tag policy `old_ui`, `master` and `v*`.
   - Add the three ID secrets.
   - Checkpoint: the user confirms; the IDs are in place.
2. **Gradle `signWindowsBinaries`**, opt-in, plus a check of the Temurin runtime's signatures. Engineer agent, then review.
   - Checkpoint: the diff. A local Linux build is unaffected.
3. **CI wiring** in `release.yml`: environment, `id-token`, presence and required checks, `azure/login`, dlib install, `-PwinSign=true`, verify step. Agent, then independent review.
   - Checkpoint: two workflow_dispatch runs (signed and unsigned) prove criteria 1–4.
4. **`release.sh` signature check, docs, and turning on `WINDOWS_SIGNING_REQUIRED=true`.**
   - Checkpoint: a dry run on a signed draft, and the docs diff.
5. **Real-machine check** on a clinic-like Windows PC (the user), then the next release goes out signed via `/release`.

## Out of scope
- An MSI or MSIX installer.
- Signing the DLLs inside `app.jar` (Skiko and others).
- Signing the Temurin runtime, unless increment 2 finds it unsigned. That would be a new decision.
- Re-signing the launcher on existing installs (it needs a new updater component).
- macOS changes.
