# End-to-end test plan: web → desktop app → server

Version 1.3, 2026-12-16

Changes since 1.2:

- New run 19, typed participant fields (web editor, app, upload, an older app build), with scripts in
  `scripts/run-19/` that work on Linux and Windows. It is the first run written for a Linux desktop
  (KDE, Wayland) and a local server: its section says how to build, where the data goes and how to
  get a virtual microphone. Runs 12 to 18 are documented in their `scripts/run-NN/` folders.
- Shared module `scripts/common/state.py` (context and secrets files, login, redaction).
- §8 has a row for typed participant fields.

Changes since 1.1 (from the 2026-10-26/28 run, see [`findings.md`](findings.md)):

- The web was redesigned. It now says **clinic** (was site), **study** (project), **computer** (device)
  and **recording** (upload). New runs A and A2 check the new UI and its personas; run 01 is
  covered by run A.
- Settings has a camera picker (F-019 fixed); run 02 picks OBS there.
- The web serves `enableEditor: false` (F-094); runs 03 and 04 open the editor from Sessions.
- No camera at start (05.7): `Disable-PnpDevice` doesn't work for the OBS virtual camera, which is
  a DirectShow filter, not a PnP device. Unregister its DLL instead.
- The app opens at 1000×820, not 800×600 (F-128). No resize is needed after a start, and run 09's
  W2 is below the default.
- Under RDP, synthetic key presses don't reach the app (F-116). Set the token with
  `scripts/run-07/set_token.py` while the app is stopped.
- Scripts are kept per run in `scripts/run-<NN>/` (§1.2). For the firewall step the runner leaves a
  marker file the orchestrator watches for (§1.1).
- §7: what to do when no pre-E2E data was kept.

Changes in 1.1, from 1.0 (from the 2026-10-23 run, see [`findings.md`](findings.md)):

- Site names without spaces (F-008); the right admin login path (F-015).
- No camera picker in Settings (F-019); the OBS camera-off steps replaced (F-030).
- Masking check names the field to mask (F-039); run 03 fills the optional patient field.
- Run 08: the firewall rule needs an elevated shell, and parts 4 and 3 run in one app instance.
- Window size, mouse-drag helper, screenshot focus and installation-ID redaction notes.
- New run 09 (window sizes and layout); the summary moves to run 10.

This plan covers the whole Recita process against the real web backend:

1. An administrator sets up sites, projects and protocols in the web app.
2. The desktop app loads that configuration by site token.
3. An examiner runs speech and video sessions, edits and processes them, and uploads them.
4. The administrator finds the resulting records on the server and checks them.

It is written for an **orchestrator agent (Opus)** that launches one **runner agent (Sonnet)** per
run, sequentially, and collects their reports. Runners **find and document problems; they never
fix them** (no code edits, no commits, no config changes to the app or the web repo). Fixing is a
separate, later step that works from the findings index.

Related documents:

- [`../../Project_Specification.md`](../../Project_Specification.md): what the desktop app must do
  (§6 config, §8 recording, processing and upload, §11 errors).
- [`../../Task_Configuration_JSON_Spec.md`](../../Task_Configuration_JSON_Spec.md): what the
  config the app receives looks like.
- [`../../dev/server-upload-integration.md`](../../dev/server-upload-integration.md): the upload,
  config-fetch and device check-in contract, with the response table.
- [`../../dev/upload_data.md`](../../dev/upload_data.md): what is inside the uploaded ZIP.
- [`../../dev/hot-reload.md`](../../dev/hot-reload.md): driving the app through the MCP server.
- Web repo `../task_protocoller_web_app/docs/upload_management/specification.md`: the server
  side (§3 upload, §6 devices, §8 admin API, §9 downloads).

## 1. Roles and rules

### 1.1 Orchestrator (Opus)

- Runs §3 (preflight) itself, then launches the runs in §6 **one at a time**, in order. There is
  one machine, one app window, one virtual microphone and one virtual camera, so runs cannot run
  in parallel.
- Gives each runner: this file, its run ID, its run section from §6, and the run context file
  (§4.3) left by the previous runs.
