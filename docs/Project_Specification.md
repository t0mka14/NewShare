# Recita Clinical Recording App — Project Specification (Rewrite)

**Status:** Active · **Date:** 2026-07-02 (rev. 3, post second design review) · **Audience:** AI agents and developers working on this repository

> **Naming note:** the app was formerly called SHARE and is now **Recita**. The legacy `shareapp` repository/paths referenced below keep their old name; the study protocol named "Share" is unrelated to the app name.

This document is the single source of truth for the rewrite of the original `shareapp`
(located at `/home/tomas/IdeaProjects/shareapp`). It supersedes `specs.txt` in the repo root.
The remote configuration format is defined in
[Task_Configuration_JSON_Spec.md](Task_Configuration_JSON_Spec.md); §6 of this document
constrains it.

---

## 1. Product Overview

A clinical desktop tool (Compose Multiplatform for Desktop, Kotlin/JVM; **target platforms:
Windows and macOS**) for recording speech
data from participants. An examiner walks a participant through an ordered **protocol** of
tasks (sustained phonation, PATAKA, reading, monologue, questionnaires, …). The app records
one **continuous master WAV file** per session, marks task boundaries as timestamped events,
optionally lets the examiner refine boundaries in a waveform editor, exports per-task clips
from the unmodified master, archives the session as a ZIP, and uploads that ZIP to a REST
server.

The app is configured **remotely**: at startup it sends its **site token** to a server
and receives a single configuration JSON that defines protocols, tasks, application behavior,
and all localized strings. There is no local task editing.

### What we keep from the original shareapp

- The **UI look and screen set** (main menu, settings, patient info, calibration, task/protocol
  screen, waveform editor, upload screen), with the bugs listed in §4 fixed.
- The clinical workflow: patient info → calibration → guided tasks → (editor) → upload.
- Resources: fonts, drawables, example audio instruction WAVs, flag icons.

### What we replace

- All business logic, recording, persistence, networking, and localization internals are
  rewritten following the architecture in §5.
- `java.util.prefs.Preferences` as a data store → JSON files under an app data directory.
- Retrofit/OkHttp (`MarsApiService`) → Ktor Client.
- txt/Audacity timestamp files → structured JSON timeline (Audacity export may be kept as an
  optional export format, not as the primary data model).
- Local XML string resources → strings embedded in the server configuration JSON, with a small
  bundled fallback set (§7).

---

## 2. Goals and Non-Goals

**Goals**

1. Best-practice, layered, testable Kotlin codebase — while staying **simple**. Prefer fewer,
   well-named classes over ceremony; do not add a use-case class for a one-line repository call.
2. Every external system (microphone, filesystem, network, clock, ID generation) behind an
   interface with a fake implementation for tests.
3. Automated UI testing: scripted click-through workflows using Compose UI Test (§10).
4. Clinical data integrity: the master recording and original timeline are never modified;
   primary session data is never deleted after upload (§8.9).
5. Remote, per-installation configuration with offline fallback to the last cached config.

**Non-Goals (deferred)**

- **PTZ camera control** (pan/tilt/zoom). The `havePTZ` task flag is honoured by the UI, but
  no platform has a PTZ backend yet; controls never render. The implementation is DirectShow
  over COM and will be Windows-only (§13 decision 23).
- Audacity integration for editing (the built-in editor replaces it).
- Full-featured updater UI; the updater stays minimal (§9). A progress window shown only while an
  update actually downloads/installs is in scope (§13 decision 69).
- Encryption of local data at rest (open question, §13).

---

## 3. Critical Review of the Previous Plan (`specs.txt`)

`specs.txt` is architecturally sound (clean layering, interface-driven, strong testing focus)
but is retired for these reasons:

1. **It predates the remote-config model.** Its Settings sections (task management UI, local
   `tasks.json` editing, participant field configuration screens) conflict with server-pushed
   configuration. In the rewrite, Settings contains only: audio input device selection, the
   microphone level slider (§13 decision 44; the device list has a refresh button, decision 52), the camera (a dropdown: "Automatic (first available camera)" = `cameraDeviceId` null, then each listed camera; listed in the background because enumeration spawns ffmpeg, re-listed by the same refresh button; a saved camera that is no longer connected stays saved and is shown as not connected; F-019), site token (plus the read-only installation ID), language, the live recording indicator
   (a local override of the config's `indicatorType`, decision 53), and a "refresh
   configuration" action. With no microphone saved, the dropdown preselects the device a
   session would use (the §6.2 chain) with a hint where it came from ("Default from the site
   configuration" / "System default"); nothing is saved until the examiner picks a device. The
   refresh result is one status line: when the check-in says the computer belongs to another
   site, that line is the warning, not "Everything looks OK".
2. **Localization mismatch.** It specifies bundled `strings_*.xml` files; the new model ships
   all strings inside the configuration JSON (§7).
3. **Missing concepts.** It has no notion of *protocols* (named ordered task lists selectable
   per installation), no installation-ID flow, and no QUESTIONNAIRE/INFO task types.
4. **Over-engineering vs. the "keep it simple" goal.** The 1:1 explosion of use cases and
   repositories (≈20 use-case classes) is trimmed: components may call repositories directly;
   use-case classes exist only where real business logic lives (session processing, upload
   orchestration, timeline validation, config refresh).
5. **Useful parts carried over** (and normative here): the continuous recording model (§8),
   the session directory layout (§8.2), the timeline event model, waveform editor
   requirements, data-integrity rules, the error taxonomy (§11), and the testing strategy
   skeleton.

---

## 4. Critical Review of the Original `shareapp` — Defects to Fix

The rewrite must not reproduce these problems (file references point into the original repo):

**Architecture / testability**

- `utils/Recorder.kt` is a global singleton `object` holding Compose `MutableState`, coroutine
  jobs, file writers, and timestamp bookkeeping. Untestable, not restartable, state leaks
  between sessions. → Replace with `ContinuousSessionRecorder` interface + injectable impl.
- `java.util.prefs.Preferences` is used as the database (protocol config, patient config as
  JSON strings, mic selection, flags) across components. Hidden global state; impossible to
  isolate in tests. → JSON files behind repositories, injected `AppDirectories`.
- `components/StandardProtocolComponent.kt` is a god class: UI state, recording control,
  audio playback (`LineListener`), timers, filename composition, and preference access in one
  448-line class. → Split per §5.
- Compose `MutableState` inside serializable domain classes (`data/Patient.kt`) with custom
  serializers — persistence and UI state entangled. → Plain serializable data classes; UI
  state lives in components.
- No tests except a placeholder `SampleTest.kt`.

**Concrete bugs**

- `StandardProtocolComponent.startButtonClicked()` → `StartButtonState.NOT_READY -> TODO()`
  crashes the app if reached.
- `recFilename` is a `var` appended with `+=` in `startRecording()`; a second invocation
  doubles the filename.
- Task navigation uses `savedData.indexOf(currentUIState.value)`; `Task` is a data class, so
  two tasks with equal fields resolve to the first occurrence — repetitions/duplicates break
  navigation.
- `Recorder.makeTimestamp()` calls `timestampsList.last()` — throws on an empty list if events
  arrive out of order; type dispatch on magic strings (`"start"`, `"stop"`, `"again"`, `"finish"`).
- WAV header is written only on successful completion (admitted in `Recorder`'s own doc
  comment): a crash mid-session leaves a headerless, hard-to-recover file.
- `Recorder` **deletes the session folder** after zipping (`File(parentPath).deleteRecursively()`)
  — data-loss risk that contradicts clinical-safety requirements.
- `exportTimestamps()` writes mixed separators in one line: `"...;${it.taskName};${it.stopTime},${it.endTime}"`.
- Hard-coded `"\\"` path separators in `Recorder.cutFile()`/`controlAudacity()` break on
  non-Windows; OS-specific trailing-slash hack in `getOutFileName()`.
- `utils/XMLUtils.getStringResource()` uses XPath `contains(@name,…)` — key `foo` also matches
  `foo_extended`; missing keys return the literal string `"ERROR"` to the UI.
- Level metering in `Recorder` mixes linear and logarithmic formulas depending on chunk size.
- `CoroutineScope(Dispatchers.Main)`/`Dispatchers.IO` scopes created ad hoc, never tied to
  component lifecycle, never cancelled.
- Hard-coded Czech literals in `data/TaskPool.kt` reading passages; `println` debugging in
  `PatientEntry.isCorrect()`.

---

## 5. Architecture

### 5.1 Modules (Gradle monorepo — already scaffolded in this repo)

```
:app       Compose Desktop application (all product code)
:shared    Version model + version-check API contract, used by :app and :updater
:updater   Minimal native updater (§9)
buildSrc / gradle/libs.versions.toml   shared build logic and version catalog
```

### 5.2 Layers inside `:app`

```
Compose UI (ui/, stateless, driven by component state)
  → Decompose components (navigation/, one per screen; hold UI state, call domain)
    → Domain (domain/): models, services, the few real use cases
      → Interfaces: repositories + system ports (audio, fs, network, clock, ids)
        → Infrastructure (infrastructure/): JVM implementations
```

Rules:

- UI files contain **no logic** — they render component state and forward events. Every
  interactive element gets a `Modifier.testTag(...)` (§10).
- Components are constructor-injected via the manual DI `AppContainer` (already present at
  `app/src/main/kotlin/org/example/app/AppContainer.kt`). No DI framework.
- Domain and components never touch `java.io.File` paths directly — always via
  `AppDirectories`.
- Every port interface has a `Fake*` in `app/src/test/.../fakes/`.
- **Session ownership:** a session-scoped `SessionComponent` (Decompose component spanning
  the whole examination flow) owns the `ContinuousSessionRecorder`, the timeline writer, and
  their coroutine scope, bound to its Decompose lifecycle (created on session start, cancelled
  and cleanly stopped on destroy). Task screens are children of it. No ad-hoc scopes.
- **Single instance:** at startup the app acquires an exclusive lock (lock file with
  `FileChannel.tryLock` in `data/`); if already held, it shows a localized message and exits.
  This prevents two instances from sharing the mic, the upload queue, and session dirs.
- **Dispatchers are injected:** `AppContainer` provides a `CoroutineDispatchers` holder
  (main/default/IO); components and services never reference `Dispatchers.*` directly, so
  tests can substitute deterministic dispatchers.
- **Dialogs are Compose-level:** all dialogs (including the blocking device-lost prompt and
  the single-instance message) render inside the main window's compose scene, not as
  separate OS windows — otherwise the UI tests (§10.3) cannot drive them.

### 5.3 System port interfaces

```
AppDirectories            data root, config/, sessions/, logs/, sessionDir(id)
Clock                     now() (ISO-8601 UTC; clinic-local derivation for folder names, §8.2)
IdGenerator               session IDs: opaque, unique, filesystem-safe (e.g. UUIDv4 hex)
ContinuousSessionRecorder see §5.3.1
AudioInputDeviceProvider  enumerate/select input devices
AudioPlaybackService      example-audio and editor playback
ConfigApi                 fetch configuration JSON by site token (Ktor)
UploadApi                 multipart session upload (Ktor)
DeviceCheckinApi          report this computer's upload backlog (Ktor, §13 decision 62)
DeviceLogApi              send one rotated log file (Ktor, §13 decision 66)
```

#### 5.3.1 ContinuousSessionRecorder

The recorder is the **single source of truth for audio time**. Requirements:

- `startMonitoring(device)` — opens the `TargetDataLine` and emits level values **without
  writing to disk** (used by the calibration screen).
- `startWriting(file)` — atomically switches from monitoring to writing **on the same open
  line** without dropping or duplicating samples (recording starts here).
- `stop()` — flushes, finalizes the WAV (§8.4), closes the line.
- `writtenSamples: StateFlow<Long>` — count of samples written to disk so far. **Every
  timeline event's offset is taken from this counter at event time** (§8.3); wall-clock time
  is stored as metadata only. Millisecond offsets, where needed, are derived from samples.
- `levels: Flow<Float>` — peak level (linear sample peak, normalized 0.0–1.0 full scale,
  instant attack, ~300 ms release; one formula, unlike the original; §13 decision 63) for
  calibration and any threshold decision. There is no separate `AudioLevelMeter` interface;
  levels come from the recorder in both monitoring and writing modes.
- `fastLevels: Flow<Float>` — the same peak measurement with fast ballistics (~40 ms release,
  one value per capture chunk) for the live task-screen indicators, which shape the signal
  themselves (§13 decision 39).
- `state: StateFlow<RecorderState>` — `Idle / Monitoring / Writing / Interrupted / Stopped /
  Failed(error)`; disconnection detection per §8.5.
- **Capture architecture:** a dedicated capture thread reads fixed-size chunks (≤ 100 ms of
  audio) from the `TargetDataLine` — `read()` blocks, so it must not run on a shared
  coroutine dispatcher thread. A watchdog coroutine monitors the last-successful-read
  timestamp for starvation detection (§8.5). Line buffer (500 ms) + read chunk together stay
  ≤ ~600 ms.
- **Offset skew:** `writtenSamples` counts samples handed to the file writer; audio at the
  instant of a button press may still be in the line/read buffer, so event offsets can lag
  the physical press: in steady state the capture thread keeps the queue near one chunk, so the
  skew is normally ≤ one chunk (50 ms) and grows up to the buffer length (~600 ms above) only right
  after a stall, which a smaller buffer would have turned into lost audio. Cutting is
  sample-exact with respect to recorded offsets; this bounded skew is accepted clinically.
- **Format negotiation:** preferred format is PCM 48 kHz / 16-bit / mono. If the selected
  device does not support it, the recorder picks the nearest supported PCM format (higher
  sample rate preferred; stereo if mono is unavailable — processing downmixes). A candidate is
  confirmed only by actually opening the line in that format, never by `isLineSupported` (Windows
  DirectSound answers yes to every format): when `open()` rejects a candidate the recorder tries
  the next one in the same order, one attempt per format, and reports `DeviceUnavailable` only after
  all failed (on Windows a denied microphone looks the same). The format that opened is the one
  recorded, also on resume after device loss (§8.5). The actual
  capture format is stored in `examination.json` at session start (§8.10). If no PCM format
  is available, the device is reported ineligible in Settings. Resampling/downmixing happens
  only during processing (§8.8), never live in the recorder.

### 5.4 Repositories

```
ConfigurationRepository     cached remote config: load/save/activeConfig Flow
AppSettingsRepository       local-only settings: mic device, site token, installation ID, language
SessionRepository           session metadata, participant.json, examination.json
TimelineRepository          event log + timeline_original.json / timeline_edited.json
WaveformCacheRepository     downsampled min/max peaks per session
```

Upload state has one authority: the per-session `metadata/upload_status.json`. The upload
screen's session list is computed directly from session metadata on demand — there is no
persisted queue index.

**Upload is always user-initiated (§13 decision 34):** there is no background upload
worker, no automatic retry, and no backoff schedule. The examiner presses Upload on the
upload screen; failures are shown with a localized reason and the session stays listed for
manual retry.

### 5.5 Use cases (only where real logic exists)

```
RefreshConfigurationUseCase   fetch by siteToken → validate → cache → activate
StartSessionUseCase           preflight checks, create session dir, snapshot config, start recorder
ProcessSessionUseCase         pick timeline (edited > original), cut clips, zip
UploadSessionUseCase          upload session ZIP, update statuses, queue retries
ValidateParticipantInfoUseCase regex validation per configured field
RecoverSessionsUseCase        startup crash recovery (§8.4)
```

---

## 6. Remote Configuration

### 6.1 Flow

1. Settings stores the **site token** — the site's `access_token` from the web admin, entered
   once at deployment and shared by every computer of the site (§13 decision 45). Separately,
   each computer has an **installation ID**, a UUID generated on first use; it is not a
   credential (it traces uploads to a device and is the `${installationId}` filename variable).
2. On startup, on manual "refresh" in Settings, and when leaving Settings back to the
   configuration-required screen while there is still no config (§13 decision 50), the app sends
   `GET {WEB_SERVER_BASE_URL}/site-config/{siteToken}?installationId={id}&appVersion={version}`
   (the query identifies the computer, §13 decision 62). **The server validates the token during
   this request** — there is no separate registration step. Errors, surfaced on the Settings
   screen / configuration-required screen: 404 unknown token → `SiteTokenRejected`, 403 site
   deactivated → `SiteDeactivated`, 429 too many failed lookups → `RateLimited`, anything else
   → `ServerError`. Only the status code is interpreted (bodies are `{"error": "…"}`). After a
   successful fetch the app sends a best-effort device check-in (§13 decision 62); nothing
   else is sent back.
3. The response JSON is validated against `schemaVersion`; then the device check-in runs;
   only then is it persisted **atomically** (write to `config.json.tmp`, fsync, rename over
   `data/config/config.json`) and made the active configuration. If the check-in answers
   409 ("this computer is registered to another site", F-041) the fetched config is
   **discarded**: the previous active config and its cache file stay exactly as they were, and
   Settings says the new configuration was not applied (`settings.refresh.otherSite`). With no
   previous config the app stays on the blocking screen, which shows the same reason (Settings
   stays reachable to correct the token). Any other check-in outcome (recorded, network failure,
   no token) applies the config. The startup refresh follows the same rule.
4. **Offline fallback:** if the server is unreachable, the last cached config is used. If no
   cache exists (first run offline), the app shows a blocking "configuration required" screen
   (rendered from the bundled fallback strings, §7). While the last refresh failed on the
   network and the cached config is in use, the main menu shows a muted line under the site
   name, "Offline – using the configuration saved on <date>" (the cache file's save date); it
   clears when a later refresh succeeds and never blocks anything.
5. **Refresh semantics:** a fetched config takes effect for the **next session**. A running
   or recorded session always uses its own snapshot
   (`task_configuration_snapshot.json`) — later pushes never affect it.
6. **Versioning/migration:** each app release declares a supported `schemaVersion` range.
   A server response outside the range is rejected (logged; cache kept). A *cached* config
   below the range is migrated by versioned migration functions if possible, otherwise the
   app behaves as "no cache". The server response always replaces the cache regardless of
   `configVersion` ordering — the server is authoritative.
7. **Transport:** HTTPS with certificate validation for all `ConfigApi` and `UploadApi`
   calls. The site token acts as a bearer credential and must never appear in log files
   (§11).

### 6.2 Schema — normative corrections to the draft

`Task_Configuration_JSON_Spec.md` incorporates these corrections and is normative. For
traceability against the original draft:

| Draft | Correction | Why |
|---|---|---|
| `enableEditor: 0`, `showIndicator: 1`, `canRepeat: 1`, … | Real JSON booleans (`true`/`false`) | Type safety in kotlinx.serialization |
| `"type": "phonation"` inside a VOCAL example | `"type": "VOCAL"` discriminator + `"subtype": "PHONATION" \| "PATAKA" \| "READING" \| ...` | Consistent polymorphic decoding (sealed class + `classDiscriminator`) |
| `QUESTIONAIRE` | `QUESTIONNAIRE` | Spelling; lenient alias while the server migrates |
| `taskNumber: "1/10"` stored per task | **Removed** — derived from position in the protocol | Redundant, guaranteed to drift |
| `recordingsFilePath` (absolute path) | Removed; recordings always go under `AppDirectories.sessions` | Config is machine-independent |
| `recordingsFileName` template | Kept as the **authoritative** clip-name source; must include `${taskIndex}` (validated at config load) so names are unique; any `${...}` that is not a supported variable is rejected at load | Two tasks with the same subtype must not collide |
| Legacy `_b`/`/b` markup in strings | `<bold>`/`<italic>` tags only; legacy markers are not recognized and render as literal text (§13 decision 26) | Single RichText parser |
| `manualFilePath` (install-relative path) | `protocolInstructionsPdfUrl` (URL), 2026-08-22 | Nothing resolved the path; a URL keeps the config machine-independent and drives the main screen's "Get protocol PDF" button |
| `clinicID` | `installationId` everywhere | One name for one concept |

Task types in scope: `VOCAL`, `QUESTIONNAIRE`, `INFO`, `VIDEO`.

Calibration (not a task, §13 decision 47): when the config's `useCalibration` is true and the
protocol contains at least one VOCAL task, the calibration screen precedes the first task. It
shows live input level against the local `optimalLoudness` setting (linear peak level, 0.0–1.0
full scale, default `[0.2, 0.5]`) and must be confirmed before the master recording starts; without
`useCalibration` the recording starts as soon as the session is set up. **Protocols with no VOCAL tasks (questionnaire/info-only) skip calibration and do not
record a master WAV at all.**
A microphone the examiner picks on the calibration screen is also saved as `AppSettings.micDeviceId` (write-through, same as Settings), so the next session and the Settings screen start on it; the automatic initial selection is never saved (F-062).

`indicatorType` selects the live recording feedback on VOCAL task screens: `CIRCLE` — a
pulsating circle whose radius/opacity follows the peak level; `WAVEFORM` — the take's amplitude
envelope drawn on a canvas, growing over the take and kept on screen after Stop (decision 61). The config value is a default: a choice made in Settings
overrides it (§13 decision 53). Both consume `ContinuousSessionRecorder.fastLevels` (decision 39). A VOCAL
task with `recordVideo` also shows a small live camera preview: beside the indicator with
`showIndicator`, alone without it (§13 decision 60). On a VOCAL task screen the instructions come
first: the indicator and the preview get only the height the instructions leave, and are left out
when it is too small (§13 decision 64).

Config-level fields: `schemaVersion`, `configVersion`, `siteName` (main menu line, §13 decision 54, and the
`${siteName}` filename variable, §8.8), `defaultLanguage`, `languages`,
`defaultMicName` (the session's microphone when Settings has none saved — a saved device
wins; §13 decision 44), `defaultMicGain` (0..100 input level for that microphone, overridden by
the Settings slider; decision 44), `enableEditor` (the enhanced editor, §8.7 / decision 67, is
a separate local Settings switch, `AppSettings.enhancedEditor`), `indicatorType` (overridden by
Settings; decision 53), `useCalibration`,
`protocols[]` and `strings{lang → {key → value}}`. Each protocol carries its own
`patientFields[]` (participant-input field definitions — name, label key, help key,
placeholder, regex, required, and an optional `type` with its settings), shown after the protocol
is picked; catalogue names (`current_date`, `sex`, `education`) get app-side rendering (§13
decision 48), other fields the control of their `type` (decision 71). Clip names use
`${field.<name>}` for entered values, sanitized to `[A-Za-z0-9_-]` (Windows/macOS-safe); the
session folder and ZIP are labelled with the sanitized `patient_code` value.

---

## 7. Localization

- User-facing strings come from the active config's `strings` map, **overlaid on a small
  bundled built-in string set (English)** compiled into the app. The built-ins cover everything that
  must render before/without a config: the configuration-required screen, Settings (device,
  installation ID, refresh), error dialogs, and the single-instance message. Precedence:
  config string → built-in → the key itself (logged; never a raw `"ERROR"`).
- **No hard-coded display literals in UI code** — UI references keys; the bundled fallback
  table is the only place built-in text lives.
- `LocalizedStringProvider` resolves `key → RichText` for the selected language, falling back
  to `defaultLanguage`, then to built-ins.
- `RichTextParser` handles `<bold>`/`<italic>` (nested allowed) — the only supported markup
  (§13 decision 26). Output is a `RichText` model rendered as `AnnotatedString`.
- Placeholder substitution uses named placeholders: `{vowel}`, `{length}`, `{version}`
  (replaces the original's `XX`/`xx`).
- Language switching UI (flag icons, as in the original) is kept, limited to `languages` from
  the config; the chosen language is persisted in `AppSettingsRepository`. Exact-match key
  lookup (fixes the `contains()` XPath bug). There are two ways in, both writing through the
  same repository and both re-publishing `RootComponent.localization`: the **main screen's
  top-right flag** (the original's placement, §8.12) and the **Settings** language dropdown.
  A language with no bundled flag renders as its bare code rather than failing.
- Markup is inline and does not create paragraph breaks; a string needing two paragraphs
  carries an explicit `\n\n`, or is split across two `instructionKeys`
  (`Task_Configuration_JSON_Spec.md` §6).

---

## 8. Recording Model and Session Data

### 8.1 Core rules

- One continuous master WAV per session (only for protocols containing VOCAL tasks):
  preferred format PCM signed, 48 kHz, 16-bit, mono (negotiation per §5.3.1). Recording
  starts when calibration is confirmed (or at session start without `useCalibration`) and
  stops when the protocol ends.
- Start/Stop buttons on task screens create **timeline events**; they never touch the mic.
- The master recording and `timeline_original.json` are never modified after creation.
- **Expected session length: up to 30 minutes** (~165 MiB of audio at target format) — a
  sizing assumption for waveform-cache, memory, and upload budgets, **not enforced**: no
  warning, no hard stop; recording runs until the examiner ends the protocol.
- **Disk preflight:** `StartSessionUseCase` requires free space for a worst-case session
  computed from the **negotiated** capture format (30 min × bytes/s, with margin for clips
  + zip; at least 1 GiB at the target format) or refuses to start with a localized error.
  If the disk fills mid-session, the recorder stops cleanly, preserves everything written,
  and the session is marked incomplete (recoverable via §8.4).
- All timestamps in every JSON file are ISO-8601 UTC.

### 8.2 Session directory layout

```
data/
  config/        config.json, settings.json
  sessions/<yyyy-MM-dd_PatientCode_SessionId>/
    participant.json
    examination.json
    task_configuration_snapshot.json
    timeline.events.jsonl         (append-only event log, §8.3)
    timeline_original.json        (compacted on clean stop)
    timeline_edited.json          (only if editor was used)
    master/session_master.wav
    waveform_cache/master_waveform.cache
    video/                        (raw MJPEG takes; local only, not zipped)
    clips/                        (per recordingsFileName template: .wav, and .mp4 for filmed takes)
    archive/<PatientCode>_<SessionId>.zip
    metadata/upload_status.json
  logs/app.log
```

Folder-name conventions: the date is **clinic-local time** (all JSON timestamps remain
ISO-8601 UTC); `PatientCode` is sanitized to `[A-Za-z0-9_-]` before use in any path or ZIP
name; `SessionId` comes from `IdGenerator` (§5.3).

### 8.3 Timeline: events, repetitions, takes

Terminology:

- **Task instance** — one screen in the protocol. A task with `nrepetition: N` expands into
  **N separate task instances** ("Rep 1" … "Rep N"), navigated like any other tasks.
- **Take** — one Start→Stop attempt within a task instance. If `canRepeat` is enabled, the
  examiner can press Repeat any number of times; each press rejects the current take and
  starts a new one. **Only the last take of each task instance is cut out during
  processing.** Earlier takes remain in the master recording and in the timeline (audit
  trail) but are not exported. Pressing Next accepts the current (last) take implicitly.
  Example: a task with 2 repetitions, each tried 3 times, produces 2 exported clips (the
  third take of each instance), with all 6 takes preserved in the master and timeline.

Events (JSONL, one object per line, **written and `FileChannel.force()`d after every
event** — at this event rate, fsync cost is negligible):

```
SESSION_RECORDING_STARTED · TASK_SCREEN_ENTERED · START_BUTTON_PRESSED ·
STOP_BUTTON_PRESSED · TAKE_REJECTED · TASK_SKIPPED · TASK_COMPLETED ·
RECORDING_INTERRUPTED · RECORDING_RESUMED · SESSION_RECORDING_STOPPED
```

Each event carries: `type`, `sampleOffset` (from `writtenSamples` at event time — the
**primary reference for cutting**; `null` in no-master sessions, §8.8), `wallClock`
(ISO-8601 UTC, metadata only), `taskIndex` (position in the expanded protocol),
`repetition`, `take` (1-based, **counted per task instance**).

On clean session stop the log is compacted into `timeline_original.json`:

```json
{
  "version": 1,
  "sessionId": "…",
  "sampleRate": 48000,
  "events": [ { "type": "START_BUTTON_PRESSED", "sampleOffset": 1234567,
                "wallClock": "2026-07-01T09:30:00Z",
                "taskIndex": 3, "repetition": 1, "take": 2 }, … ]
}
```

The JSONL log is kept (never deleted) as the raw audit record.

### 8.4 Crash safety and recovery

Both safeguards are mandatory (not alternatives):

1. **Valid-header partial file:** the recorder writes to `master/session_master.partial.wav`
   with a real WAV header patched periodically (every ~5 s) to match the bytes written. Data
   writes and header patches go through **one** `RandomAccessFile`/`FileChannel` handle
   (avoids Windows file-sharing conflicts). Atomic rename to `session_master.wav` on clean
   stop.
2. **Startup recovery (`RecoverSessionsUseCase`):** on launch, any session containing a
   `*.partial.wav` and/or an uncompacted `timeline.events.jsonl` is recovered: the WAV header
   is reconstructed from `captureFormat` in `examination.json` (written at session start,
   §8.10) + file length; the event log — tolerating a torn final line after power loss — is
   compacted into
   `timeline_original.json` (a synthetic `SESSION_RECORDING_STOPPED` is appended at the last
   written sample, with a `wallClock` derived from the samples: the last logged event that has
   both a `wallClock` and a `sampleOffset`, plus the samples written since it at the sample rate;
   the recovery time is used only if no such event exists), and the session is marked `recovered: true` / incomplete in
   `examination.json`. A take open at the crash (start, no stop) is closed first, at that same
   sample, by a `STOP_BUTTON_PRESSED` with `reason: "RECOVERED_INTERRUPTED"`, and gets its
   `examination.tasks[]` record (VOCAL, from the config snapshot): it is kept as a partial clip.
   Recovered sessions appear in the session browser and can be processed and uploaded like any
   other, except that a session with a master but no clip, video or questionnaire answer fails
   processing (`NothingToProcess`) instead of producing an empty ZIP. The processing screen
   then says nothing was recorded, and every processing failure is logged at WARN with the
   error type and `sessionId` only (§11).
   The main menu shows a one-time recovery notice listing recovered and failed sessions
   (Compose-level dialog, "OK" / "Open Sessions"). It is modal and is **dismissed only by its
   buttons**: a click outside it or Esc does nothing, so the examiner always sees it.
3. **Empty sessions (`EmptySessionCleanup`):** entering calibration creates the session folder,
   so a session left before `SESSION_RECORDING_STARTED` (Back, or a microphone that never
   opened) is deleted when its session component is destroyed, and the same check runs at
   startup over the sessions recovery left alone (recovery first, so a crashed session with
   audio is never touched). This is the one exception to the never-delete rule (§8.9), and it
   deletes only a session that provably recorded nothing: not the active session; readable
   `examination.json` that is not `recovered`, has no task records, no `endedAt`, no processing
   and no archive; no `*.wav` / `*.partial.wav` in `master/` beyond a bare header; no
   `timeline_original.json` / `timeline_edited.json`; and an event log with no event but
   `TASK_SCREEN_ENTERED` and no torn line. Anything unreadable keeps the folder. Each deletion
   is logged at INFO with the `sessionId` only.

### 8.5 Device disconnection mid-session — continue with gap

Decision: **continue with gap**, do not abort.

- Detection (per the capture architecture, §5.3.1): (a) exceptions/closure reported by the
  line; (b) the watchdog on the last-successful-read timestamp while `Writing` — device gone
  or line closed: interruption once the read gap exceeds 1 s; stall with the device present:
  only after 3 s (a late watchdog tick resets the baseline instead); (c) a secondary **silence heuristic** — on both target OSes a removed device
  can keep delivering zero-filled buffers, so sustained digital silence (> 5 s of all-zero
  samples while a take is open) raises a non-blocking "check microphone" warning rather
  than an interruption. Device hot-plug behavior on Windows and macOS must be verified with
  a **spike before this section is implemented** (`AudioSystem` mixer enumeration may be
  cached; the re-enumeration strategy is part of the spike's output).
- On detection: state → `Interrupted`; a `RECORDING_INTERRUPTED` event is logged at the
  current `sampleOffset`; the current take (if any) is auto-rejected (`TAKE_REJECTED`,
  reason `DEVICE_LOST`) and the task instance returns to `Idle` (§8.6); the UI shows a
  blocking Compose dialog prompting the examiner to reconnect or select another input
  device (via `AudioInputDeviceProvider`).
- On resume: the recorder opens the (possibly different) device and **continues into a new
  master part file** (`session_master.part2.wav`, …) in that device's negotiated format —
  no live resampling. `RECORDING_RESUMED` is logged and the examiner redoes the interrupted
  take. Processing (§8.8) cuts each take from the part its offsets fall in
  (`RECORDING_INTERRUPTED`/`RESUMED` events delimit the parts), converts per part
  (resample/downmix) to the target format, and concatenates the converted parts into the
  archived `session_master.wav`.
- The gap exists in wall-clock time, not in samples. Interruptions are summarized in
  `examination.json` (`interruptions[]`: sampleOffset, wallClock start/end, old/new device,
  new part file, and the new part's negotiated `captureFormat` — required so §8.4 recovery
  can rebuild the header of a partial *part* file with the format that part was actually
  captured in, not the session's initial format).
- Device loss while `Monitoring` (calibration — no session recording yet): no timeline is
  involved; the calibration screen shows the device-lost error and lets the examiner
  re-select a device and restart monitoring.

### 8.6 Task screen state machine

Navigation is by **index into the expanded task-instance list**, never by object identity.
Button states are a sealed hierarchy with an exhaustive `when` (no `TODO()` branches):

```
Idle        Start ✓   Stop ✗   Repeat ✗   Next ✗   (Skip ✓ if canSkip)
Capturing   Start ✗   Stop ✓   Repeat ✗   Next ✗
Stopped     Start ✗   Stop ✗   Repeat ✓*  Next ✓   (* if canRepeat)
Failed      Start ✓   Stop ✗   Repeat ✗   Next ✗   (+ error dialog)
```

(`Capturing` = an open take; the mic itself runs continuously.)

**Repeat is a deliberate hold (§13 decision 70).** In `Stopped` the shared button reads "Retry
task" and fires only once it has been held for 1 s while a darker fill sweeps it left to right;
it fires the moment the fill completes, once per press. A 300 ms guard after entering `Stopped`
ignores a press that begins inside it. A release before completion (or a plain click) shows a
"Hold to retry" hint under the button for about 2 s and logs nothing. Keyboard Enter/Space/NumPadEnter
follow the same rule. Start and Stop remain single clicks.

Skip is its own outlined "Skip task" button, apart from the forward "Next task" button. Pressing
it opens a "Skip this task?" confirmation (Skip / Cancel); only Skip logs `TASK_SKIPPED`. The
next task screen shows a "Previous task skipped" notice.

`QUESTIONNAIRE` tasks render their `questions[]` (OPEN with regex validation,
SINGLE_CHOICE, MULTIPLE_CHOICE); answers are stored in `examination.json` (§8.10). `INFO`
tasks are display-only with a Next button.

Example audio (`audioExamplePath`) is played through the system output on demand; during an
active recording this **will bleed into the master** — accepted; the UI disables example
playback while a take is open (`Capturing`), and instructions recommend headphones. Note
that widening editor boundaries into inter-take audio (§8.7) can pull such bleed into an
exported clip.

### 8.7 Editor

Shown after the protocol when `enableEditor` is true. A **segment** is the last take of one
VOCAL task instance; the editor shows one segment at a time.

- Waveform: downsampled min/max peaks, cached in `waveform_cache/` (the cache file format is
  an implementation detail), regenerated if missing; only the visible portion is rendered.
- **Initial boundary lines sit exactly at the take's START/STOP event offsets.** The ± 5 s
  is the *visible context window* around them (clamped to adjacent-take boundaries and file
  range), **not** a boundary offset — an untouched editor pass must yield clips identical to
  the no-editor path.
- Interactions: drag start/stop boundary lines, segment playback with a moving position
  line, previous/next segment navigation, **reset segment** (current segment back to the
  boundaries it had when the editor opened; enabled only if it differs), **discard changes**,
  accept.
- **Discard** leaves without writing or deleting anything (`timeline_edited.json` stays
  byte-identical). Exits at once if no boundary differs from its opening value, otherwise asks
  "Discard edits?" first (Compose dialog). Afterwards: from the session browser it returns to
  it without reprocessing; after a session it continues to processing with whatever is on disk.
- **`timeline_edited.json` is written only if at least one boundary was actually moved.** An
  untouched pass writes nothing and `timelineUsed` stays `"original"`.
- Boundary validation: start < stop, within recorded range, no overlap with adjacent
  segments' final boundaries.
- **Enhanced editor (local setting, §13 decision 67).** Settings has an "Editor" section with a
  switch `enhancedEditor` (`AppSettings.enhancedEditor`, `settings.json`; absent or null = off).
  It only matters when `enableEditor` is true. With it off the editor is exactly the one above.
  With it on, a segment may also have **cuts**: parts of the clip, inside it, removed from the
  export (a free-speech clip where the examiner asked the participant a supporting question).
  - *Selection:* press and drag on the waveform between the boundary lines; a plain click still
    seeks. The selection is clamped to the clip and cannot cross or start inside an existing cut.
    Delete/Esc act only while a selection exists (cut / clear it).
  - *Cut:* "Cut selection" (or Delete) turns the selection into a cut. Both edges snap to the
    nearest zero crossing within +-5 ms (mono mix if stereo; unchanged if there is none), so the
    stored cut, the preview and the export use the same points. A cut that touches or overlaps
    another is merged. A cut is drawn in place as a dark hatched band labelled with its length,
    with a small circular x button that restores it. There is no undo history beyond restore and Reset.
  - *Validation:* a cut must lie strictly inside the boundaries (`start < cut.start < cut.stop <
    stop`); a selection that touches a clip edge is rejected with a hint (move the boundary marker
    instead), as is one that would leave less than **0.5 s** of audio. Cuts are sorted and neither
    overlap nor touch. A boundary drag into or past a cut is rejected like any invalid drag.
  - *Zoom/pan:* -/+ buttons, "Fit", Ctrl+wheel, and a scrollbar. "Fit" is the clip +- 5 s; the
    narrowest view is 2 s; peaks are fetched for the visible window only.
  - *Playback:* "Play" plays the clip as exported, skipping cuts (the playhead jumps over the
    hatched bands); "Play selection" plays the selection only.
  - *Reset* returns the segment to the boundaries it had when the editor opened **and clears all
    its cuts**; it is enabled when boundaries or cuts differ. Discard drops cuts with the rest.
    "Edited" means a boundary moved or a cut exists; `timeline_edited.json` is written iff so,
    and a changed set of cuts makes `needsReprocess` true.
  - *Setting off later:* cuts already saved are still applied and shown and can still be
    restored; creating cuts and zooming are hidden.
  - *Video:* the video of a cut instance is **not** cut, so the audio is shorter than the video;
    the editor shows the note "Video is not cut - audio will be shorter than video." for filmed
    instances.
- **Editing from the session browser (§8.11)** reprocesses automatically when Finish (formerly Accept) changed
  the edit state on disk (a different `timeline_edited.json` written, or an existing one
  deleted because all boundaries are back at the original) or when the last `Done` processing
  used a different timeline (`timelineUsed`) than the one now in effect (a stale session): the editor is replaced by the
  processing screen, which returns to the browser, so `examination.json` (`timelineUsed`) and
  the ZIP never lag the edit. A Finish with neither condition just returns to the browser.

### 8.8 Processing

`ProcessSessionUseCase`, behind a progress screen that blocks accidental navigation:

1. Choose `timeline_edited.json` if present, else `timeline_original.json`.
2. Cut the **last take** of each VOCAL task instance from the master (sample-accurate,
   resampling to target format if the capture format differs). A segment with `cuts` (§8.7) is
   exported as the segment minus its cuts: each kept range is read and converted, and the pieces
   are concatenated raw, with no fade (the joins sit on zero crossings; audio is bit-exact when no
   conversion is needed). `audioDurationMs` (step 5) is the kept samples / source rate.
3. Write clips to `clips/` named by the protocol's `recordingsFileName` template
   (variables: `${installationId}`, `${siteName}` from the config snapshot, `${taskIndex}`, `${task.subtype}`, `${repetition}`,
   `${field.<name>}` with values read from `participant.json`).
4. Remux the last take's video of each filming instance (VIDEO, or VOCAL with `recordVideo`)
   into `clips/` as `<same name>.mp4`, by stream copy with every frame kept (§13 decision 23).
   An instance whose kept take has no `videoTakes[]` entry (audio-only fallback) or an empty
   file gets no MP4; a remux that fails or loses a frame fails processing.
5. Update `examination.json` with clip and video paths (`clipFile`, `videoFile`), processing
   status `Done`, `timelineUsed` — *before* the ZIP is built, so the archived copy is the
   final one (a build failure then rewrites the status to `Failed`).
   For an instance that got a `videoFile` it also records (F-034, additive, optional; the
   server may ignore them): `videoComplete` (`false` iff a `camera`/`capture_failed` entry of
   `hardware.events` falls between the kept take's START and STOP in the original timeline,
   i.e. the camera died mid-take and the MP4 is shorter than the audio; never inferred from
   durations), `videoDurationMs` (remuxed frame count / the take's fps) and `audioDurationMs`
   (kept clip's source samples / source sample rate). Audio-only fallback instances carry none
   of the three; older files without them still load.
6. Build `archive/<PatientCode>_<SessionId>.zip` containing: `participant.json`,
   `examination.json`, `task_configuration_snapshot.json`, `timeline_original.json`,
   `timeline_edited.json` (if present), `master/session_master.wav`, `clips/*` (WAV and MP4), and
   `manifest.json` (SHA-256 of every included file + sessionId + configVersion).
   **Excluded:** `archive/` itself, `waveform_cache/`, `timeline.events.jsonl`,
   `metadata/`, and the raw `video/` takes. Exact upload format: `docs/dev/upload_data.md`.

**No-master sessions** (questionnaire/info-only protocols, §6.2): steps 2–3 are skipped and
there is no `master/`; `clips/` exists only if step 4 produced video (a VIDEO-only protocol). The event log still exists (events carry
`"sampleOffset": null`); processing means building the ZIP + manifest from the JSON files
only.

On success the processing screen auto-advances to the session summary, which states the result read from `examination.json` (F-026): "Session processed (N clips) – ready to upload." with N = tasks having a clip or video file (plural-aware, EN/CS); without clips (no-master) or when `processing.status` is not `Done`, no count / no processed claim.

Reprocessing (from the session browser) regenerates `clips/` and `archive/` — these are
**derived artifacts**, exempt from the never-delete rule (§8.9). `waveform_cache/` is also
derived, from the master, but the master never changes on reprocess, so the cache stays valid
and is kept (it is rebuilt only if missing, as for the editor). Upload status resets to `NotUploaded` only if the session was never successfully
uploaded; **`Uploaded` is terminal** (§8.9) — reprocessing an already-uploaded session
regenerates local artifacts, but re-upload is blocked.

### 8.9 Upload

- **The upload payload is the session ZIP only** (plus form fields: `installationId`,
  `sessionId`, ZIP SHA-256, `siteToken`, `appVersion`; §13 decision 62). Nothing else is sent;
  the master is inside the ZIP (once).
- Authorization: the **site token** attributes the upload to a site; a device the server
  already knows may upload without it. An upload the server cannot attribute is quarantined
  (404) until an administrator assigns the device (§13 decision 62). HTTPS required.
- Idempotency: `sessionId` is the idempotency key. **A successfully uploaded session cannot
  be uploaded again** — the app treats `Uploaded` as terminal (upload actions disabled in the
  UI). The server answers a re-send with identical bytes with 200 and the original receipt,
  and a re-send with different bytes with 409 (decision 62).
- Statuses in `metadata/upload_status.json`: `NotUploaded`, `Uploading`, `Uploaded`
  (terminal), `Failed` (the single-ZIP payload removes `PartiallyUploaded`). Failed uploads
  are retried only when the examiner presses Upload again (§5.4, decision 34);
  `attempts[]`/`attemptCount` remain as the audit trail. A network failure reads "the server
  could not be reached. The session is kept and can be uploaded later" (§11).
- Besides session data, the app sends its **rotated log files** to the same server, automatically
  and never during a session (§13 decision 66). Log files are not session data and are never part
  of the upload payload.
- **Primary session data is never deleted after upload** (master, timelines, JSONs,
  participant data). Derived artifacts may be regenerated (§8.8).

**Upload screen** (kept from the original app's `UploadScreen`/`UploadComponent`, modernized
per §5):

- Reached via an **Upload button on the main screen**.
- Shows: an instruction card, the **list of sessions eligible for upload** (status
  `NotUploaded` or `Failed`, i.e. processed sessions with an archive; replaces the
  original's scan for `*.zip` files) with a "N sessions ready to upload" count, a progress
  bar, an Upload button, and a Back button.
- Pressing **Upload** starts a sequential batch upload of all listed sessions (each via
  `UploadSessionUseCase`); the progress bar aggregates across sessions, fed by the Ktor
  multipart progress callback (per-session fraction + completed-sessions fraction, as in
  the original).
- Outcome display: on success, a "files successfully uploaded" state; on failure, a
  localized **error message with the reason** next to the affected session — a failed
  session does not stop the batch (remaining sessions still upload; the final state
  reflects partial success). Each session's result is persisted to its
  `upload_status.json` as it completes.
- Uploaded sessions disappear from the list (`Uploaded` is terminal); failed ones remain
  listed, showing the failure reason, until a manual retry succeeds (§5.4, decision 34).

### 8.10 File schemas

All persisted JSON has `@Serializable` models with a `version` field. **Write lifecycle:**
`participant.json` and `examination.json` (with `captureFormat`, `startedAt`,
`configVersion`) are created at **session start**; `examination.json` is updated
incrementally after every task completion via atomic tmp+rename — a crash never loses more
than the current task's answers, and recovery (§8.4) always finds `captureFormat`. Sketches
(normative field sets; exact Kotlin models live in `domain/`):

```jsonc
// participant.json
{ "version": 1, "fields": { "code": "HC001", "sex": "F", … }, "createdAt": "…" }

// examination.json
{
  "version": 1,
  "sessionId": "…", "installationId": "…",
  "protocolName": "Share", "configVersion": "2026-07-01.1",
  "startedAt": "…", "endedAt": "…",
  "captureFormat": { "sampleRate": 48000, "bits": 16, "channels": 1 },
  "recovered": false,
  "interruptions": [ { "sampleOffset": 0, "start": "…", "end": "…", "device": "…",
                       "partFile": "master/session_master.part2.wav",
                       "captureFormat": { "sampleRate": 48000, "bits": 16, "channels": 1 } } ],
  "tasks": [
    { "taskIndex": 3, "type": "VOCAL", "subtype": "PHONATION", "repetition": 1,
      "takes": 3, "skipped": false, "clipFile": "clips/…wav",
      "questionnaireAnswers": null },
    { "taskIndex": 5, "type": "QUESTIONNAIRE", "repetition": 1,
      "questionnaireAnswers": { "question_key": ["answer"] } }
  ],
  "hardware": { "events": [ { "at": "…", "device": "camera", "event": "unavailable_at_start", "detail": null } ] },
  "processing": { "status": "Done", "processedAt": "…", "timelineUsed": "edited" }
}

// timeline_edited.json  (segment-shaped — directly consumable by the cutter)
{ "version": 1, "sessionId": "…", "sampleRate": 48000, "basedOn": "original",
  "segments": [ { "taskIndex": 3, "repetition": 1,
                  "startSample": 1230000, "stopSample": 1710000,
                  "cuts": [ { "startSample": 1400000, "stopSample": 1450000 } ] } ] }
// "cuts" (optional, omitted when empty): global samples, stop exclusive, strictly inside the
// segment, sorted, non-overlapping; the clip is the segment minus its cuts (§8.7, §8.8).

// metadata/upload_status.json  (authoritative, §5.4)
{ "version": 1, "status": "Uploaded", "zipSha256": "…", "uploadedAt": "…",
  "serverResponse": { … },
  "attempts": [ { "at": "…", "outcome": "…" } ], "attemptCount": 1 }

```

`hardware.events[]` entries are `{ at, device, event, detail }` with `device` `microphone` or
`camera`. Known `event` values: `interrupted` and `gain_changed` (microphone), `capture_failed`
(camera, lost mid-take; the only one that affects `videoComplete`) and `unavailable_at_start`
(camera; the protocol has video tasks but no camera was found when the session started, F-109).
Events are history: written once per session, never removed, and kept when a camera is found later.

### 8.11 Session browser

Lists previous sessions (id, patient code, date, processing/upload status, recovered flag);
actions: open editor, reprocess, upload/retry. Metadata must remain loadable at any time;
any session is reprocessable from master + timeline. The rows re-read their status whenever the
screen is returned to (after the editor, processing or upload), so they are never stale.
"Open editor" is disabled for sessions whose upload status is `Uploaded` (terminal, §8.9: an
edit could never reach the server); the component ignores the action for such rows too.

### 8.12 Main screen

The original's layout (§13 decision 36): a title bar with the language flag at the top right,
a centered button column, and the SAMI logo bottom right. Buttons, in order:

| Button | Enabled when | Goes to |
|---|---|---|
| Start the protocol | an active config exists | protocol picker (>1 protocol) or patient info |
| Settings | always | Settings (§3) |
| Get protocol PDF | some protocol declares `protocolInstructionsPdfUrl` | opens that URL in the system browser; with several, a picker of protocol names first |
| Upload | always | upload screen (§8.9) |
| Sessions | always | session browser (§8.11) |

`Get protocol PDF` is the original's manual button, restored 2026-08-22; `Sessions` has no
legacy counterpart and is therefore last. The title is `mainMenu.title`, config-overridable,
defaulting to the original's "Speech examination". Under it, two italic info lines: "Site:
{name}" from the config's `siteName` and "App version: {version}" from the build; each is
left out when its value is missing (§13 decision 54).

Scaling (§13 decision 36's rule that fixed-size legacy layouts are bugs): the buttons fill a
60%-wide column capped at 560dp — about the original's `fillMaxWidth(0.3f)` on a 1920px screen,
without collapsing to stubs on a small one — and the column scrolls rather than clipping once
the window is shorter than it needs. Verified down to 1280×800.

---

## 9. Auto-Updater (simplified)

Kept as a separate `:updater` native executable (GraalVM native-image or Kotlin/Native), but
minimal:

1. `GET /api/version/latest` → `{ "version", "downloadUrl", "checksum" }` (models in `:shared`).
2. If newer than local `app/version.json`: download, verify SHA-256, back up `app/`, replace,
   restore backup on failure. The update package contains the new `app/version.json`.
3. Launch the app via the bundled jlink JRE (`runtime/bin/java -jar app/app.jar`) and exit.
4. Unreachable server ⇒ launch existing app without updating.
5. The updater never touches `data/`.

Install layout: `<install_dir>/{recita[.exe], runtime/, app/, data/}` — built for the two
target platforms, Windows and macOS (macOS distribution requires signing/notarization; a
packaging concern outside this document's scope). Anything beyond this (delta updates,
channels, any UI beyond the update progress window — decision 69) is out of scope.

**macOS (decision 68).** The app is `Recita.app`, whose main executable `Contents/MacOS/recita`
is the updater. `Contents/` also holds `runtime/`, `native/ffmpeg/`, and
`Resources/{updater.properties, seed/}`.
- **Install dir**: `~/Library/Application Support/Recita` holds `app/`, `data/`, `installed.json`
  and the marker. The updater launches java with that as its working directory, so the app needs
  no path changes.
- **`@bundle`**: the running bundle is a component with this special target. Bundle mode only;
  anything else starting with `@` is rejected.
- **Version identity**: a component may carry a `version`, which then replaces the checksum as
  its identity.
- **Seeding**: the bundle's `seed/app` is installed when `app/` is missing or older. It never
  downgrades.
- **Bundle swap**: the new bundle is verified (codesign, team, `recita --self-test`). The old one
  becomes `.Recita.app.backup`, and `open -n <bundle> --args --post-bundle-swap` makes the new
  updater only launch.
- **Launch**: java is `execv`'d, so the process keeps the bundle's identity for the Dock and the
  TCC prompts.
- **Skips**: a release that needs the bundle while it is translocated or read-only is skipped
  whole.
- **All platforms**: nothing is deleted under a meaningful name (rename to
  `.<name>.trash-<uuid>`, then delete), and the marker is written durably before the first rename.

---

## 10. Testing Strategy

### 10.1 Unit tests (pure JVM, no hardware/fs/network)

Config JSON parsing + validation (booleans, discriminators, `${taskIndex}` template check,
lenient enum aliases, `defaultMicGain` range), **config
schema-migration functions**, RichText parsing, participant regex validation, filename
template rendering, task-instance expansion (`nrepetition`), take accept/reject logic,
timeline event compaction, sample-offset arithmetic, edited-boundary validation (inversion,
range, adjacent overlap), processing timeline selection, upload status state machine +
backoff, updater version comparison and backup/restore decision logic.

### 10.2 Integration tests (temp dirs, Ktor MockEngine)

Round-trip persistence of every §8.10 schema; session folder creation; clip cutting from a
bundled test WAV with known sample offsets (assert exact sample boundaries); resampling path;
waveform downsampling; zip creation incl. manifest hashes and exclusion list; **crash
recovery: run `RecoverSessionsUseCase` against fixture sessions containing a `.partial.wav`
+ uncompacted JSONL and assert reconstructed header, compacted timeline, `recovered` flag**;
config fetch/upload against `MockEngine` (success, invalid installation ID, HTTP errors,
network failure → queue, retry/backoff); atomic config write (no partial file after
simulated failure); single-instance lock.

### 10.3 UI tests — simulated click workflows

This is a first-class requirement. Approach:

- **Framework:** Compose UI Test for Desktop (`compose.uiTest` / `runComposeUiTest`,
  JUnit 5). CI runs headless with Skia **software rendering** (e.g. `-Dskiko.renderApi=SOFTWARE`
  plus a virtual display where required) — this must be part of the CI setup from day one.
- **Test tags:** every interactive composable gets a stable
  `Modifier.testTag("screen.element")`, e.g. `task.startButton`, `task.nextButton`,
  `calibration.confirmButton`, `patientInfo.field.code`. Tags are constants in a single
  `TestTags` object shared by prod and test code.
- **Full fake container:** `AppContainer` is constructable with all fakes
  (`FakeContinuousSessionRecorder` synthesizes PCM data, levels, and a `writtenSamples`
  counter that advances with `FakeClock`; `FakeConfigApi` serves a fixture config JSON;
  temp `AppDirectories`; **deterministic test dispatchers** via the injected
  `CoroutineDispatchers`, §5.2). UI tests set the real `RootComponent` content and drive it
  purely through clicks. Note there are **two clocks to coordinate**: the Compose test `mainClock`
  (animations/recomposition) and the injected `FakeClock` (domain time/sample counter);
  scenario helpers advance both together.
- **Desktop input:** pointer interactions use `performMouseInput` (click, press-drag-release
  for editor boundaries) — not `performTouchInput`.
- **Workflow scenarios** (the core suite):
  1. *Happy path:* launch → home → start protocol → fill patient fields → calibration confirm
     → for each task: Start → advance clocks → Stop → Next → processing completes → summary
     shows all clips → upload (MockEngine) succeeds. Assert the session directory contents,
     ZIP contents, and manifest afterwards.
  2. *Repeat flow:* two-repetition task, three takes each → assert 6 takes in the timeline,
     2 exported clips cut from takes 3 and 6.
  3. *Validation:* invalid visit number blocks continuation, error text shown.
  4. *Editor flow:* with `enableEditor: true`, drag a boundary via `performMouseInput`,
     accept, assert `timeline_edited.json` and that reprocessing uses it; also assert that
     an untouched pass writes no `timeline_edited.json` and exports identical clips.
  5. *Offline config:* no network + cached config → app usable; no cache → blocking screen
     (rendered from bundled fallback strings).
  6. *Device loss:* fake recorder signals `Interrupted` mid-take → dialog → select new fake
     device → resume → redo take → assert gap events and auto-rejected take in the timeline.
  7. *Questionnaire-only protocol:* no calibration screen, no master WAV created, answers in
     `examination.json`; assert the archive contains only the JSON files + manifest (§8.8).
  8. *Batch upload:* two eligible sessions, MockEngine fails the first and accepts the
     second → assert the error reason is shown for the first, the second still uploads,
     both `upload_status.json` files are correct, and the uploaded session leaves the list.
- Component-level tests (no Compose) remain the cheaper layer: instantiate a component with
  fakes, call its methods, assert state `Value`/`Flow` — see the existing
  `RecorderComponentTest` as the pattern.

### 10.4 Conventions

- Every bug listed in §4 gets a regression test in the rewrite.
- New features require: unit tests for logic, a component test for state, and — if the flow
  changes — an update to a workflow scenario.

---

## 11. Error Handling

Structured sealed error types per subsystem, mapped to localized user messages; technical
detail goes to `logs/app.log` (kotlin-logging + Logback). **Log lines must never contain
participant data** (patient code, field values, questionnaire answers) **or the installation
ID** (it acts as a bearer credential) — sessions are referenced by `sessionId` only. Nor session folder names or
paths (they embed the patient code): log take/master file names (`task00_rep01_take01.mjpeg`) or `sessionId`s, and exceptions as class + path-redacted message
(`describeError`). **Clip names and archive names are participant data too**: a clip name is rendered from `recordingsFileName` (patient fields, installation ID, site name) and the ZIP is `<PatientCode>_<SessionId>.zip`, so never log either; log the source take file name and the task index / repetition instead. Network paths log one line per call (listed in §5 of `docs/dev/server-upload-integration.md`); the log sender (§13 decision 66) logs counts only, never file names or paths. Never surface raw keys, stack traces, or placeholder text in
the UI.

Error taxonomy (normative, inlined from the old plan):

- **AudioError:** microphone unavailable/ineligible, recording start failed, device lost
  mid-session (§8.5), unsupported format with no fallback.
- **StorageError:** insufficient disk space (preflight and mid-session), disk write failure,
  missing or corrupt session metadata, waveform generation failure, clip export failure,
  ZIP creation failure, lock acquisition failure (second instance).
- **ConfigError:** installation ID rejected by server, network unreachable with no cache,
  schema version unsupported, config validation failure (bad discriminator, non-unique
  filename template).
- **UploadError:** network unavailable, server rejected submission, checksum mismatch,
  retry limit reached.
- **Updater:** version check unreachable (proceed without updating), download
  failed/incomplete, download stalled/timed out (treated as a download failure), checksum
  mismatch (discard, keep current), replacement failure
  (rollback), app failed to launch post-update (restore backup on next run).

---

## 12. Repository Conventions for AI Agents

- **Modules:** product code in `:app` under `org.example.app`; packages `domain/`,
  `infrastructure/`, `navigation/` (Decompose components), `ui/` (composables only).
- **Build/test:** `./gradlew :app:test` (JUnit 5), `./gradlew :app:run` to launch.
- **Current state:** the repo contains a working skeleton — `RootComponent` with Home and a
  demo Recorder screen, `AudioRecorder` port + `JvmAudioRecorder`, `FakeAudioRecorder`, and
  one component test. Extend this skeleton toward §5; the demo `RecorderComponent` will be
  replaced by the session/task components.
- **Dependency injection:** manual, via `AppContainer` only. Do not add a DI framework.
- **Serialization:** kotlinx.serialization for every persisted or transferred JSON; all
  formats defined here get `@Serializable` models with `version` fields; ISO-8601 UTC
  timestamps.
- **No display literals in UI code** (keys + bundled fallback table only, §7), no
  `Preferences`, no singletons holding state, no `TODO()` in reachable branches, no
  participant data in logs.
- When the config schema changes, update `docs/Task_Configuration_JSON_Spec.md` and the
  parsing tests in the same change.

---

## 13. Resolved Decisions and Remaining Open Questions

**Resolved (2026-07-01):**

1. **Config fetch:** on start the app sends a GET request containing the set installation ID
   and the server returns the configuration JSON. The exact endpoint path will be specified
   later; code against the `ConfigApi` interface so the URL is a single configuration point.
2. **Installation-ID validation:** performed by the server during that same request (error
   response for unknown/disabled IDs). No separate registration step.
3. **Upload payload:** the session ZIP only; the master recording is included inside the ZIP.
4. **Questionnaire answers:** stored inside `examination.json`, uploaded within the ZIP.
5. **Mic disconnection:** continue with gap — examiner reconnects/reselects a device, the
   interrupted take is auto-rejected and redone; gap recorded in timeline + examination
   metadata (§8.5).
6. **Questionnaire/info-only protocols:** skip calibration and record no master WAV (§6.2).
7. **Session length:** maximum expected 30 minutes (soft limit with warning) (§8.1).
8. **Upload authorization:** anyone with the app and a valid assigned installation ID can
   upload; the ID is validated server-side on each upload. No separate credential (§8.9).
9. **Repetitions:** each repetition is a separate task instance; every one can be re-tried
   via Repeat when enabled; only the last take per instance is cut out, earlier takes remain
   in the master recording (§8.3).

**Resolved (2026-07-02, second review round):**

10. **Target platforms: Windows and macOS** (§1).
11. **Upload is once-only:** after a successful upload the session cannot be uploaded again —
    the server rejects the `sessionId`, and `Uploaded` is terminal in the app (§8.9).
12. **Bundled fallback strings are English** (§7).
13. **An untouched editor pass does not count as edited** — no `timeline_edited.json` is
    written; `timelineUsed` stays `original` (§8.7).
14. **Session folder dates use clinic-local time**; JSON timestamps remain UTC (§8.2).
15. **No 30-minute warning:** session length is unbounded in the UI; 30 minutes remains a
    sizing assumption only (§8.1).
16. **Upload UX follows the original app:** Upload button on the main screen → upload
    screen listing sessions ready for upload → Upload starts a sequential batch with
    aggregated progress → success message or per-session localized error reason (§8.9).

**Resolved (2026-07-03, Phase 1 implementation review):**

17. **Recorder failures are reported via state, not exceptions:** `startMonitoring`/
    `startWriting`/`resume` never throw on device/format/IO failure; they set
    `state = Failed(error)` (or `Interrupted`). Callers observe `state` (§5.3.1).
18. **Partial-file naming:** the staging file for any master (part) file is derived by
    stripping the `.wav` suffix and appending `.partial.wav`
    (`session_master.part2.wav` → `session_master.part2.partial.wav`) (§8.4).
19. **Part finalization on interruption:** when the device is lost, the abandoned part is
    finalized (final header patch + atomic rename) immediately at interruption time, not at
    session stop — a crash during the gap leaves only valid, non-partial part files (§8.5).
20. **`writtenSamples` across parts:** one continuous frame counter across all master parts,
    including a format-changing device swap. Per-part local offsets are derived by
    subtracting the counter value at the enclosing `RECORDING_INTERRUPTED`/`RESUMED`
    boundary; cutting always operates per part (§8.5), so no cross-rate global time
    interpretation is needed.
21. **`TAKE_REJECTED` events carry an optional `reason`** (`EXAMINER_REPEAT` for a Repeat
    press, `DEVICE_LOST` for the §8.5 auto-reject); all other event types leave it null (§8.3).
22. **`taskIndex` is 0-based** in all persisted data and domain models (position in the
    expanded instance list); UI-facing "task N of M" numbering renders `taskIndex + 1`.
23. **VIDEO tasks are navigable** (amended 2026-08-22; they were previously excluded from the
    expanded task-instance list entirely). They occupy a `taskIndex` like any other type and
    share VOCAL's Start/Stop/Repeat state machine, with these differences:
    - **Capture is per take, not continuous.** Audio remains the single source of truth for
      session time; video owns no clock and has no part files or device-loss resume path.
    - **The camera is open only while a VIDEO task screen is shown** (amended 2026-08-23; it was
      briefly opened once at session bootstrap). It opens on entering the screen and is released
      on leaving, so the device's indicator light is off during every unrelated task — a
      participant who consented to video for one task should not face a lit camera through the
      questionnaire — and the bus shared with the USB microphone carries no UVC isochronous load
      for the rest of the session. Screens are reference-counted rather than tracked by a
      boolean, because Decompose may create the incoming child before destroying the outgoing
      one; the count is correct under either ordering and keeps the camera open across the
      consecutive screens of a repeated VIDEO task. The PTZ controller is scoped the same way,
      so no COM handle outlives the screen. Entering a screen therefore starts a brief window in
      which the camera is not yet previewing: Start is refused and the screen says so, enforced
      in the component and not only by the disabled button.
    - **Any UVC camera works, not just the PTZ model.** Devices are enumerated and selected by
      the saved `cameraDeviceId` (falling back to the first eligible one); nothing keys off a
      camera name, unlike the original app's hardcoded `"PTZ Pro 2"`. Both the enumeration and the
      selection belong to `SessionComponent.bootstrap()` (amended 2026-08-27), which already owns
      the camera and is already asynchronous. `RootComponent` used to enumerate and choose, but it
      does so from a Decompose `childFactory`, which runs on the Swing EDT — and listing cameras
      spawns ffmpeg and waits for it. Bootstrap is off the EDT and completes before the first task
      screen exists, so nothing downstream, including the per-screen PTZ controller, has to cope
      with an unresolved device. Enumeration happens once per session, and only for a protocol that
      has a VIDEO task. A requested resolution the
      camera cannot produce is a hard *open failure* rather than a silent downgrade, so the
      camera is asked what it supports (`-list_options` on dshow; AVFoundation prints its modes
      when refusing one) and its own best mode is tried first — ranked MJPEG-capable first, then
      closest to 1080p, so an unusual sensor is used at its native size instead of being dropped
      to a standard rung. Fixed rungs (1080p, 720p, 480p, then no constraint at all) follow, so
      an unreadable listing still recovers. Each resolution is tried as MJPEG passthrough before
      letting ffmpeg encode, **but only on DirectShow** (amended 2026-08-27): AVFoundation accepts
      `-vcodec mjpeg` and then labels raw `uyvy422` frames as mjpeg, so the copy path emitted about
      100 MB/s containing no JPEG at all and could never succeed — one wasted first-frame timeout
      per resolution. macOS therefore goes straight to the encoding rung.
      The **output frame rate is constrained explicitly** (amended 2026-08-27). Left to itself
      ffmpeg matches the input's declared rate, and AVFoundation declares `1000k tbr` for a camera
      whose rate it could not estimate, so it duplicated frames to fill it: 1080p30 was delivered
      at roughly 1100 fps and 20 MB/s with ffmpeg taking nine of twelve cores, which presented as
      the VIDEO screen freezing with nothing logged, since nothing had failed. It also wrecked the
      recordings: a 30-second take was ~34,000 duplicated frames and ~645 MB, and plays back as
      nineteen minutes of slow motion. A *constant* rate is the only correct choice here, because
      the elementary stream carries no timestamps of its own, so whatever rate it was written at is
      implicit and has to be a single known number.
      Because that rate is the only thing describing playback speed, every started take is recorded
      in `examination.json` as a `videoTakes[]` entry carrying its file and its `captureFormat`
      (added 2026-08-27). Per take, not per session: each take is its own file, the camera is
      released with the last VIDEO screen and renegotiated on the next one, and a rung is capped to
      its mode's own ceiling, so two takes in one session can legally differ. The entry is written
      when the take opens, so a crash mid-take still leaves the rate on record. The reported rate is
      the one `-r` enforced rather than the one the camera advertised, so it always describes the
      file rather than the device.
      **Processing remuxes the kept take to MP4** (added 2026-09-30, §8.8). For every filming
      instance, the last stopped take (the same take whose audio is cut) becomes
      `clips/<recordingsFileName>.mp4`, next to its audio clip, via
      `ffmpeg -f mjpeg -framerate <videoTakes[].captureFormat.fps> -i <take> -c:v copy`. That is a
      stream copy: no decode or encode, and no frame dropped or duplicated, because
      cheek-movement analysis measures the frames themselves. The frame count of the MP4 is
      checked against the source's (counted by `MjpegFrameSplitter`), and a mismatch fails
      processing. A half-written final JPEG from a crash is cut off by `-frames:v`. Rejected
      takes are not exported. The raw `video/*.mjpeg` takes stay on disk and are **excluded from
      the ZIP**, since the MP4s carry the same bytes. Frames are timed at a constant `n / fps`
      because the stream has no timestamps: a camera that delivered fewer frames than it
      advertised therefore plays slightly fast, with every frame present. Older notes about a
      consumer having to remux apply only to the raw files.
      The mode actually negotiated is read back from ffmpeg's stream
      banner and is what the remux uses — recordings carry no timestamps of their own, so a
      wrong frame rate would alter playback speed.
      A rung that streams past a byte budget without yielding a single frame is abandoned at once
      rather than waiting out its timeout: at that volume the pipe is carrying something that is
      not an MJPEG stream, and reading more of it only costs the reader and the frame splitter.
    - **Recording is a subprocess, not a library.** One bundled `ffmpeg` demuxes the camera and
      does nothing else — no decode, scale, encode or mux. The camera's own MJPEG frames are
      copied to `video/<task>_<rep>_<take>.mjpeg` as a bare elementary stream, and remuxed into
      a playable container during processing. A capture fault therefore kills a subprocess, not
      the JVM and the audio session with it.
    - **Java decides which frames are recorded**, so Start and Stop land on exact frame
      boundaries with no process restart and no spawn latency at the press.
    - **The preview never back-pressures capture.** Frames reach the UI through a conflated
      slot; a slow screen misses frames, while the file gets every one. Blocking the reader
      would stall ffmpeg's pipe write and drop frames at the camera itself. The JPEG decode also
      runs on a background dispatcher, never the EDT (amended 2026-08-27): on the UI thread it
      competed directly with input handling and rendering, so a capture arriving faster than
      expected degraded into an unresponsive window instead of a dropped frame.
    - **The ffmpeg binaries ship outside `app.jar`**, in `<install_dir>/native/ffmpeg/`, so the
      updater does not re-download ~25 MB of unchanged natives with every app release (§9).
    - **PTZ is Windows-only and unreachable elsewhere.** `AppContainer.ptzControllerFactory` is
      the sole site permitted to name a platform implementation, so the COM classes are never
      loaded off Windows rather than merely never called; a `havePTZ: true` task renders no
      controls there. Enforced by `PtzPlatformIsolationTest`.
    - **A VOCAL task can film too** (added 2026-09-30). Its `recordVideo` flag films each take
      alongside the audio, sharing all of the VIDEO machinery above: the same per-screen camera
      refcount (a filming VOCAL screen counts as a video screen, so the camera stays open across
      a VOCAL-with-video → VIDEO transition), the same file naming and `videoTakes[]` entries.
      A small preview sits beside the `indicatorType` widget (decision 60), and there is no
      PTZ: the controller is
      only built for a `VideoTask`. Audio is what the task exists for, so the camera may delay it
      but never prevent it. Start is refused while the camera is still opening, as for VIDEO, but
      no camera, a `Failed` camera, or one still not previewing 10 s
      (`DefaultTaskComponent.CAMERA_WAIT_TIMEOUT`) after the screen opened switches the screen to
      audio only, and Start records without video. A camera failure mid-take stops only the video;
      the audio take is not rejected, unlike VIDEO's `CAPTURE_FAILED`. A camera that comes up after
      the fallback films the next take, because the session films only a previewing camera. A
      take without a `videoTakes[]` entry was therefore recorded audio only.
24. **RichText edge semantics:** an unresolved `{placeholder}` renders literally (visible
    failure, consistent with §7's key-fallback philosophy).
25. **Config fetch timeouts:** 15 s request / 10 s connect are the confirmed defaults for
    `ConfigApi` until the real server contract says otherwise.
26. **Legacy `_b`/`/b` markup support removed entirely (2026-07-03):** `<bold>`/`<italic>`
    tags are the only markup; legacy markers are not detected, not converted, and render as
    literal text. Configs must be authored in tag syntax. (Supersedes the auto-convert
    behavior originally specified in §6.2/§7 and the conversion semantics in decision 24.)

27. **Disk-preflight sizing:** required free space = 2× the worst-case master size computed
    from the negotiated format (30 min × bytes/s), minimum 1 GiB at the target format
    (§8.1); no-master (questionnaire/info-only) sessions require a 10 MiB minimum.
28. **Per-part capture format:** each `interruptions[]` entry in `examination.json` records
    the new part file and its negotiated `captureFormat`; §8.4 recovery rebuilds a partial
    part file's header from the format of *that part* (last interruption entry), falling
    back to the session's top-level `captureFormat` only for part 1.

29. **Config refresh result semantics:** an explicit server rejection
    (`InstallationIdRejected`, `SchemaUnsupported`, `ValidationFailed`) reports as a refresh
    *failure* regardless of whether a cached config remains active; only transport failure
    branches on cache presence (`OfflineUsingCache` vs `NetworkUnavailableNoCache`, §6.1
    pt 4). The UI checks `activeConfig` separately to know whether the app is still usable.
30. **Migrated caches:** applying a schema migration to a stale cached config currently
    happens in-memory per startup (acceptable while no migrations exist). When the first
    real migration ships, the migrated config must be persisted back to the cache in the
    same change.

31. **Questionnaire answer validity (§8.6):** `SINGLE_CHOICE` requires exactly one
    selection; `MULTIPLE_CHOICE` accepts zero or more; `OPEN` is valid when its regex is
    absent or matches. Repeat rejects the current take and immediately opens a new one.
    Device loss auto-reject is written by `TaskComponent`; the session-level
    `RECORDING_INTERRUPTED`/`RESUMED` events and `interruptions[]` bookkeeping have a single
    writer, `SessionComponent`.

32. **16-bit PCM end to end:** format negotiation (§5.3.1) only considers 16-bit PCM
    candidates; a device offering no 16-bit PCM format is reported ineligible. Processing,
    waveform, and level metering are 16-bit-only by design — no other bit depth ever enters
    the pipeline. Resampling is linear interpolation (speech-adequate, documented);
    downmix is channel averaging.

33. **Edited timeline is complete:** when the editor writes `timeline_edited.json` (only
    after at least one boundary moved, decision 13), it writes the **full segment list for
    every VOCAL task instance**, not only touched segments. Processing treats a missing
    segment as a fatal planning error rather than falling back to the original timeline —
    a half-written edited timeline must never silently mix sources. Exports always target
    `CaptureFormat.PREFERRED`; single-part masters go through the same `convert()` path
    as multi-part ones.

34. **Manual-only upload (2026-07-03, supersedes the UploadWorker design):** upload is
    always initiated by the examiner from the upload screen. No background worker, no
    automatic retries, no backoff, no `upload_queue/queue.json` — the screen lists eligible
    sessions (archive present, status `NotUploaded`/`Failed`) computed from session
    metadata; progress is shown during upload; failures display a localized reason and the
    session remains listed for manual retry; `Uploaded` sessions leave the list (terminal,
    decision 11).

35. **Interrupted uploads are retryable:** an `Uploading` status encountered when computing
    the upload screen's list (decision 34) can only be a leftover from a crash/kill during
    a previous upload — the session is treated as `Failed` ("interrupted") and listed as
    eligible for manual retry. No file rewrite is needed; the next attempt overwrites the
    status through the normal state machine.

36. **UI is 1:1 with the legacy shareapp (2026-07-03, supersedes "look and feel only"):**
    screens that existed in the original app must look identical to it — the legacy UI is
    production-tested and its visual design is adopted wholesale. Legacy composable code may
    be copied and adapted (visual layer only — §4's logic bugs must still never be copied),
    tweaked, and bug-fixed. Screens with no legacy counterpart (processing progress, session
    browser, editor refinements) follow the same visual language, drawing directly from the
    copied legacy screens. Anything in the legacy UI that prevents proper screen scaling
    (fixed pixel sizes, non-responsive layouts) is a bug to fix, not a look to preserve.
    The Phase 2 screens already built must be restyled to match.

    Addendum (2026-07-16): the Task and Calibration screens are copied from the legacy
    Material3 composables verbatim; they were kept under a screen-scoped
    `ShareLegacyM3Theme` (legacy colors/typography/shapes literally) until 2026-08-22 — see
    the second addendum below. The legacy 3-button task row is kept by mapping this app's state machine
    onto it: the Start→Stop→Again button carries the testTag of its current role, and the
    next-task button doubled as Skip (tag `task.skipButton`) on an unrecorded skippable task
    (the legacy app had no skip); Skip is now a separate outlined button in the empty prev slot,
    with a confirmation (§8.6). The legacy post-stop take waveform is not reproduced from
    take audio — that isn't available to the UI during a session (single master WAV; takes
    are cut in processing). Since decision 61 the indicator's level trace stands in for it.
    The legacy prev-task button (default-hidden behind its `showBackButton` preference) is
    an empty layout slot; there is no task back-navigation. Since 2026-07-16 the whole UI is
    Material3 (user request): the app-wide `ShareTheme` was converted from Material2 with
    its former M2 slots mapped onto M3 at identical sizes, and the `compose-material`
    dependency was dropped.

    Addendum (2026-08-22, user request): `ShareLegacyM3Theme` was deleted and `ShareTheme` is
    now the app's only theme — both were already Material3, and the two files' color schemes
    agreed on every slot the screens read. The Task/Calibration call sites were remapped onto
    the same-size `ShareTheme` slot rather than keeping the legacy slot *names*, which the
    legacy file used inverted (`bodySmall` 18sp > `bodyMedium` 20sp > `bodyLarge` 16sp,
    `displaySmall` 12sp). The one intended visual change is that those screens' button labels
    drop from the legacy 30sp `labelMedium` to `ShareTheme`'s 18sp `labelLarge` — the M3
    button slot every other screen already renders — which the §13/36 scaling rule wants
    anyway (30sp text is what forced the legacy's fixed 350dp buttons). Body, instruction,
    title and error text keep their sizes to within 3sp.
    **That last point is superseded by decision 42 (2026-08-22):** measured against the
    original's screenshots the 18sp labels read wrong, so the legacy screens went back to
    large regular-weight labels — without resizing the shared scale, which is what this
    addendum was protecting.

37. **Example-audio location (interim, superseded by decision 51):** `audioExamplePath` from
    the config resolved relative to `AppDirectories.configDir`. The legacy Roboto fonts are bundled as classpath
    resources (the original's working-directory `File` loading was a packaging bug, fixed
    per decision 36); the material icon packs are bundled since 2026-07-16
    (`material-icons-extended` 1.7.3, the final release of the icon artifacts) — the legacy
    task/calibration icons render 1:1.

38. **Updater edge semantics (Phase 4):** the version-check endpoint comes from a CLI arg
    or `updater.properties` beside the install dir (placeholder until open q1 resolves).
    A missing/unparseable local `app/version.json` is treated as "update needed" when the
    server offers any parseable version — a broken app dir self-heals from the server
    rather than being preserved. Failed-launch recovery uses an `update_pending.json`
    marker in `<install_dir>` (never `data/`): written after a package swap, deleted by
    the app once startup succeeds, and a marker still present on the next updater run
    triggers backup restore.

39. **Two meter ballistics, one formula (2026-08-17):** the recorder exposes `levels`
    (~300 ms window) and `fastLevels` (~40 ms, one value per capture chunk). Same
    computation (peak since decision 63, RMS before), same `LevelMeter` class, only the release
    window differs, so §5.3.1's "one
    formula" property holds. Calibration and every threshold decision read `levels` — an
    in-range judgment needs a value that holds still while someone speaks. The CIRCLE and
    WAVEFORM task indicators read `fastLevels`: WAVEFORM plots a history, and a 300 ms window
    sampled every 50 ms makes neighbouring points share most of their energy, smearing the
    envelope; CIRCLE animates through a `spring`, which already smooths. The windows are the
    two constants in `LevelMeter` (`DEFAULT_WINDOW_MS`, `FAST_WINDOW_MS`).

40. **The editor's position line tracks rendered frames, not written ones (2026-08-17):**
    `AudioPlaybackService.positionSamples` previously reported frames handed to the output line,
    with the same bounded-skew argument §5.3.1 makes for the recorder's `writtenSamples`. That
    argument does not transfer: writes return immediately until the line's buffer fills, so the
    reported position jumped ahead by the whole buffer (0.25-0.5 s, device-dependent) the moment
    playback started and stayed there — plainly visible in §8.7, where the line is drawn straight
    onto the waveform. `PlaybackLine` now exposes `framePosition()`
    (`SourceDataLine.getLongFramePosition`), `JvmAudioPlaybackService` publishes from it, and the
    buffered tail is played out with a polling loop instead of a silent `drain()` so the line
    keeps moving to the end. Lines that cannot report a position (test fakes) return
    `UNSUPPORTED_FRAME_POSITION` and fall back to written-frame counting. The recorder side is
    unchanged — nothing draws `writtenSamples` against a waveform.

41. **Editor screen redesigned, position line is also a cursor (2026-08-17):** §8.7's screen is
    a full-height waveform panel (ruler, lit waveform lane, start/end/length/position readouts)
    with one control row — play sits next to previous/next/accept rather than above them. Two
    behavioral additions: clicking the waveform seeks (`EditorComponent.onSeek`, clamped to the
    visible window; restarts playback when playing, otherwise parks the line and the next play
    resumes from it), and the line stays visible when stopped instead of being masked by
    `isPlaying`. `State` gained `sampleRate` so the UI can label times. This screen is
    deliberately **not** legacy-1:1 (§13 decision 36): the legacy editor is two icon buttons over
    an unlabelled canvas, and the user asked for an audio editor.

42. **Legacy screens re-matched against the original's screenshots (2026-08-22, user
    request; supersedes the button-label part of decision 36's second addendum):** the main,
    calibration and task screens were compared side by side with captures of the running
    original (`docs/olds_share_screens/`) and the remaining gaps closed.

    - **Button labels go back up.** 36's addendum had dropped them from the legacy 30sp
      `labelMedium` to `ShareTheme`'s 18sp `labelLarge`, calling that the one intended visual
      change. Against the screenshots that reads as a different app, so the three legacy
      screens now ask for large regular-weight styles explicitly, via two helpers in
      `ui/ShareTextStyles.kt` (`screenTitleTextStyle`, `actionButtonTextStyle`). The shared
      scale is untouched, so the denser non-legacy screens keep 18sp buttons — which is what
      36's addendum was actually protecting. The scaling rule still holds: the large labels
      sit in weighted/capped layouts, not the legacy's fixed 350dp buttons.
    - **Regular weight, not bold.** `materials/Typography.kt` set no font weight anywhere, so
      every legacy screen rendered regular; `ShareTypography` had added Bold to the headline
      and label slots. Titles and action labels on these three screens are back to regular.
    - **Card color was a theme gap, not a legacy detail.** M3 `Card` reads
      `surfaceContainerHighest`, which neither color scheme defined, so instruction cards
      rendered in Material's purple baseline instead of the legacy blue-gray. The whole
      surface-container ramp is now defined in both schemes (light `surfaceContainerHighest`
      = `surfaceVariant` = `0xFFDCE3E9`, the legacy card color). This fixes every `Card` in
      the app, not only these screens.
    - **Original labels restored:** `action.start`/`action.stop`/`action.repeat` are
      `START`/`STOP`/`Retry task` (only the task screen uses them), `task.numberOfTotalLabel`
      is `Task {n}/{total}`, and calibration got its own `calibration.continueButton`
      ("Continue") rather than changing `action.next`, which the editor uses for
      "next segment".
    - **Deliberately not matched:** the app keeps Roboto (the fonts the legacy shipped but
      failed to load — it used relative `File` paths, §13/36's scaling-bug rule), so glyphs
      differ slightly from screenshots rendered in the platform default sans.

43. **The main screen's language flag is restored (2026-08-22, user request):** §7's flag-icon
    switcher lives where the original put it, top right of the main screen, in addition to the
    Settings dropdown. `RootComponent.onLanguageSelected` merges the choice onto the saved
    `AppSettings` (so `micDeviceId`/`installationId` survive) and re-publishes `localization`;
    `MainMenuComponent` forwards to it, keeping `MainMenuContent(component, localization)` the
    same shape as every other screen. The available languages and the current one already
    reach the UI through `UiLocalization`, so no new state was added for rendering.

44. **Microphone level: `defaultMicGain`, the Settings slider, and `defaultMicName` wired
    (2026-09-07, user request).** The legacy Settings screen had a 0–100 level slider under the
    microphone dropdown, driven through a bundled `SetVol.exe`; it is restored without the binary.
    - **Mechanism.** The `TargetDataLine` the recorder opens has no volume control on Windows
      (DirectSound), so the level is set through Java Sound's separate *port* mixer, named
      `Port <device name>` (winmm mixer API → endpoint volume on Windows; CoreAudio on macOS).
      Its input ports carry a linear 0.0–1.0 `Volume` `FloatControl`, which is the 0–100 level the
      Windows sound panel shows; every volume control on every *input* port of the matching mixer
      is written, output ports never, and ports named like `Mic Boost` are skipped — a boost is a
      preamp the sound panels show separately (and ALSA's has three steps), not the level.
      Reading takes the finest-grained control. Port: `AudioInputGainControl` (domain) →
      `JvmAudioInputGainControl` (infrastructure); `MicGainApplier` owns the precedence rule.
      Contingency if a deployment's port exposes no volume control: reintroduce the SetVol
      approach behind the same port interface.
    - **Precedence.** A level set on the Settings slider (`AppSettings.micGain`) wins and applies
      to whichever device is opened; otherwise the config's `defaultMicGain`, but only for the
      device whose name matches `defaultMicName`; otherwise the OS level is left alone.
    - **Single trigger: every device open.** `MicGainReapplyingRecorder` wraps the session
      recorder (wired once in `RootComponent.buildSessionChild`) and applies the level before
      `startMonitoring`/`resume` — session bootstrap, a calibration-screen device switch and a
      device-loss resume. Deliberately *not* at app start or on config refresh: a refreshed config
      takes effect for the next session like every other field (§6.1 pt 5), and re-applying at
      each open also covers a replugged USB microphone whose level Windows reset. The Settings
      slider additionally applies its value on release, so the examiner sees the effect at once.
    - **`defaultMicName` is a model string, matched against name + description (amended
      2026-09-07).** Java Sound names the same USB device differently per platform — Linux
      `CODEC [plughw:3,0]` (ALSA card id + slot), Windows `Microphone (USB audio CODEC)`, macOS
      `USB audio CODEC` — so a name is no cross-platform key. The USB product string is: it sits
      in the name on Windows/macOS and in the description on Linux (`Direct Audio Device: USB
      audio CODEC, …`), so `AudioInputDevice` now carries `description` and `MicNames.matches`
      treats the configured value as a case-insensitive substring of name + description. This
      identifies a model, not a unit — two plugged-in devices of one model both match, first
      eligible wins.
      **Windows truncation.** JDK-7116070 (closed "External", never fixed): capture-device and
      port-mixer names are cut to 31 characters on Windows (`DirectSoundCaptureEnumerateW`
      descriptions and `MIXERCAPS.szPname` are bounded by `MAXPNAMELEN`); playback names are
      not. A cut can land inside the model string (`Microphone (Sennheiser USB head`), so a
      31-character name also matches when it ends with a prefix of the model string that keeps
      at least half of it and at least six characters. The legacy app worked around the same bug
      by comparing 31-char prefixes against SetVol's full-length list.
      **Device → port pairing is a separate rule** (`PortMixers.belongsTo`): the port mixer is
      `Port <same name>` on Windows/macOS, but `Port <card id> [hw:<n>]` against
      `<card id> [plughw:<n>,<d>]` on ALSA — name equality alone never paired them on Linux.
    - **`defaultMicName` is now read.** It was decoded and never used; it is the fallback in the
      session's device chain (saved `micDeviceId` → device matching `defaultMicName` → first
      eligible → first) and the target of `defaultMicGain`. `ConfigValidator` rejects a
      `defaultMicGain` outside 0..100.
    - **Settings screen.** The slider (`settings.micGainSlider`, value label, disabled until the
      selected device's level has been read — the legacy `micSliderEnabled`) sits under the
      device dropdown and shows the level *read from the device every time the screen opens*
      (amended 2026-09-07: it used to show the saved override or config default first, so a
      change made in the OS sound panel never appeared; those are now only the fallback while
      the level is unreadable — what a session applies is unchanged); a "Use configured default (N)" button appears only while a local override
      exists and the config has a level for that device. `settings.micGain.hint` is an empty
      built-in a config may fill (the legacy "recommended level is 63" line). Side fix in the same
      function: `SettingsComponent.persist()` now merges onto the saved settings instead of
      rebuilding them, so `cameraDeviceId` no longer disappears on any Settings edit.
    - **Verification on the target OS.** `./gradlew :app:listAudioPorts` lists every mixer with
      its name length (31 = truncated) and each port's controls; `-Pset="<device>:<percent>"`
      applies a level so the mechanism can be checked against the Windows sound panel.

45. **Config fetch by site token; installation ID is a generated device ID (2026-09-27,
    config alignment row 1).** `ConfigApi` calls the web backend's `GET /site-config/{token}`
    (`WEB_SERVER_BASE_URL`, token in the URL path, URL-encoded) with the site's `access_token`,
    stored as `AppSettings.siteToken` and edited in Settings. `AppSettings.installationId` is no
    longer typed: `InstallationIdProvider` generates a UUID on first use (an ID saved by an
    older version is kept) and Settings shows it read-only. Session start reads it through the
    provider, so it lands in `examination.json`, the upload form and filenames. Uploads still go
    to the mock server (`DEMO_SERVER_BASE_URL`) keyed by `installationId` until the web has an
    upload endpoint (phase B, which will also send the site token — done in decision 62). `ConfigError`
    `InstallationIdMissing/Rejected` became `SiteTokenMissing/Rejected`, plus `SiteDeactivated`
    and `RateLimited`. Closes the config half of open question 1.
46. **Protocols carry their `project` (2026-09-27, config alignment row 3).** The web lists
    `protocols[]` flat, each with its parent project's name in `project`; one protocol linked to
    several projects appears once per project. `Protocol.project` (optional) drives the picker,
    which groups buttons under a heading per project (no heading when absent). Identity is name +
    project: `Examination.protocolProject` records it and processing resolves the snapshot's
    protocol with `RemoteConfig.findProtocol(name, project)` (null project = name only, for older
    sessions). The "Get protocol PDF" list shows one entry per name + URL, labelled with the
    project when the entry belongs to exactly one.

47. **Settings keys and calibration outside protocols (2026-09-27, config alignment rows 4/5).**
    The top level carries `defaultLanguage`, `languages`, `defaultMicName`, `defaultMicGain`,
    `enableEditor`, `indicatorType` and the new `useCalibration`, applied as sent (the existing
    local overrides — Settings language and mic level — are unchanged; `useCalibration` has no
    local switch). `CalibrationTask` and the "CALIBRATION before first VOCAL" validation rule
    are removed (no compatibility kept — the app had not shipped): `SessionComponent` shows
    calibration when `useCalibration` and the protocol has a VOCAL task, otherwise starts the
    master recording straight after bootstrap. The target band moved to the local
    `AppSettings.optimalLoudness` (settings.json only, default `[0.2, 0.5]`); title and
    instructions are the built-in `calibration.title`/`calibration.instructions` (overridable by
    config strings). `taskIndex` now starts at 0 for the first real task. `defaultMicGain` stays
    an integer 0..100 — the web emitted a 0..1 decimal and must switch to the integer scale.

48. **Per-protocol patient fields, identifier catalogue, `${field.<name>}` (2026-09-28, config
    alignment rows 6/7/7a/8).** `patientFields` moved from the config's top level into each
    `Protocol`; the patient info screen shows the picked protocol's fields (navigation was
    already picker → patient info). `PatientField` is `{name, labelKey, helpKey, placeholder,
    regex, required}` (typed settings: decision 71) — `useInFilename` is gone; a name repeated
    within one protocol keeps the first occurrence with a decode warning (the web can emit one, a legacy id mapped onto the
    catalogue). `PatientFieldCatalogue` owns the agreed names: `current_date` is pre-filled with
    the clinic-local examination date and read-only, `sex`/`education` are radio buttons of the fixed
    options (stored as the raw option; labels are built-in `patientField.*` keys, overridable),
    everything else is free text validated by `regex` (or, since decision 71, the control of its
    `type`). `RecordingsFileNameRenderer` substitutes
    `${field.<name>}` with the sanitized value (empty if unfilled) and no longer knows
    `${patientCode}`; `ConfigValidator` rejects a `${field.x}` that names no field of that
    protocol (`UnknownTemplateField`). Processing reads the values from `participant.json`
    (`ProcessingError.MissingParticipant` if absent). The session folder/ZIP/list label is the
    sanitized `patient_code` value, empty without such a field — no fallback for protocols
    lacking it, since none exist. The web server expects nothing about ZIP, folder or clip
    names (checked 2026-09-28); its only rule is `${taskIndex}` in the template.

49. **Task mapping and subtypes from the web (2026-09-28, config alignment rows 12/12a).** The
    web emits `VOCAL` (PHONATION, PATAKA, SYLLABLES, READING, MONOLOGUE, RETELLING, PICTURE_DESCRIPTION, CUSTOM) and
    `QUESTIONNAIRE`; the existing model already covers every shape, and subtypes carry no app
    behaviour, so `CUSTOM` is simply the generic VOCAL screen. Two app changes: (1) an OPEN
    question counts as answered-valid when its regex accepts `""`, so the web's `.*` (optional)
    no longer blocks Next while untouched (`Question.acceptsOpenAnswer`); (2) READING's last
    instruction paragraph is the passage (`TaskComponent.State.readingPassageKey`), rendered in
    its own panel on every repetition (*hidden since decision 59*) — the legacy rule that hides instruction paragraphs 2+
    from the second repetition on stays for everything else. QUESTIONNAIRE `length` is ignored
    (the web was asked to stop sending it). All nine web sample configs are test fixtures
    (`WebSampleConfigsTest`).

50. **Config errors are shown where the examiner is; leaving Settings re-checks (2026-09-29).**
    `RefreshConfigurationUseCase.lastError` keeps why the last refresh failed (startup or
    Settings; cleared by a success or the offline-cache fallback). The configuration-required
    screen shows that reason instead of the generic text, and Settings shows it on arrival.
    An offline fallback (`OfflineUsingCache`, `usingCachedConfig`) is not reported as success:
    Settings says the server was unreachable and the saved configuration is in use, after a
    Refresh and on arrival after an offline startup.
    Leaving Settings: to the main menu when a config is now active (a refresh there succeeded —
    returning to the blocking screen would strand the examiner); otherwise back to the blocking
    screen **plus one more refresh**, so a token edited without pressing Refresh is checked and
    the shown reason is not stale. Known cost: when Refresh was just pressed and failed, leaving
    repeats that failed request (another failed lookup against the web's rate limit, §6.1).
    `ConfigError.messageKey()` lives in `domain/config` so both the Settings component and the
    blocking screen use it without a component depending on `ui/` (§5.2). The Settings buttons
    are "Refresh configuration" and "Save and go back" (`settings.backButton`, 2026-10-10 at
    user request). Settings still saves every change immediately; the label only tells the
    examiner that nothing is lost by leaving.

51. **Example audio is downloaded and cached (2026-09-30, config alignment row 13; relative paths 2026-11-13, app 1.0.2).**
    `audioExamplePath` is an absolute `http(s)` URL or a path relative to the build's server base
    URL (`SERVER_BASE_URL`, no `/api`; a leading `/` is still relative to the base, so a prefixed
    base such as `https://malenia.feld.cvut.cz/koubic` keeps `/koubic`). `KtorExampleAudioCache`
    resolves every value with `resolveExampleUrl` before `sync`, `localFileFor` and pruning, so
    all three use the same key: absolute http(s) URLs pass through unchanged, relative paths are
    resolved and normalized and must stay under the base (`..` escapes are rejected), and any
    other scheme is rejected. The web sends the relative form only to apps reporting `appVersion`
    ≥ 1.0.2; older apps keep getting absolute URLs. After a refresh applies a config,
    `RefreshConfigurationUseCase` syncs `ExampleAudioCache` with every value the config references
    (before reporting success; a failure never fails the refresh). The files live in
    `configDir/example_audio/`, named `sha256(resolved url)` + the URL's extension, so an
    unchanged URL is never downloaded again; downloads stream to a `.tmp`, are capped at 20 MB
    and moved into place atomically; files no URL references any more are deleted. Offline or
    failed refreshes leave the cache as it is, so earlier downloads keep playing offline. A task
    whose value is not cached, or does not resolve, shows no example button (`SessionComponent`
    maps the value through `localFileFor`).

52. **Mic device refresh and "level cannot be set" note in Settings (2026-10-10, from the
    reverted 2026-10 legacy-parity round).** A refresh icon button beside the microphone
    dropdown (`SettingsComponent.onRefreshDevicesClicked`) re-enumerates the devices, recomputes
    the config's per-device level and re-reads the selected device's level — the same lookup
    as opening the screen. When that read finishes with no level, `State.micGainUnavailable`
    shows "Microphone level can not be set for this device." under the disabled slider (hidden
    while the read is still running). The rest of that round was reverted; a Settings
    server-URL field was rejected because the site token travels in the config URL (§6.1).

53. **The recording indicator is a config default with a Settings override (2026-10-10,
    config alignment row 4 "locally modified in Settings wins").** `AppSettings.indicatorType`
    (null = follow the config) is picked from a Settings dropdown (Circle / Waveform); a reset
    button, shown only while an override exists, returns to the config's value, as the mic
    level does (decision 44). Picking the same value as the config still counts as an
    override, so a later config push does not change it. `RootComponent` resolves
    `AppSettings.indicatorType(config)` once per session against the session's config and
    passes it through `SessionComponent` to every task screen (`Content.Vocal.indicatorType`),
    so `TaskContent` no longer reads the config itself (§5.2). A change made in Settings
    applies from the next session. The post-take waveform from the reverted 2026-10 round was
    not adopted here; decision 61 adds a reworked one.

54. **Site name and app version on the main menu (2026-10-10, from the reverted 2026-10
    round).** The web emits `siteName` (the site's name; `""` when unknown), decoded as the
    optional `RemoteConfig.siteName`. `MainMenuComponent.State` carries `siteName` (trimmed;
    blank → null) and `appVersion` (`BuildInfo.appVersion`, null when it is `0.0.0`/unknown,
    passed in by `RootComponent`); the title bar shows a line for each non-null value, so the
    UI reads neither the config nor `BuildInfo` itself (§5.2). The reverted round's
    reachability check that hid the "Get protocol PDF" button was rejected: a working URL is
    the server's responsibility, and the browser reports an unreachable one.

55. **Protocol picker info line is server-written (2026-10-10).** A protocol may carry
    `descriptionKey`, a string key into `strings` like every other text; the picker shows the
    resolved text in italics under the protocol's button, or nothing without a key. The
    reverted 2026-10 round computed this line in the app (config task count, per-type counts
    with untranslated type names, a camera flag and a new `Protocol.version`); that is
    replaced by the server writing the whole line, since it knows the protocol's revision and
    tasks and already produces every displayed string. Keeping its counts consistent with the
    app's expanded "Task X/Y" numbering is the server's job. `Protocol.version` is therefore
    not modelled. Needs the web's mapping layer to emit the key and its strings.

56. **Patient-info fields are checked when they lose focus (2026-10-10).** Besides the full
    check on Continue, leaving a text or number field (`PatientInfoComponent.onFieldFocusLost`) checks
    that field and shows its format errors; a "required" error shows there only once Continue
    has been tried, so tabbing through an empty form stays clean. Editing a field clears its
    errors until the next check, so nothing flickers while typing. When a mouse press takes the
    focus, the check waits for the release (2026-12-16): an error line appearing in between moved
    the pressed option or button away and the click was lost. The Continue button keeps
    its normal look and is always clickable. Chosen over the reverted 2026-10 round's
    check-on-every-keystroke, which flagged a partly typed code as wrong, and its
    disabled-looking-but-clickable Continue button.

57. **[Superseded by decision 60, 2026-10-12.] A filming VOCAL task's level indicator is a
    glow around the camera preview (2026-10-10).** Decision 23 gave the preview the whole
    middle area for framing, which left the examiner without level feedback. With `showIndicator`, `LevelGlow` now draws a soft
    green halo (the circle's `tertiary`) behind the preview: while a take is captured its
    reach (2–16 dp past the preview), blur and opacity follow `Content.Vocal.level`,
    spring-smoothed like the circle; at rest there is none, as the circle rests at its
    minimum. It is a Skia-blurred rounded rect drawn inside a fixed 40 dp margin, so the
    preview never moves or shrinks. Without `showIndicator` the preview stays plain. The
    Settings indicator choice (decision 53) does not change it. It replaces the reverted
    2026-10 round's 200×150 preview beside the indicator, which was too small to frame by.

58. **Repetitions 2+ say "Please perform the same task again." (2026-10-10).** For the
    instances an `nrepetition` task expands into, `TaskComponent` replaces the first
    instruction key with `task.repeatInstruction` from the second repetition on (built-in in
    English and Czech, matching the legacy `repeat_task` string; a config can override it). A
    task with no instructions gets it as its only card. The legacy rule that hides the
    example-audio row and the instruction cards after the first on repetitions stays, so a
    repetition shows only this prompt. The swap is made in the component, so `TaskContent`
    only renders the keys it is given (§5.2). It does not concern the examiner's Repeat button
    (a new take of the same instance, §8.3).

59. **The READING passage panel is hidden (2026-10-10).** The passage is read off paper, so
    the panel from decision 49 is no longer shown. It is hidden rather than removed, in case it
    comes back: `TaskComponent` still separates READING's last instruction paragraph from the
    cards (so the passage appears nowhere on screen), but passes `readingPassageKey = null`
    while its `READING_PASSAGE_PANEL` constant is `false`. Flipping it to `true` restores the
    panel unchanged (and `ReadingPassageUiTest` / `TaskComponentTest` then need their
    assertions flipped back).

60. **A filming VOCAL task shows a small preview beside the indicator (2026-10-12, supersedes
    decision 57).** The middle area is a row: the `indicatorType` widget (only with
    `showIndicator`), then a 200×150 camera preview, the legacy layout. The indicator sits in a
    fixed 500×250 slot so the preview never moves when the indicator's footprint changes. The
    glow around a full-size preview (`LevelGlow`) is removed; the small preview is enough to
    check the participant is in frame, and the examiner keeps the same level indicator as on
    every other VOCAL task.

61. **The waveform indicator is one growing trace, kept after Stop (2026-10-12).** It replaces
    the rolling ~3 s window. `TaskComponent` keeps the take's levels in one list (`levelHistory`,
    emptied when a new take starts) and only an open take adds to it: one point per capture
    chunk (~20/s), taken from `fastLevels`, which delivers every chunk's value without
    conflation. The trace always spans the full width of the canvas, from its first point, and
    compresses continuously as the take grows. Above one point per pixel column it shows the
    maximum of each column. Stop only stops adding, so the picture does not rescale on stop
    (F-144, 2026-10-31). Before F-144 the trace kept a fixed spacing for its first 120 points
    and gained one point per recomposition. Once the 500 ms line buffer made Windows deliver
    chunks in bursts, it got only ~8–10 points/s, and short takes left most of the box empty.
    With CIRCLE the circle shows during the take and the same trace replaces it after
    Stop, standing in for the legacy post-take waveform. Before a take's first sample WAVEFORM
    draws nothing. The trace is display state, not a time-accurate take waveform — the editor's
    waveform (§8.7) is that. Memory is ~20 floats/s per take, dropped with the next take.
    The canvas keeps the calibration bar's outline and adds a zero line plus ticks on its left
    edge every 0.2 of full scale up to 0.8, mirrored above and below (the outline marks 1.0).

62. **Upload, config fetch and check-in on the web backend (2026-10-23, phase B,
    `docs/dev/server-upload-integration.md`).** Uploads go to the web backend
    (`POST {WEB_SERVER_BASE_URL}/upload`; `DEMO_SERVER_BASE_URL` is removed).
    - **Upload parts:** `siteToken` (omitted while none is set) and `appVersion` are added to the
      text parts, which still precede the `zip` part. A token adopts a device with no site and
      never moves a device that belongs to another site.
    - **Timeouts:** no cap on the whole upload; a 120 s idle (socket) timeout fails a stalled
      connection; connect stays 10 s.
    - **Response mapping:** 404 (`device_not_registered`, quarantined) →
      `Rejected(DeviceNotRegistered)`. It stays `Failed` and retryable, because once an
      administrator assigns the device the same bytes get 200 with the original receipt. 409
      (same `sessionId`, different bytes) → `UploadResult.Conflict`, recorded as a `Failed`
      attempt with outcome `Conflict`. The §8.9 status set is unchanged, so the session stays
      listed, but the upload screen tells the examiner to contact an administrator instead of
      inviting a retry. 413 → `Rejected(TooLarge)`. 400/429/503/507/5xx → `ServerError`, with
      429/503/507 shown as "server busy, try later".
    - **Config fetch** carries `installationId` and `appVersion` as query parameters, so a
      computer appears on the admin "Devices" page before its first upload.
    - **Device check-in:** `DeviceCheckinUseCase` posts `{siteToken, installationId,
      appVersion, pending, failed}` (counts from `EligibleUploadsQuery`) to `/device-checkin`
      after every successful config refresh and after every upload batch. It never throws and
      never changes the caller's result. It is awaited inside `refresh()` before the fetched config is persisted (F-041): a 409
      ("registered to another site") means the fetched config is not stored or activated and the
      previous one stays. The note shows in Settings until a later check-in is recorded. It is skipped
      while no site token is set.
    - The site token, like the installation ID, never reaches a log line (§11).

63. **The level meters read peak level, not RMS (2026-10-30, F-143).** `LevelMeter` takes each
    capture chunk's largest absolute sample (all channels, normalized 0.0–1.0 full scale) and
    applies instant attack with an exponential release over the meter's window (300 ms for
    `levels`, 40 ms for `fastLevels`). RMS read 2–3× below the waveform people see in the
    editor or in Audacity, because speech and music have a crest factor of 2–3: the E2E loop
    clip peaks at 0.5–0.7, yet the 300 ms RMS meter never went above 0.20, so the default
    calibration band `[0.2, 0.5]` was nearly out of reach. On the peak meter the same clip has
    a median of 0.36 and a p90 of 0.48. The default band stays `[0.2, 0.5]` (about −14 to
    −6 dBFS peak, a sensible speech target). An `optimalLoudness` override already written to a
    `settings.json` is now read on the peak scale.
64. **VOCAL task screens give the instructions priority (2026-11-06, F-145).** The instructions
    take their natural height, limited only by the space left after the title, timer and buttons,
    and scroll only beyond that. Their height does not change between Idle, Capturing and Stopped.
    The indicator gets the leftover height, up to its full size (circle 160 dp, waveform 250 dp),
    and is left out below 80 dp. The 200×150 preview with its message line (198 dp) is shown only
    if it fits, and is never scaled. An 8 dp gap above them shrinks towards those 80 and 198 dp
    limits, so it never costs them their place; above the limits it comes first, so an indicator
    within 8 dp of full size is drawn up to 8 dp smaller. When the preview is hidden, a camera failure or audio-only
    message stays visible as its own line, the one case where the instructions give up height.
    Hiding the preview does not affect capture: `VideoSurface` is only a reader of the recorder's
    `previewFrames`. The timer and the Stop button remain as the signs of a running take, and with
    long instructions on a small window the examiner cannot see the shot while filming; both were
    accepted (user notes of 2026-10-30, and the user's decision of 2026-11-06 that the preview also
    yields). Questionnaire, standalone video and info tasks keep their weighted middle area.
65. **A config with no protocols disables New examination (2026-11-06, F-146).** Such a config is
    valid, but starting from it led to an empty Patient info page and then a misleading
    "Configuration required" screen. The main menu now disables the button and shows one line under
    it (`mainMenu.noProtocolConfigured`). A protocol with no patient fields, or with no tasks, is
    not "no protocol". With no config at all the menu is unchanged.
66. **Rotated app logs are sent to the server (2026-11-10,
    `docs/SPEC-device-logs.md`; contract: web repo `docs/device_logs/01_spec.md`).** The user wants
    the app's logs readable on the clinic page, per computer.
    - **What and when:** only the rotated files `app.<yyyy-MM-dd>.<n>.log.gz` in the Logback
      directory (`LOG_PATH`, resolved as `logback.xml` does), never `app.log` or `updater.log`.
      `SendDeviceLogsUseCase` runs fire-and-forget on the app's own scope after a successful config
      refresh and after an upload batch, never from a failed refresh, and never while a recording
      session screen exists (an app-wide `SessionActivity` signal, set by the root component when it
      builds the session screen and cleared when that screen is destroyed). A run stops before the
      next file when a session starts. Nothing is sent while no site token is set. There is no
      periodic worker and no "send logs" button.
    - **Request:** `POST {WEB_SERVER_BASE_URL}/device-logs`, multipart, text parts `siteToken`,
      `installationId`, `appVersion`, `utcOffset` (`+01:00`, never `Z`), `fileName`, `sha256`, then
      the `file` part last. Same timeouts and transport as the upload.
    - **Answers:** 200 (also a duplicate) is `Sent`; 400 and 413 are `Unsendable` and never retried;
      other HTTP answers (404, 409, 429, 5xx) are `RetryLater` and record nothing; such an answer ends
      the run, since its causes hit every following file alike. A transport exception or an
      unreadable file is `FileFailed`: nothing is recorded and the run goes on with the next file.
      A file modified in the last 60 s is skipped (Logback may still be compressing it).
    - **Local record:** `config/device_logs_sent.json` maps the file name to `{sha256, state}`,
      written atomically after every file. A changed hash is a new file, and entries for files that
      Logback has deleted are dropped. Files go oldest first by the date and index in the name.
    - **Privacy:** no new redaction (the logs go to the same secured server as the session data).
      The sender's own log lines carry counts only, never the token, the installation ID, a file
      name or a path (§11).

67. **Enhanced editor: cutting out middle segments (2026-11-28, `docs/SPEC-enhanced-editor.md`).**
    Examiners sometimes ask the participant a supporting question during free speech and want it
    out of the exported clip. Decisions:
    - **Additive `cuts` field, `version` stays 1.** `TimelineEditedSegment.cuts: List<SampleRange>`
      is not encoded when empty, so old files and old readers are unaffected and files without cuts
      are byte-identical to before. (Rejected: version 2, a separate file.)
    - **Cuts are shown in place, hatched,** not collapsed out of the view: the context stays and a
      cut is easy to reverse. (Rejected: a compacted view.)
    - **Zero-crossing snap instead of fades (the user's choice, like Audacity's "At Zero
      Crossings").** Cut edges snap to a zero crossing within +-5 ms when created; the splice is raw
      with no fade or crossfade. A join can still click inside loud noise with no crossing nearby.
    - **Audio-only cut for video tasks (the user's choice).** The video is exported whole, so the
      audio can be shorter than the video; `videoDurationMs`/`audioDurationMs` expose it and the
      editor shows a note. Cutting video is out of scope.
    - **A local setting, not remote config.** `AppSettings.enhancedEditor` (off by default, Settings
      "Editor" section), as `indicatorType` is local; it is a per-computer examiner preference. It
      only matters when the remote `enableEditor` is true.
    - **Minimum 0.5 s kept** per clip; cuts may not touch the clip edges (move the boundary
      instead); zoom bottoms out at 2 s; undo/redo history is out of scope (restore and Reset).
68. **macOS: a self-updating `Recita.app` with data outside the bundle (2026-12-03, §9,
    `docs/dev/updater.md` "macOS bundle mode").** The native updater is the bundle's main
    executable. The install dir (the app's `user.dir`) is `~/Library/Application Support/Recita`.
    The bundle is one component with the special target `@bundle`.
    - **Version identity for non-reproducible artifacts.** A component may carry an opaque
      `version` (`^[A-Za-z0-9._-]{1,64}$`), compared instead of the checksum. The signed bundle
      zip changes bytes on every build, and re-downloading it would re-trigger the mic/camera
      prompts for an unsigned app. The checksum still verifies the download.
    - **Swap with a self-test.** ditto extraction, `codesign --verify --deep --strict`, the same
      TeamIdentifier when the current bundle has one, and `recita --self-test` of the new updater,
      all before the marker. Afterwards `open -n` relaunches the new bundle with
      `--post-bundle-swap`, so it only launches. (Rejected: launching java from the old updater,
      which would leave the old updater's identity on the process.)
    - **Release policy.** A release needing the bundle is skipped whole when the bundle is
      translocated or not writable. A checksum mismatch is retried at the next launch, because
      it may be a captive portal or a truncated transfer. A bundle failing verification *after* its
      checksum matched blacklists the release: ditto, structure, codesign, team, self-test, or a
      seed `installed.json` whose bundle version differs from the descriptor. A local swap
      failure starts a 24 h cool-down for bundle releases instead.
    - **Never delete under a meaningful name; the marker is durable.** Deletes rename to
      `.<name>.trash-<uuid>` first. The marker is written temp → fsync → atomic rename before the
      first rename, and an unreadable marker restores every backup. This applies to every
      component on every platform.
69. **Updater progress window, single-instance lock and download timeouts (2026-12-05, §9,
    `docs/dev/updater.md` "Progress window", "Concurrency", "Download timeouts").** A click on a
    slow update used to look like nothing happened, and a second click ran a second updater over
    the same install dir.
    - **A separate Swing process on the bundled JRE.** The native-image updater starts
      `runtime/bin/java[w]` (macOS: the bundle's runtime) on `updater-ui.jar` and drives it over
      stdin. The jar is embedded in the updater binary and extracted to
      `<install_dir>/updater-ui.jar`. The window appears only after a 400 ms delay and only once an
      update is actually being downloaded; runs with no update never show anything. No runtime or a
      headless JVM means no window, never a failed update.
    - **Lock.** `<install_dir>/updater.lock` is held with `FileChannel.tryLock`, so the OS drops it
      when the holder dies. A second updater exits 0 without launching anything (the first one
      launches the app once). In macOS bundle mode the lock is released before the `execv`
      hand-off, because `fcntl` locks survive `execv`. If the lock cannot be examined at all, the
      updater continues without it. *Known limitation:* it serialises updater against updater, not
      against a running app.
    - **Timeouts.** Response headers 30 s, no data for 30 s, whole download 45 min; any of them is a
      download failure (§11), so the current app keeps running and the next launch retries.
    - **The window's text is an exception to §7's "no display literals".** It runs before and
      outside the app, with no config, no `LocalizedStringProvider` and possibly no config ever
      fetched. Five strings, English or Czech by the system locale, live in the window's own
      code, not in the bundled string set.
    - **Rejected:** AWT inside the native image (reachability metadata, native libraries and
      fonts without a `java.home`, and on Windows/Linux the updater binary is never replaced, so a
      bug there would be permanent); a native toolkit window through `@CFunction` (per-OS code
      that is hard to test and could only be verified on a real Mac/Windows); terminal output (the
      Windows image is a GUI-subsystem executable and the macOS one starts from Finder, so no
      terminal exists).
    - **Accepted gap:** on Windows and Linux `recita[.exe]` is not a release component, so existing
      installs keep their old updater (no window, no timeouts, no lock) until reinstalled. macOS
      gets all of it through bundle updates.
70. **Hold-to-confirm "Retry task" (2026-12-10, §8.6).** START, STOP and "Retry task" share one
    button that changes role in place, so a double-click on STOP landed on "Retry task" and
    instantly rejected the take.
    - **Hold 1000 ms**, a fixed constant in code (not configurable); fires the moment the fill
      completes, while still held, once per press.
    - **Fill:** a darker band sweeping left to right across the button, clipped to its shape. An
      early release or plain click animates it back (about 200 ms) and fades in a "Hold to retry"
      hint (`task.repeatHoldHint`) under the button for about 2 s, without changing the layout.
    - **Keyboard** (Enter/Space/NumPadEnter on the focused button) follows the same hold rule; key
      auto-repeat is ignored. A key hold ends (hint, no retry) if the button loses focus, since its
      KeyUp would go elsewhere. A retry confirmed by a key hands focus on to STOP, as the single
      shared button used to; entering `Stopped` does not keep focus, so a double Enter on STOP
      cannot start a hold.
    - **Robustness:** a hold belongs to the input that started it (a key release does not end a
      mouse hold, and the other way round); only the primary mouse button presses; a hold ends
      silently if the button is disabled mid-hold.
    - **300 ms guard** after entering `Stopped`: a press that begins inside it is ignored entirely
      (no fill even if held); the clinician must release and press again.
    - Aborted holds are not logged; the timeline and its schema are unchanged. START and STOP
      behave as before. UI-only: `TaskComponent.onRepeat` and the state machine are untouched.
71. **Typed participant fields (2026-12-16, `docs/SPEC-patient-field-types.md`, JSON spec §5.1).**
    A field outside the catalogue can be `SINGLE_CHOICE` (radio buttons or dropdown),
    `MULTIPLE_CHOICE` (checkboxes), `NUMBER` or `DATE`, so examiners pick values instead of typing
    codes. Stored values are the contract's: the option `value`, the ticked values joined by `;`,
    a number with `.`, `yyyy-MM-dd`. Decisions:
    - **Unusable settings fall back to text, never to a rejected config.** An unknown `type`,
      unusable options (one bad one is enough: hiding it would make its answer impossible to enter,
      which the text field still accepts), wrongly shaped settings, or number limits nobody can
      satisfy (a required field would block the protocol) give a text field and a logged warning.
      An invalid `regex` is no longer a crash: no pattern check, a warning. Why: one badly
      configured field must not stop a site examining; the config is the web's, not the examiner's
      to fix.
    - **Optional answers can be taken back.** Clicking the chosen radio again clears it, an
      optional dropdown has an empty entry, a date has a clear button (`fieldClear(name)`);
      required fields offer none. Catalogue `sex` and `education` are unchanged. Why: a mis-click
      on an optional question could otherwise never be undone.
    - **Unanswered optional fields: absent if never touched, `""` if cleared.** The same as text
      fields, which already behaved so; consumers must accept both.
    - **Date: a read-only field that opens a calendar dialog** with year selection and typed entry.
      The field always shows the stored ISO `yyyy-MM-dd`. Typed entry in the dialog is
      `yyyy-MM-dd` in English (calendar locale `en-SE`; the US and British orders are easily
      mistaken for each other) and the Czech order in Czech. A plain text box would need a
      `yyyy-MM-dd` hint, which the test plan (A2) forbids the field to show.
    - **Number: a typed comma becomes a point at once,** and outer spaces are dropped, so the form
      shows exactly what is stored. Error messages are English and Czech.
    - **`type` is ignored on catalogue names** (`current_date`, `sex`, `education`,
      `patient_code`), and with a supported type `regex` and `placeholder` are ignored too: they
      only serve older apps that show text.

**Still open:**

1. Transport hardening (config authenticity/signing, HTTPS). The config endpoint is settled by
   decision 45 (token in the URL path; the web rate-limits failed lookups), the upload and
   check-in endpoints by decision 62. The old Mars
   endpoints (`/recordings/`, `/task/`, `/log/` on `speech.fel.cvut.cz`) used secret+userid
   form fields; the new contract is pending.
2. Data retention / erasure: local data is never auto-deleted — is a manual
   retention/erasure procedure (GDPR requests, device decommissioning) or encryption at rest
   required? Currently out of scope (§2).
3. Is `patient_code` guaranteed pseudonymous? It appears in folder names, the ZIP name and
   (through `${field.patient_code}`) usually in clip filenames; any other field a template
   references appears in clip filenames too.