- After each run:
  - reads the report,
  - removes duplicate findings (the same defect seen again links to the first finding's ID),
  - adds new findings to [`findings.md`](findings.md),
  - decides whether the next run can start. A **blocker** in a run that later runs depend on
    stops the sequence; the orchestrator reports to the user instead of carrying on.
- Does not fix anything either. It may restart the app or the environment (§3.4) between runs.
- Saves each runner's `report.md` from the text the runner returns, if the runner's tools can't
  write it, and redacts installation IDs from the run's logs and dumps (§5.4).
- Does steps the runner's permission policy refuses (for example the admin API login) only with
  the user's approval, and notes in the report who did them.
- Steps that need the user, such as the firewall rule in run 08, are coordinated with a marker
  file. The runner writes, for example, `WAITING-FOR-UNBLOCK` into its run folder and polls for
  the change. The orchestrator watches for the file (Monitor), tells the user, and removes the file
  once the user has acted.
- Gives each finding an index ID (continuing the numbering in `findings.md`) and adds it to the
  report heading as "Index ID: **F-nnn**". If a heading has no stable anchor, adds
  `<a id="f-nn-n"></a>` before it so the index link resolves.

### 1.2 Runner (Sonnet)

- Follows its run section step by step, and records a result for every step (§5.2), not only the
  failures.
- For every problem: takes a screenshot **at the moment it is visible**, writes a finding (§5.3),
  and continues if the run can still go on. If it can't, it marks the remaining steps
  `blocked by F-xxx` and finishes.
- Never:
  - edits files under `app/`, `shared/`, `updater/` or the web repo,
  - commits,
  - changes `.mcp.json`, `gradle.properties` or Windows settings beyond what its run says,
  - deletes server records.
- Keeps credentials out of reports. Write the site token as `<token:SITE-NAME>` and the
  installation ID as `<installationId>`; the Paris token below is the only exception, since it is
  already published in the docs.
- When something looks wrong but the spec does not say what is right, records it as a
  `question` finding rather than guessing.
- Keeps every script it writes in `docs/testing/e2e/scripts/run-<NN>/`, with shared helpers (login,
  screenshot, API calls) in `scripts/common/`. Base URL, personas and ids come from arguments, env
  vars or the run context file, never hard-coded; secrets stay in the secrets file. A short
  `README.md` says how to run them, and the report lists the files.

## 2. Environment

| Item | Value |
|---|---|
| Host | Windows Server 2022 VM (KVM), reached over RDP. The app window, the browser and OBS all live on the RDP desktop. |
| Desktop app | `./gradlew :app:hotRun --mainClass=org.example.app.MainKt --auto`. Window title `Recita (v1.0.0)`. Data dir `app/data/`. Opens at 1000×820 every time (`Main.kt`, the size isn't remembered); runs 02–08 keep that size (§3.4). |
| JDK | `C:\Users\koubato2\.jdks\ms-25.0.4.1` (`JAVA_HOME` and `org.gradle.java.home`); the app itself runs on the JetBrains Runtime 25 that the hot-reload plugin downloads. |
| Server API | `http://192.168.122.183:10001/api`, compiled into the app as `WEB_SERVER_BASE_URL`. |
| Admin UI | `http://192.168.122.183:10001`, master login `master@test.com` / `1234`. |
| Seeded site | Paris, token `paris000paris000paris000paris000`. |
| Microphone | VB-Audio Virtual Cable. Audio played into **CABLE Input** comes out of **CABLE Output**, which is the app's microphone. |
| Camera | OBS Studio Virtual Camera (`OBS Virtual Camera`, DirectShow). Settings has a camera picker (Automatic or a named camera); run 02 picks `OBS Virtual Camera`. OBS must be running with **Start Virtual Camera** on (`obs64.exe --startvirtualcam`); otherwise the device sends the OBS placeholder picture. A **stopped** OBS virtual camera still exists and sends a placeholder picture, so it can't stand in for a missing camera (F-030). |
| Audio source | A player (Windows Media Player, `wmplayer`) looping speech audio into CABLE Input. Raise the player volume until calibration reaches the green band; with a quiet sample the level stays below it, and Continue still works by design (F-092, F-021). |
| Screenshots | MCP `take_screenshot` for the app window. `tools/Capture-Screen.ps1` for the browser, OBS, Windows dialogs and as a fallback. |
| Mouse drag | `tools/Drag-InWindow.ps1`: a real OS mouse drag or click in the window's client coordinates (the semantic tree's bounds at 100 % scaling). The MCP tools can't drag, and the editor's boundary handles react only to a drag. |
| Web automation | Playwright for Python with Chromium (§3.2). |

## 3. Preflight (orchestrator, before run 1)

Record every check in the preflight section of the first report. If any check fails and can't
be fixed by the steps here, stop and report to the user.

### 3.1 Devices

1. **Microphone privacy.** `HKCU:\SOFTWARE\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\microphone`
   `Value` must be `Allow`. When it is `Deny`, every capture device returns silence or an error,
   the virtual cable included.
2. **RDP audio.** Under RDP, only "Remote Audio" is visible unless the connection uses
   *Remote audio playback: Play on remote computer* and *Remote audio recording: Do not record*.
   The user sets this in mstsc; check that `ffmpeg -list_devices true -f dshow -i dummy` lists
   `CABLE Output (VB-Audio Virtual Cable)` and `OBS Virtual Camera`.
3. **Signal on the cable.** With the player looping into CABLE Input:

   ```powershell
   ffmpeg -hide_banner -f dshow -i "audio=CABLE Output (VB-Audio Virtual Cable)" -t 4 -af volumedetect -f null - 2>&1 | Select-String mean_volume,max_volume
   ```

   The mean must be above about −40 dB. Around −20 dB is fine.
4. **Camera running.** OBS is open with a non-black scene (a looping video, or a colour source with
   text), and **Start Virtual Camera** is on.

### 3.2 Tools

1. **Compose hot-reload MCP.** The checked-in `.mcp.json` runs `./gradlew`, which does not start
   on Windows. Ask the user to add a local override once, then restart Claude Code:

   ```powershell
   claude mcp add compose-hot-reload --scope local -e JAVA_HOME=C:\Users\koubato2\.jdks\ms-25.0.4.1 -- cmd /c C:\Users\koubato2\IdeaProjects\NewShare\gradlew.bat --no-daemon --quiet --console=plain hotMcpServer
   ```

   The `-e JAVA_HOME=…` is required: there is no system `JAVA_HOME` and no `java` on `PATH`, so
   without it `gradlew.bat` exits 1 before Gradle starts and Claude Code only reports
   `CONNECTION_CLOSED` (`org.gradle.java.home` is read too late to help).

   Check that `mcp__compose-hot-reload__status` answers. Without it runners can't click in the
   app; stop and report.
2. **Playwright.** In a venv in the orchestrator's scratchpad:
   `python -m venv e2e-venv`, `e2e-venv\Scripts\pip install playwright`,
   `e2e-venv\Scripts\python -m playwright install chromium`. Runners use it from there for the
   admin UI, with `headless=False` so the user can follow on the RDP desktop, and take web
   screenshots with `page.screenshot(path=…)`.
3. **Admin API token** for verification steps:

   ```powershell
   $login = Invoke-RestMethod -Method Post -Uri http://192.168.122.183:10001/api/auth/admin/login -ContentType application/json -Body '{"email":"master@test.com","password":"1234"}'
   $h = @{ Authorization = "Bearer $($login.token)" }
   ```

   Log in **once** per run and reuse `$h`, because the login endpoint is rate-limited. The
   orchestrator may log in during preflight and keep the token in its scratchpad (never in
   `reports/`), so runners whose permission policy refuses the login can still read the API.
   Other paths used by the runs: `/api/site-config/<token>`, `/api/devices`,
   `/api/uploads/<sessionId>/attempts`. Admin UI routes: `#/admin/uploads`,
   `#/admin/uploads/<sessionId>`, `#/admin/uploads/devices`.

### 3.3 App data

The app keeps its data in `app/data/`, which holds the user's own sessions and settings.
Before run 1:

1. Stop the app (§3.4).
2. Move `app/data` to `app/data.pre-e2e-<YYYYMMDD>`. The first start then behaves like a fresh
   installation, with a new installation ID and no token, which run 2 needs.
3. Check that `app/data.pre-e2e-*` is not deleted by anything later. It is restored after the
   last run (§7).

### 3.4 Starting and stopping the app

Start (PowerShell, background task, log into the run's folder):

```powershell
Remove-Item Env:NoDefaultCurrentDirectoryInExePath -ErrorAction SilentlyContinue
$env:JAVA_HOME = 'C:\Users\koubato2\.jdks\ms-25.0.4.1'
Set-Location C:\Users\koubato2\IdeaProjects\NewShare
.\gradlew.bat :app:hotRun --mainClass=org.example.app.MainKt --auto *> <run folder>\hotrun.log
```

- `NoDefaultCurrentDirectoryInExePath` is set in Claude Code's shells. If it reaches the app, the
  hot-reload recompiler fails with `'gradlew.bat' is not recognized`, and nothing reloads.
- Ready when `app/build/run/main/main.pid` exists and `app/build/run/main/main.chr.log` ends with
  `Waiting for changes to input files...`.
- The window opens at 1000×820, the size runs 02–08 use; if it was changed, `resize_window` back
  to 1000×820. Smaller sizes lose buttons (F-124–F-126). Run 09 tests the sizes themselves. Keep
  the window above the taskbar: 1000×900 runs under it on the RDP desktop.
- Helper scripts: `scripts/run-08/start-app.ps1`, `wait-ready.sh` and `stop-app.ps1` do the start,
  the ready check and the stop below. `scripts/run-02/front.ps1` brings the window to the front
  before a screenshot.
- **Typing doesn't work under RDP** (F-116): `type_text` and synthetic key presses don't reach the
  window. Set the site token with `python scripts/run-07/set_token.py <secrets key|none>` while the
  app is stopped. It reads the token from the secrets file and never prints it.

Stop: `TaskStop` on the background task, then check the PID in `main.pid` is gone
(`Get-Process -Id <pid>`). Kill it with `Stop-Process` if not, then delete `main.pid`. The app
holds `app/data/app.lock`, so a stray instance blocks the next start.

**Restart the app after changing any Windows audio or privacy setting.** A running JVM keeps the
access state it started with; a fresh one picks up the change.

### 3.5 Logs to collect

- `app/data/logs/` (the app's own log) and the run's `hotrun.log`: copy the relevant lines into
  findings, and attach the whole files to the run folder when a finding needs them.
- `app/build/run/main/main.chr.log`: hot-reload and recompiler problems.
- Server side: `GET /uploads/:sessionId/attempts` and `GET /devices` through the admin API.

## 4. Test data

### 4.1 Naming

Everything a run creates on the web gets the prefix `E2E <MMDD>` (for example
`E2E 1023 Speech protocol`), so it can be found and cleaned up later. Clinic (site) names may
contain spaces since the web redesign (F-008), so clinics use `E2E <MMDD> Clinic A`, and the app
shows "Site: E2E <MMDD> Clinic A". Patient codes are `E2E<MMDD>-<run>-<n>` (for example
`E2E1023-03-1`).

### 4.2 What run 1 builds

Two sites, so the "device belongs to another site" checks have somewhere to go:

| Site | Projects |
|---|---|
| `E2E-<MMDD>-Site-A` | Speech project, Video project |
| `E2E-<MMDD>-Site-B` | Speech project |

Two projects, each with one protocol, both in EN and CS:

**`E2E <MMDD> Speech protocol`** (in project `E2E <MMDD> Speech project`):

| # | Web task | Expected app task | Settings to use |
|---|---|---|---|
| 1 | Info / intro (if the designer offers one) | `INFO` | — |
| 2 | Phonation | `VOCAL/PHONATION` | length 5 s, 2 repetitions, can repeat, indicator on, example audio if the designer offers it |
| 3 | PATAKA / DDK | `VOCAL/PATAKA` | length 5 s, 1 repetition |
| 4 | Reading | `VOCAL/READING` | 1 repetition, a short passage |
| 5 | Monologue or picture description | `VOCAL/MONOLOGUE` or `PICTURE_DESCRIPTION` | length 20 s, **can skip** on |
| 6 | Questionnaire | `QUESTIONNAIRE` | one OPEN required (`.+`), one OPEN optional, one single choice, one multiple choice |

Patient fields: at least one required text field with a pattern, and one optional field (for
example `year_of_birth`). The patient code is always shown on the server; only the other fields
are masked, so the masking check in run 06 needs the optional field filled (F-039).

**`E2E <MMDD> Video protocol`** (in project `E2E <MMDD> Video project`):

| # | Web task | Expected app task | Settings to use |
|---|---|---|---|
| 1 | Phonation with **record video** on | `VOCAL/PHONATION`, `recordVideo: true` | length 5 s, 1 repetition |
| 2 | Monologue with **record video** on | `VOCAL/MONOLOGUE`, `recordVideo: true` | length 15 s, 2 repetitions, can repeat |
| 3 | PATAKA with record video **off** | `VOCAL/PATAKA` | length 5 s, so one protocol mixes filmed and unfilmed takes |

The web designer does not produce the standalone `VIDEO` task type (the `EMOTIONS` camera task
with PTZ). Run 1 confirms this and records it as a coverage gap, not a defect. §8 lists what
stays untested because of it.

### 4.3 Run context file

The orchestrator keeps `reports/<YYYY-MM-DD>-context.json`, which runners read and append to:

```json
{
  "date": "2026-10-23",
  "sites": {"A": {"id": 0, "name": "…", "tokenRef": "<token:E2E-1023-Site-A>"}, "B": {}},
  "projects": {"speech": {"id": 0}, "video": {"id": 0}},
  "protocols": {"speech": {"id": 0, "configVersion": null}, "video": {"id": 0}},
  "device": {"installationIdRef": "<installationId>", "serverDeviceId": null},
  "sessions": [{"run": "03", "patient": "E2E1023-03-1", "sessionId": "…", "uploaded": false}]
}
```

Real tokens go into a separate file, `reports/<YYYY-MM-DD>-secrets.json`, which is in
`.gitignore` and never quoted in reports.

## 5. Reporting

### 5.1 Layout

```
docs/testing/e2e/
  test-plan.md              this file
  findings.md               index of every finding, kept by the orchestrator
  tools/Capture-Screen.ps1  desktop or window screenshot
  reports/
    <YYYY-MM-DD>-context.json
    <YYYY-MM-DD>-secrets.json        (gitignored)
    <YYYY-MM-DD>-run-<NN>-<slug>/
      report.md
      screenshots/F-<nnn>-<slug>.png, step-<n>-<slug>.png
      logs/                          (only excerpts a finding needs)
```

### 5.2 `report.md`

```markdown
# Run <NN>: <title>

- Date / time: …   Runner: Sonnet   App commit: <git rev-parse --short HEAD>
- Preconditions met: yes / no (which)
- Result: passed / passed with findings / blocked

## Steps
| # | Step | Result | Notes / finding |
|---|---|---|---|
| 1 | … | pass / fail / blocked / skipped | F-012 |

## Findings
(one block per finding, §5.3)

## Context updates
(what was added to the run context file)
```

### 5.3 Finding

Finding IDs are global and never reused: `F-001`, `F-002`, … The orchestrator assigns the next
free number from `findings.md`; a runner without one uses `F-<NN>-<n>` (run, counter) and the
orchestrator renumbers it.

```markdown
### F-<nnn>: <one-line title>

- **Severity:** blocker | major | minor | cosmetic | question
- **Area:** desktop-app | web-ui | server-api | integration | environment | docs
- **Run / step:** run 03, step 7
- **Expected:** what the spec or the previous screen says should happen (cite §).
- **Actual:** what happened.
- **Repro:** numbered steps from a known state.
- **Evidence:** `screenshots/F-<nnn>-<slug>.png`; log lines (redacted); server response.
- **Notes:** suspected cause if obvious from the log, related findings. No fix.
- **Status:** open
```

Severity:

- **blocker:** the run, or the process for a real examiner, can't continue.
- **major:** wrong data, data lost, wrong upload status, or an error the examiner can't recover
  from.
- **minor:** works, but misleading, missing feedback, or a needless extra step.
- **cosmetic:** layout, text, translation.
- **question:** spec silent or ambiguous.

### 5.4 Screenshots

- Take one **for every finding**, while the problem is on screen. Also take one at each step
  marked 📷 in §6, even when it passes, so later runs have something to compare against.
- App window: `mcp__compose-hot-reload__take_screenshot` with `save_to` in the run's
  `screenshots/`.
- Browser: Playwright `page.screenshot(path=…, full_page=True)`.
- Anything else (Windows dialogs, OBS, a frozen window):

  ```powershell
  docs\testing\e2e\tools\Capture-Screen.ps1 -Path <run folder>\screenshots\F-nnn-x.png -WindowTitle "Recita"
  ```

- `take_screenshot` captures screen pixels, so whatever covers the Recita window ends up in the
  image (after a restart it is often the terminal). Bring Recita to the front first, for example
  with a click at (5, 5) through `tools/Drag-InWindow.ps1`, and look at the image.
- Before saving a screenshot, check that it shows no secrets, and mention in the finding what to
  look at:
  - Settings shows the site token **in clear text** (F-016) and the installation ID. Black them
    out, or rely on the semantic tree instead of a screenshot.
  - The installation ID also shows on the web's Devices page, on the session detail page and in
    clip file names. Black it out or crop it.
  - The app's logs and the JSON dumps from `/api/devices` contain the installation ID. Replace it
    with `<installationId>` before saving them under `reports/`.

## 6. Runs

Each run lists its preconditions, its steps and what each step should show. "Check" lines are
pass/fail criteria. 📷 marks a step that always gets a screenshot.

### Run 01: Web setup (sites, projects, protocols)

Precondition: preflight passed; admin login works.

1. Log in to the admin UI as master. 📷 dashboard.
2. Create the two projects (§4.2). Check: they appear in project management.
3. Create both protocols with the tasks in §4.2, EN and CS. 📷 each protocol in the editor.
   - Check the task designer offers every flag the app needs: can repeat, can skip, show indicator,
     record video, repetitions, length.
   - Use the in-browser protocol preview once. Note in the report anything it shows that the
     desktop app would not (that is not a finding by itself).
   - Confirm whether a standalone camera / `VIDEO` task type exists (§4.2). Record the answer.
4. Create Site A and Site B, assign the projects (§4.2), and copy both tokens into the secrets
   file. 📷 site page with the token masked or cropped.
5. API check: `GET /api/site-config/<token A>`.
   - Check: both protocols are present, each tagged with its project, and the tasks map as in the
     "expected app task" columns (type, subtype, `recordVideo`, `nrepetition`, `length`,
     `canSkip`).
   - Check: `languages` contains EN and CS, and every `titleKey`/`instructionKeys` entry has a
     string in both.
   - Save the response to `logs/site-config-A.json`.
6. `GET /api/site-config/<token B>`. Check: only the speech protocol.

### Run 02: First start, configuration and device registration

Precondition: run 01 passed; the app was started on an empty `app/data` (§3.3).

1. Start the app. 📷 main screen.
   - Check: with no token, Start is disabled or explains that a site token is needed, and there's
     no crash or error dialog.
2. Settings: enter token A, save (under RDP set it with `set_token.py` instead, §3.4). 📷 settings after saving.
   - Check: config is fetched, and the main screen shows "Site: E2E-<MMDD>-Site-A".
3. Settings: choose `CABLE Output (VB-Audio Virtual Cable)` as microphone and `OBS Virtual Camera`
   as camera. 📷 the camera options. Note whether a level meter is shown.
4. Server: `GET /api/devices` and the admin **Devices** page. 📷 Devices page.
   - Check: a device with this computer's installation ID is listed under Site A **before any
     upload**, with app version `1.0.0` and the served `configVersion`.
   - Check: pending and failed counts are 0 (the check-in after the config refresh).
   - Record the device's server ID in the context file.
5. Switch the app language to CS and back to EN. 📷 main screen in CS.
   - Check: built-in strings and protocol strings switch, and nothing is shown as a raw key.
6. Close and restart the app. Check: the token, devices and language are remembered, and the
   config loads without a visible wait.

### Run 03: Speech session, happy path

Precondition: run 02 passed; the player is looping speech audio into CABLE Input.

1. Start the protocol → pick `E2E <MMDD> Speech protocol` (if a picker is shown). 📷 picker.
2. Patient form. Check that validation blocks continuing:
   - with the required field empty,
   - with a value that breaks the pattern.

   Then enter patient code `E2E<MMDD>-03-1`, and fill the optional field too (run 06 checks that
   it is masked). 📷 the validation message.
3. Calibration. 📷 calibration screen.
   - Check: the level moves with the audio, and the band matches settings (`[0.2, 0.5]` by
     default).
   - Adjust the player volume until the level is inside the band, then confirm.
4. Info task (if present): continue.
5. Phonation, rep 1: Start, wait for the timer, Stop. 📷 after stop.
   - Check: the indicator moves while recording.
   - Press Repeat once (take 2) and stop again. Then rep 2: one take.
   - Check: the example audio button (if configured) plays and is not recorded.
6. PATAKA: one take.
7. Reading. Check: the passage (last instruction paragraph) is **not** shown on screen (§4.1
   READING rule). One take.
8. Monologue: press **Skip**. Check: the task is marked skipped, and the flow continues.
9. Questionnaire. Check that it blocks continuing with the required OPEN question empty. Then fill
   all four questions and continue. 📷 filled questionnaire.
10. End of protocol → editor (if `enableEditor`; the web currently serves `false`, F-094, so open it
    from Sessions → Open editor). 📷 editor with the waveform.
    - Check: one segment per kept take, and phonation rep 1 uses take 2.
    - Leave it unchanged and finish.
11. Processing. 📷 the result.
    - Check: it completes without error.
    - Check: the session shows in **Sessions** with status processed / not uploaded.
12. Record the session ID (from Sessions, or `app/data/sessions/<folder>/metadata/`) in the
    context file.
13. Local archive check: open the processed ZIP read-only and compare it with
    [`upload_data.md`](../../dev/upload_data.md). Check:
    - one clip per kept take (phonation ×2, PATAKA, reading), and none for the skipped monologue,
    - `examination.json` with the questionnaire answers,
    - the master WAV once.

    List any difference as a finding.

### Run 04: Speech session, editing and a second patient

Precondition: run 03 passed.

1. Run the speech protocol again for `E2E<MMDD>-04-1`. This time do not skip the monologue, and
   repeat PATAKA twice.
2. In the editor, move the boundary of one PATAKA segment. 📷 before and after.
   - The handles (`editor.startBoundaryHandle`, `editor.stopBoundaryHandle`) need a real mouse
     drag: read the handle's bounds from the semantic tree, then
     `tools\Drag-InWindow.ps1 -FromX <x + 12> -FromY <y> -ToX <new x>`.
   - Check: finishing writes the edited timeline, and processing uses the edited range (clip
     length differs from the unedited one).
3. Open Sessions. 📷 list.
   - Check: both sessions are listed with patient code, date and status.
   - Reopen the run-03 session in the editor and close it without changes. Check: nothing is
     reprocessed or changed (§10.3 scenario 4).
4. Reprocess the run-04 session from Sessions. Check: it completes, and the ZIP is regenerated
   with the same session ID.

### Run 05: Video session

Precondition: run 02 passed; OBS virtual camera on with a recognisable scene; player looping.

1. Start `E2E <MMDD> Video protocol` for `E2E<MMDD>-05-1`.
2. Phonation with video. 📷 task screen.
   - Check: a small live camera preview is shown, and Start waits until it is previewing.
   - Record one take.
3. Monologue with video: rep 1 with two takes (Repeat once), rep 2 with one take.
4. PATAKA without video. Check: no camera preview, and the screen is the plain speech screen.
5. Processing. Check the ZIP:
   - `clips/` has an MP4 next to the WAV, under the same name, for each filmed kept take
     (phonation, monologue rep 1 take 2, monologue rep 2), and **no** MP4 for PATAKA,
   - `examination.json` has `videoTakes[]` entries only for filmed takes,
   - the raw `video/*.mjpeg` takes are not in the ZIP.
6. Play one MP4 (`ffprobe` for duration, codec `mjpeg`, and a frame grab with `ffmpeg -frames:v 1`).
   Check: the frame shows the OBS scene, not black. Attach the frame.
7. Camera failure fallback (no camera at start). **Stopping the OBS virtual camera does not do
   this:** the device stays and sends a placeholder picture, which the app films (F-030). Use one
   of these, and ask the user first, since each changes the machine:
   - unregister the OBS virtual camera. It is a DirectShow filter, not a PnP device, so
     `Disable-PnpDevice` doesn't work. The user runs, in an elevated shell,
     `Stop-Process -Name obs64` and
     `regsvr32 /u /s "C:\Program Files\obs-studio\data\obs-plugins\win-dshow\obs-virtualcam-module64.dll"`.
     Afterwards: `regsvr32 /s` with the same DLL, then start OBS with `--startvirtualcam`, and
     check that a frame grab shows the scene. Or:
   - on hardware with a real USB camera, unplug it.

   If neither is approved, mark the step `skipped (F-030)`. Otherwise start a second video session
   (`E2E<MMDD>-05-2`). 📷 the phonation screen.
   - Check: within 10 s the screen says the camera is unavailable, and the task records audio only.
   - Finish the session, process it, and check there are no MP4s and no `videoTakes[]`. Turn the
     camera back on.
8. Camera lost during a take: start the protocol again (`E2E<MMDD>-05-3`) and start a filmed
   take. Stopping OBS mid-take doesn't interrupt it (F-030), so kill the app's ffmpeg capture
   process instead (`Get-Process ffmpeg | Stop-Process`, only the one the app started).
   - Check: the take's video ends and the audio take is kept.
   - Check: the app says so, and there's no crash.

### Run 06: Upload and the server record

Precondition: runs 03–05 left at least four processed, not-uploaded sessions; token A set.

1. Main → Upload. 📷 upload screen.
   - Check: "N sessions ready to upload" matches the processed sessions.
   - Check: each session is listed once.
2. Press Upload. 📷 during upload (progress bar) and after.
   - Check: the progress bar advances.
   - Check: every session ends as uploaded and disappears from the list.
   - Check: no error message.
3. Sessions. Check: every uploaded session shows status Uploaded, and has no upload action (§8.9:
   `Uploaded` is terminal).
4. Admin UI → Uploads (Nahrávky). 📷 list filtered to `E2E`.
   - Check: every session is there under Site A, with the right protocol, patient code and
     recorded date.
   - Check: status ends as **valid**. Wait, then refresh, while it says validating; it must never
     stay validating (web spec "never stuck validating" rule).
   - Check: video sessions match the `hasVideo` filter.
5. Open each session's detail. 📷 run-03 and run-05 details.
   - Check: the patient fields other than the patient code (which is always shown, by design)
     are masked until "Show values", and show the entered value after it (run-03 session, F-039).
   - Check: the exam summary lists the tasks, repetitions and the skipped monologue (run 03), and
     the questionnaire answers.
   - Check: checks pass.
   - Check: the attempts list shows one attempt with HTTP 200.
6. Download from the detail page: one WAV clip, one MP4 clip, and the whole ZIP.
   - Check: the ZIP's SHA-256 equals the local one (`Get-FileHash`).
   - Check: the MP4 plays (ffprobe).
7. Admin → Devices. Check: this device's pending and failed are 0 again after the batch (the
   check-in after the upload), and its last-seen time is recent.
8. Re-send idempotency, through the API since the app forbids it. Re-post one uploaded ZIP with
   `curl` and the same form fields the app sends (field order as in
   `server-upload-integration.md` §1). Check: HTTP 200 with the original receipt.
   Then post a different ZIP under the same `sessionId` with its own correct hash. Check: 409.

### Run 07: No token, quarantine and device assignment

Precondition: run 06 passed.

1. Stop the app, move `app/data` to `app/data.e2e-<MMDD>-run06` (keep it), start the app. It is
   a fresh installation again, with a new installation ID.
2. Without entering a token there is no config, so restore the config only:
   - copy `config/` from the run-06 data,
   - leave `settings.json` out, so there's no token.

   If the app can't start a protocol this way, record a `question` finding and do steps 3–6 with
   token **B** first, removing it before uploading.
3. Record and process a short speech session `E2E<MMDD>-07-1`.
4. Upload. 📷 result.
   - Check: the session fails with the localized "this computer is not registered to a site;
     contact your administrator" message, and stays listed as Failed.
   - Server: the upload is visible as quarantined (Uploads or Devices), with the device unassigned.
5. Admin → Devices: assign this new device to Site A (master). 📷.
6. App: press Upload again. Check: 200, the session becomes Uploaded, and it shows under Site A on
   the server with its original receipt time.
7. Device belongs to another site: enter token **B** in Settings, which triggers a config refresh
   and check-in.
   - Check: Settings shows "This computer is registered to another site". 📷.
   - Server: the device stays in Site A.
   - Then set token A back, and check the note disappears after the next refresh.

### Run 08: Error handling and robustness

Precondition: run 02 passed. Each part is independent; restart the app between parts.

1. **Microphone access denied** (covers F-001):
   1. Set the microphone privacy value to `Deny` (§3.1), restart the app, and open the speech
      protocol up to calibration. 📷 calibration screen.
      - Check: the screen says the microphone is unavailable or access is denied, instead of
        showing a flat zero level.
      - Check: confirming calibration or starting a take is not possible, or fails with a message
        rather than an `IllegalStateException` in the log.
   2. Set it back to `Allow`, restart, and check calibration works again.

   Leaving calibration with Back keeps the microphone open until the app restarts (F-051), so
   restart the app after any Back on calibration before the next part needs the microphone.
2. **No audio on the line**: pause the player.
   - Check: calibration shows a zero level and won't let a too-quiet level pass silently (or
     warns); note what happens.
3. **Server unreachable** (parts 3 and 4 together). Needs a firewall rule, which needs an
   **elevated** PowerShell; Claude Code's shell normally isn't one. Ask the user first, and skip
   if not approved. Before blocking, record and process one session (`E2E<MMDD>-08-2`) and don't
   upload it. Then the user runs:

   ```powershell
   New-NetFirewallRule -DisplayName "E2E block Recita server" -Direction Outbound -Protocol TCP -RemoteAddress 192.168.122.183 -RemotePort 10001 -Action Block
   ```

   Restart the app **after** the rule is in place, so no connection opened earlier survives it.
   The runs below use that one app instance, part 4 first.
4. **Server unreachable at start** (same app instance):
   - Check: the cached config is used, the main menu shows the site, and the protocols can still
     be started (§6, offline config, scenario 5). Note whether anything says the app is offline.
   - Settings → Refresh configuration. Check: a "could not reach the server" message, and the
     cached config is kept.

   Then part 3, still blocked:
   - Upload `E2E<MMDD>-08-2`. Check: a network failure message, and the session stays Failed and
     retryable.
   - The user removes the rule: `Remove-NetFirewallRule -DisplayName "E2E block Recita server"`.
     Retry, and check it uploads, and the server has one attempt (the blocked one never arrived).
5. **App killed mid-take**: during a take, kill the app process (`Stop-Process`), then start it
   again.
   - Check: crash recovery offers the interrupted session, the master WAV is intact up to the
     kill, and the session is marked recovered in Sessions (§8.4).
6. **Long upload** (optional): a video session long enough for its ZIP to take more than 2 minutes
   to upload. On the test VM's LAN that needs a ZIP of about 11 GB, or about 70 minutes of filmed
   recording. Run only if the user asks; otherwise record it as not covered.

### Run 09: Window sizes and layout

Precondition: run 02 passed; token A set; player looping; OBS virtual camera on; at least three
sessions in Sessions, one of them failed or not uploaded (runs 07–08 leave these).

The spec says fixed-size layouts are bugs (§13 decision 36), and that a screen too short for its
content scrolls rather than clips (§8, main menu; verified down to 1280×800). This run checks
that on every screen. Known findings to link rather than report again: F-063 (Settings needs a
short scroll at 1000×820), F-093 and F-118–F-127 (the 2026-10-28 run), and the window size not
being remembered. F-020 (closed, Settings scrolls) and F-031 (fixed) should stay fixed.

**Sizes** (outer window, set with `resize_window`):

| ID | Size | Why |
|---|---|---|
| W1 | 640×480 | Below the default: is a minimum size enforced, and does content scroll? |
| W2 | 800×600 | Below the default 1000×820 (the size the app opens at), a common small window |
| W3 | 1024×768 | Small laptop or projector |
| W4 | 1280×800 | The size the spec says is verified |
| W5 | 1366×768 | Common laptop: wide but short |
| W6 | Full work area (depends on the RDP window: 1512×876 on 2026-10-28; read it before the run) | Large screen: nothing should stretch to be unusable |

**Method.** Walk through one session (`E2E<MMDD>-09-1`) and stop on each screen below. On each
screen, go through W1–W6, then move on, so one session covers all sizes. At each size:

1. `get_semantic_tree`, and check every control on the screen (buttons, fields, checkboxes,
   the waveform and its handles):
   - **C1 reachable:** it lies inside the client area, or `scroll` brings it fully into view.
     A control with zero or clipped bounds that no scroll reaches fails.
   - **C2 full size:** it is not squashed. Compare with its bounds at W4; a control shrunk to
     less than half its W4 height (F-020's 3 px button) fails.
   - **C3 no overlap:** its bounds don't intersect another control's (F-031's level ring over
     the "Start now" card).
2. 📷 at W2, W4 and W6, and for every failure. Also look at the screenshot for text cut off
   mid-line or overlapping (**C4**), which the tree doesn't show.
3. At W6 (**C5**): the content stays usable, for example the main menu's buttons stay in a
   column capped at about 560 dp, and text lines don't run across the whole screen.

**Screens:**

1. Main menu.
2. Settings, after Refresh configuration so the status line shows. Use the tree only, or black
   out the token and the installation ID (F-016).
3. Protocol picker.
4. Patient form, with the validation messages showing (required field empty, pattern broken).
5. Calibration.
6. Speech protocol tasks: phonation (long instruction and example button), PATAKA, reading,
   monologue (skippable), questionnaire with its required-field message showing.
7. Video protocol (a second session, `E2E<MMDD>-09-2`): phonation and monologue with video.
   - **C6:** the preview stays 200×150, or at least keeps 4:3 and is big enough to see whether
     the participant is in frame (spec decision 60).
8. Editor, with the waveform and handles. At W2, move one boundary with
   `tools/Drag-InWindow.ps1`, and check the edit lands where it was dropped.
9. Upload screen, with a failed row's message showing.
10. Sessions, with every row's buttons.

**Resizing during use** (window starts at W4):

1. **During a take:** start a phonation take, resize to W2 and back to W4 while it records.
   - Check: the timer keeps going, the take is kept, no error dialog, and nothing new in the log.
   - Check, after processing: the clip's length matches the take (`ffprobe`).
2. **During a filmed take:** the same on the video protocol.
   - Check: the preview comes back at the new size.
   - Check: the MP4's duration matches the WAV's within about 0.5 s.
3. **In the editor:** move a boundary, then resize to W2 and to W6.
   - Check: the handles stay at the same time, not the same pixel position, and the edit is kept.
4. **Minimise and restore** during calibration (a real click on the title-bar button, or the
   user does it). Check: the level meter moves again after restore.
5. **Restart** at W4. Note the size the app opens at.

Optional, only if the user sets it up: **display scaling** of 125 % or 150 % (Windows Settings →
Display, which may need the RDP session to reconnect). Repeat screens 1, 5, 6 and 8 at W2 and
W4. `Drag-InWindow.ps1` and the semantic tree assume 100 %, so coordinates need scaling there.

Report: a table of screens × sizes, each cell `pass` or the finding ID, plus a row per resize
check. Don't upload the run's sessions.

### Run A: New web UI (added in v1.2, 2026-10-26)

The web was redesigned (web repo branch `newshare`, spec `docs/ui_redesign/02_spec.md`, criteria §10).
The admin UI at `http://192.168.122.183:10001` now says **clinic** (was site), **study** (project),
**computer** (device) and **recording** (upload session); runs 01, 06 and 07 use these words. Run A
runs **before run 01** and checks the new UI itself, with Playwright (§3.2, `headless=False`).

Precondition: preflight passed; master login works. Invited users get only a random emailed
temporary password and the UI can't set one (F-077), so after creating the personas the orchestrator
sets their passwords in the database over SSH (`ssh share_web`, MariaDB `task_protocoller`, table
`users`; only those rows, with the hash format the seed uses). Seed users `admin@test.com` etc. may not exist on
the fresh DB: create the personas below as master in **Users** and note it (they are named
`e2e-<role>-1026@test.com`, password `1234`).

Personas: master; an editor of one study (clinician-with-rights); a user who only receives a study
through a clinic (read-only, "received"); a user with no grants.

Steps (each 📷 at 1440×900, full page):

1. **Navigation (§10.1).** Visit every route in spec §5 as master. Check: sidebar with `nav-recordings`,
   `nav-studies`, `nav-clinics`, `nav-library`, `nav-users`; the protocol editor uses a collapsed shell.
2. **Redirects (§10.2).** Open the old routes listed in spec §5. Check: each redirects as specified.
3. **Single primary action (§10.3).** On every screen count visible primary buttons. Check: at most one.
4. **Create content** (feeds run 01): study with a protocol containing every task the desktop app
   supports and the web offers (§4.2 tables), EN and CS. Check the protocol editor offers every flag
   (can repeat, can skip, indicator, record video, repetitions, length), and that the study screen's
   language, validation and error messages make sense.
5. **Received study (§10.4).** As the receiving persona: lock badge, no Save, New protocol, Archive or
   settings-save controls; the same calls through the API answer 403.
6. **One clinic (§10.5), runs at (§10.6), editors (§10.7).** Exercise each as in spec §10, including the
   error cases (unknown email 404, last editor 400, non-editor 403).
7. **Library (§10.16).** Share a protocol, add it to a second study, edit the copy, update the entry,
   withdraw it; no-access persona gets no Library item.
8. **Recordings scope (§10.8).** A study editor not assigned to a clinic cannot list, open or download
   its recordings.
9. **i18n (§10.12).** Switch EN / CS / DE on the main screens. Check: no raw keys (`a.b.c`),
   no "undefined", no mixed languages, glossary respected.
10. **Responsive and polish.** Screens at 1024×768 and 1440×900: nothing cut off or overlapping.

Report: a table of criteria §10.1–8, 12, 16 with `pass` or a finding ID, and the list of screens
visited. Leaves the E2E study, clinics and protocol in place for run 01 (**run 01 may reuse them**;
the context file records ids).

### Run A2: Persona checks (added in v1.2, 2026-10-26)

Run A could only check the personas as master, because persona users can't be given a known
password in the UI (F-077). Run A2 repeats the persona criteria through the API, with one login per
persona, and through the UI where a login works.

Precondition: run A done; personas `e2e-editor`, `e2e-received`, `e2e-nogrants` and `e2e-creator`
`-<MMDD>@test.com` exist, with ids in the context file.

Steps: spec §10.4 (received study is read-only, the API answers 403), §10.5 (one clinic),
§10.6 (runs at: study side, clinic side, non-editor 403, editor without the clinic 404),
§10.7 (editors: add by email, `cannot_remove_creator`, `last_editor`, non-editor 403),
§10.8 (recordings scope; needs recordings, so rerun it after run 06 with
`scripts/run-06/scope_data.py`), §10.16 (library with two users, no access), landing after login,
and a sanity tour of the main routes per persona. Anything created for the checks goes into a
throw-away study that is archived at the end, never deleted.

Report: a table of the criteria with `pass`, `not covered` (with the reason) or a finding ID.

### Run 19: Typed participant fields

Spec: `docs/SPEC-patient-field-types.md` in this repo; the web repo's `docs/custom_field_types/` (`02_desktop_brief.md`, and
`03_desktop_e2e_test_plan.md`, whose parts C and D this run carries out). Scripts: `scripts/run-19/README.md`.
It checks that the app shows the typed fields the web editor defines (single choice, multiple choice, number, date), stores
the right values, puts them in the clip name, uploads them, and that the last release without support still works.

Precondition:

- The server runs web commit `4e734d8` or later. The local container (`tp-local`) does: `http://localhost:10001`, logins in §2.
  Use only this server, never malenia. Master login works.
- Run 19 does not need runs 01 to 18, but it needs its own clinic: `scripts/run-19/a0_setup.py` creates it.
- The branch under test is built from this worktree (`patient-field-types`), see "Linux set-up" below.

#### Linux set-up (KDE, Wayland)

The rest of the plan was written for a Windows VM. For this run on Linux:

1. **Server URL: build for the test server.** The default in `gradle.properties` (`serverBaseUrl`) is **PRODUCTION**
   (`https://malenia.feld.cvut.cz/koubic`). Set the address in the environment and start **without `--auto`**:

   ```bash
   export ORG_GRADLE_PROJECT_serverBaseUrl=http://localhost:10002
   ./gradlew :app:hotRun --mainClass=org.example.app.MainKt
   ```

   Don't use `-PserverBaseUrl` with `--auto`: hot reload then starts its own build without the flag, and the running app
   switches to production (seen on 2026-12-16). After every start, **before a token is set**, check that
   `find app/build -name server.json | xargs cat` shows only `localhost:10002`. If any line shows production, stop the app.
   Port 10002 is `$PY $R19/relay.py`, which forwards to the server on 10001. Keep it running in the background for all of part C;
   stopping it takes the server away from the app in C8. The scripts talk to 10001 directly.
2. **A data dir of its own.** The app keeps everything in `<working directory>/data` (`DefaultAppDirectories`); under `hotRun`
   the working directory is the `app/` folder of the checkout that runs it. So run from the worktree
   (`.claude/worktrees/patient-field-types`), whose `app/data/` is new and separate from the user's own `app/data/` in the main
   checkout. Never start the app from the main checkout for this run. §3.3 (moving `app/data` away) is then not needed. Check
   `pwd` and that `app/data/sessions` holds no sessions you did not make. Log files are in `app/data/logs/`.
   The old build of part D gets its own worktree, so its own `app/data/` (D set-up below).
3. **Site token.** The token of the run's clinic is in the secrets file. Write it with
   `set_site_token.py --data-dir <worktree>/app/data` while the app is stopped (it never prints it), or type it in Settings through the
   MCP `type_text`. Typing under Wayland has not been checked: use the script if typing fails and say so in the report.
4. **Virtual microphone.** `scripts/run-19/mic.sh up` creates a PipeWire source "E2E Virtual Mic" and makes it the default
   microphone until `mic.sh down` (this changes the desktop's microphone meanwhile). Java Sound lists the ALSA devices and
   `[default]`; choose `[default]` in Settings if the app shows a picker. `mic.sh gain 300`, then play a 220 Hz tone
   (`mic.sh tone 220 60 &`) or a speech file (`mic.sh loop speech.wav &`); `mic.sh check` should show a mean above −40 dB. Whether the
   app really captures from it is checked in C4 (a clip with sound, `ffprobe`/`ffmpeg volumedetect` on the clip); a silent mic is not
   detected by the app (F-117). `mic.sh tone` plays a sine plus white noise (a pure tone compresses 70x and the server rejects the ZIP as `malformed`); the mic is needed only for C4 and the second session of C6.
5. **Screenshots.** App window: `scripts/run-19/shot.sh <file.png>`, which captures only the Recita window. **Never call the MCP
   `take_screenshot` on KDE/Wayland:** it asks for screen sharing, the capture fails even after Share is pressed, the dialog comes
   back, and the app is frozen meanwhile (2026-12-16). If it was called, stop the app. Web pages: the scripts save them.
6. **Python.** A venv with Playwright and Chromium (README of the scripts), `. scripts/run-19/env.sh` from the repo root, one login:
   `E2E_PASSWORD=<§2> $PY $R19/login.py`. Fix `E2E_MMDD` once for the whole run (all names carry it).
7. **MCP and a worktree.** The MCP server looks for the app in the checkout where Claude Code was started. When the app runs from
   another worktree, copy its PID file there after each start, and delete the copy when the app stops:
   `cp <worktree>/app/build/run/main/main.pid <main checkout>/app/build/run/main/main.pid`. `status` must then say `connected: true`.
   Keep the desktop unlocked. `get_semantic_tree`, `click` and `type_text` need no permission dialog.
8. **App clicks** stay runner steps through the compose-hot-reload MCP (`click`, `type_text`, `get_semantic_tree`).
   Use the semantic tree for the tags of the fields (`patientInfo` tags, field names as in the table below), and for values that
   screenshots show poorly. Window size 1000×820 as in §3.4: the window may open smaller (990×834), so call `resize_window` 1000×820 after every start.
   **Refresh the config:** Main -> Settings -> `settings.refreshConfigButton` -> `settings.backButton` ("Save and go back"); the app log then has `config refresh: applied`.
   The Settings tree shows the token and the installation id in clear text: never paste it into a report.
   **Date field:** click `patientInfo.fieldCalendar.<name>` ("Open calendar" / "Otevřít kalendář"), then the node described "Switch to text input mode", `type_text` the digits into the "Date" input
   (`20200131` in English: the hint is YYYY-MM-DD; in Czech the order is DD.MM.YYYY: `31012020`), then `patientInfo.dateDialog.confirmButton`. `patientInfo.fieldClear.<name>` clears it.
   While a dialog is open, `shot.sh` fails ("Permission denied"): use the tree, take the picture after the dialog closes. If the window is `_NET_WM_STATE_HIDDEN`
   (`xprop -id <id> _NET_WM_STATE`, the desktop minimised or switched it away) no screenshot works either.
   Real key presses (Escape in the dialog) cannot be sent without root on Wayland (no `xdotool`; python-xlib XTEST does not move the pointer): mark it not checked.

#### Web set-up (steps 1 to 4 of the web plan, §5.1)

Run, in order, from the repo root with `env.sh` sourced:

1. `$PY $R19/a0_setup.py`: study "E2E <MMDD> Field types study", clinic "E2E <MMDD> Clinic A", assignment; ids to the
   context file, the clinic token to the secrets file (`<token:E2E-<MMDD>-Clinic-A>` in reports).
2. `$PY $R19/a1_create_protocol.py`: protocol "E2E <MMDD> Field types" built in the web editor: one phonation task, Participant code
   (required), and the custom fields below, with the file name template
   `${field.patient_code}_${field.handedness}_${field.updrs}_${field.diagnosis_date}_${taskIndex}_${task.subtype}_Rep${repetition}`.
   Then `$PY $R19/a2_add_czech.py` (Czech variant, for C9). 📷 The identifiers dialog with its preview and the file name dialog
   (the script saves `A1-identifiers-dialog`, `A1-identifiers-preview`, `A1-file-name-dialog`). The pictures can be taken only when the
   protocol is created (`E2E_SAVE=0` stops before the Save but still needs a name that does not exist yet). Later, the pictures `C6-identifiers-dialog`
   and `C7-identifiers-dialog` (saved by `c67_edit_protocol.py`) show the same dialog with the live preview.
3. `$PY $R19/a4_plain_protocol.py`: the second protocol "E2E <MMDD> Plain fields" with untyped fields only (Participant code, Sex, and the text field
   `visit_code`, placeholder `V01`, pattern `V[0-9]{2}`, required); it checks in `/site-config` that no field has a `type`. For C10; the app then shows a protocol
   picker in every part C start (pick "Field types" for C1 to C9). Then `$PY $R19/a3_site_config.py base <logs>/site-config-base.json`. Check: every field has its `type`, the order, labels, option
   codes, limits and template are as below, and **the code of "Třes" is `tres`** (all lines `ok`).

   | Name | Label | Type | Required | Settings |
   |---|---|---|---|---|
   | `patient_code` | Participant code | catalogue text | yes | no `type` key |
   | `handedness` | Handedness | `SINGLE_CHOICE`, `RADIO` | yes | Left-handed `left`, Right-handed `right` |
   | `diagnosis` | Diagnosis | `SINGLE_CHOICE`, `DROPDOWN` | no | Parkinson's disease `PD`, Healthy control `HC` |
   | `symptoms` | Symptoms | `MULTIPLE_CHOICE` | no | Třes `tres`, Rigidity `rigidity`, Bradykinesia `bradykinesia` |
   | `weight` | Weight | `NUMBER` | no | 30.5 to 250, decimals, `kg` |
   | `updrs` | MDS-UPDRS III | `NUMBER` | no | 0 to 132, whole numbers |
   | `diagnosis_date` | Date of diagnosis | `DATE` | no | none |

4. Start the app (config is fetched at start; after the token is set it also refreshes from Settings, as in run 02). In the web
   Admin, **Devices** shows the computer under the E2E clinic once it has fetched the config.

Patient codes are `E2E<MMDD>-FT-<n>`; the session folder is `app/data/sessions/<date>_<code>_<sessionId>`.

#### Part C: with the real server

| # | Step | Expected |
|---|---|---|
| C1 | Refresh the config in the app, pick the protocol and open the participant form. 📷 form (top and, after scrolling, the rest) | The same fields, order, labels and controls as the web preview (A1 picture): radios for Handedness, a dropdown for Diagnosis, three checkboxes, Weight with `kg`, MDS-UPDRS III, a date control. No hint text such as `left / right`, `30.5 – 250 kg` or `yyyy-MM-dd`. Styling may differ |
| C2 | Press Continue on the empty form. 📷 | Errors on Participant code and Handedness only; no session folder |
| C3 | Enter `E2E<MMDD>-FT-1`, Left-handed, Parkinson's disease, Třes and Bradykinesia, weight `72,5`, MDS-UPDRS III `32`, date 31 January 2020 (entered through the calendar dialog, see set-up item 8). Continue. 📷 the filled form before Continue | The session starts. `check_session.py <folder> c3 --n 1`: `participant.json` has `left`, `PD`, `tres;bradykinesia`, `72.5`, `32`, `2020-01-31`, all strings, nothing else. Run `check_session.py` after C4 as well: the clip is not there yet at this point |
| C4 | Calibrate, record one take (Start, wait, Stop), finish the protocol, process, as run 03 steps 3 to 11 (leave the editor unchanged). 📷 result | Clip named `E2E<MMDD>-FT-1_left_32_2020-01-31_0_PHONATION_Rep1.wav` (`check_session.py` again, now the clip checks pass). The clip has sound (`ffmpeg -i <clip> -af volumedetect -f null -`, mean above −60 dB) |
| C5 | Upload (Main → Upload). Then `check_upload.py <sessionId> c3 --n 1`. 📷 the two web pictures it saves (`C5-before-show-n1`, `C5-after-show-n1`; the participant number is in the name) | Status valid. Before **Show values** only the participant code is visible, every other value is masked (API: `null`). After it the values equal C3 as codes (`left`, `PD`, `tres;bradykinesia`, `72.5`, `32`, `2020-01-31`). The web labels the rows by field name, not by the protocol's label (observed, not a finding) |
| C6 | `$PY $R19/c67_edit_protocol.py c6`, then `a3_site_config.py c6` (all `ok`). 📷 the dialog it saves. Refresh the config in the app, start a second session `E2E<MMDD>-FT-2`, choose the first Handedness option. 📷 form | The app shows "Left hand". The second session stores `left` (`check_session.py <folder> c6 --n 2`). Record and process it (C4 steps) if time allows; the clip then starts `E2E<MMDD>-FT-2_left_` |
| C7 | `$PY $R19/c67_edit_protocol.py c7`, then `a3_site_config.py c7`. Refresh the config in the app, open the form. 📷 the opened Diagnosis dropdown | The dropdown has Parkinson's disease and Multiple system atrophy, no Healthy control. Session 1's `participant.json` is unchanged (`check_session.py` on it again, c3 passes) |
| C8 | Stop the app, stop `relay.py` (the server itself keeps running), check that `curl http://localhost:10002/` fails, start the app and open the form. 📷 | The same controls from the cached config (C7 state). Start `relay.py` again afterwards |
| C9 | `relay.py` running again. Switch the app language to Czech, open the form. 📷 | Custom labels and option labels are unchanged (the web has one text for all languages; the script `a3` already checked that cs strings equal en). The app's own texts are Czech: errors (press Continue on the empty form), the empty dropdown entry, Continue and Back buttons |
| C10 | Start a protocol with untyped fields, as saved before the feature: pick "E2E <MMDD> Plain fields" in the protocol picker (made by `a4_plain_protocol.py`). The Paris demo protocol is typed on the current server (F-19-7) and cannot be used. No token change is needed | Participant code and Sex (catalogue; Sex is served as two radios) and "Visit code" as a plain text box with its placeholder `V01` (shown when focused). `X1` in Visit code: "Please check the format of this field.", no session. `V01`: the session starts, `participant.json` has `patient_code`, `sex` (`male`/`female`), `visit_code` = `V01`. Compare with run 03 (`step-2-*.png`) |

Order: C1 to C5 on the base protocol, then C6, C7. C8 and C9 follow C7. C10 last in part C. Session 1 stays as the data for D.

#### Part D: the last release without support (v1.0.6)

Clinics update at different times, so a build without the feature must stay usable.

Set-up (once, app stopped; this is a second app, so stop the C build first: the two share no data but would share the screen and the microphone):

1. `git worktree add ../recita-v1.0.6 v1.0.6` (outside this worktree; the tag exists). Do not change files in it.
2. In it: `ORG_GRADLE_PROJECT_serverBaseUrl=http://localhost:10001 ./gradlew :app:hotRun --mainClass=org.example.app.MainKt` (no relay needed, so port 10001 here; check `server.json` the same way). Its `app/data/` is its own.
3. `set_site_token.py --data-dir ../recita-v1.0.6/app/data` with the run's clinic. Note the version in the window title in the report.
4. The protocol is the one of part C **as it was left after C7**; Handedness is still `left`/`right`, so the D inputs below stay valid. Weight 30.5 to 250 is not enforced by this build.

| # | Step | Expected |
|---|---|---|
| D1 | Start the old build, refresh the config, open the form. 📷 | The config loads. Every custom field is a text box with a hint such as `left / right`, `tres;rigidity;bradykinesia`, `30.5 – 250 kg`, `yyyy-MM-dd` |
| D2 | Enter `Left-handed` in Handedness (rest valid) and Continue | Refused by the fallback pattern |
| D3 | Enter `E2E<MMDD>-FT-3`, `left`, `tres;bradykinesia`, `72.5`, `32`, `2020-01-31`. Continue. `check_session.py <folder> c3 --n 3` | Accepted; the stored values are the same as in C3 (`diagnosis` left empty or `PD`: pass `--expect diagnosis=…` as entered) |
| D4 | Enter `500` in Weight | Accepted. Known limit: the fallback cannot check min and max |
| D5 | Enter `72,5` in Weight | Refused; old builds need a decimal point |

(After C7, `PD` stays a valid Diagnosis code, so entering `PD` works; `HC` no longer does and is refused: that is the web's change, not a defect.)
The D3 session may be recorded and uploaded as well; if so run `check_upload.py` for it too.

After the run: `mic.sh down`, stop both apps, remove the worktree only if the user agrees (`git worktree remove ../recita-v1.0.6`), and
leave the server data (§7). The scripts' self-test session and the scratch protocols "E2E 0001" and "E2E 0002" that the script author
made on the local server are not part of the run; ignore them.

Report: a table of C1 to C10 and D1 to D5 with pass or a finding, the build commit and the old tag, the `server.json` check, the list of
screenshots, what could not be done (typing, microphone) and why. Context file: `run19` ids, the session ids and patient codes.

### Run 10: Cleanup check and summary (orchestrator)

1. Compare `findings.md` against the reports: every finding has a screenshot or a reason why
   there isn't one, and duplicates are linked.
2. Write a summary at the top of `findings.md`: runs passed, blocked, and findings by severity
   and area.
3. Restore the user's data (§7).

## 7. After the last run

1. Stop the app (§3.4).
2. Move the current `app/data` to `app/data.e2e-<MMDD>-final`, then move `app/data.pre-e2e-<YYYYMMDD>`
   back to `app/data`. Tell the user where the E2E data dirs are; delete nothing. If no pre-E2E
   copy exists (as in the 2026-10-26 run), ask the user before moving `app/data`, and don't upload
   any sessions still waiting in it.
3. Leave the `E2E <MMDD>` sites, projects and uploads on the server. List them in the summary, so
   the user can delete them in the admin UI when done.
4. Remind the user to set the microphone privacy setting and the RDP audio settings back, if they
   want them as before.

## 8. Coverage and known gaps

| Area | Covered by | Not covered |
|---|---|---|
| New web UI: navigation, roles, runs at, editors, library, scope, i18n | A, A2 | Persona logins in the browser (F-077) |
| Web setup and config mapping | 01 (or A), 02 | Protocol PDF (`protocolInstructionsPdfUrl`) unless the designer offers it |
| Config fetch, device registration, check-in | 02, 06, 07 | — |
| Speech tasks: all VOCAL subtypes the web emits, repeats, skip, questionnaire, info | 03, 04 | `COUNTING`, `CUSTOM` unless the designer offers them |
| Video on voice tasks (`recordVideo`) | 05 | — |
| Standalone `VIDEO` task (`EMOTIONS`, PTZ) | — | Not produced by the web (config alignment table, row 12). PTZ also needs a PTZ camera. |
| Editor, processing, reprocessing | 03, 04 | — |
| Upload statuses, batch, quarantine, conflict | 06, 07, 08 | Long upload unless asked (08.6) |
| Server record: list, detail, downloads, devices | 06, 07 | QC review, comments, CSV export (web features, not part of this process) |
| Errors: mic denied, camera loss, network, crash recovery, device loss | 05, 08, 13 | A real microphone unplug. On the VM, disabling the `CABLE Output` endpoint does not reach an open line (F-131) and the VB-Audio driver can't be disabled while in use; stopping the Windows Audio service for 15 s (`Stop-Service Audiosrv -Force; Start-Sleep 15; Start-Service Audiosrv`, elevated) does cause an interruption (run 13). No camera at start, unless the user approves unregistering the OBS virtual camera (05.7, F-030). A completely silent microphone is not detected (F-117). |
| Window sizes, layout, live resize | 09 | Display scaling unless the user sets it up; macOS |
| Audit log (reveals, edits, downloads) | — | No API or UI shows it (F-044); needs database access |
| Typed participant fields (single and multiple choice, number, date): web editor, config, form, stored values, clip name, upload, "Show values", an app build without support | 19 (parts C and D) | Value entry rules in depth (limits, comma, leap days, long option lists: automated tests, test plan parts A and B). Linux: a real microphone; the virtual mic is a PipeWire source |
| Auto-updater | — | Out of scope for this plan |
