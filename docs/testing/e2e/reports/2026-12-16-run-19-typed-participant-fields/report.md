# Run 19: Typed participant fields

- Date / time: 2026-12-16   Runner: Sonnet   App commit: 85f25f8 (branch patient-field-types, window title "Recita (v1.0.2)"); old build: tag v1.0.6 = 3da7744, worktree `.claude/worktrees/recita-v1.0.6` (window title also "Recita (v1.0.2)", F-19-6)
- Preconditions met: yes (server tp-local on 10001, relay on 10002, study / clinic / protocol existed; web set-up check 3 re-run: all ok)
- Result: passed with findings. C3 and C5 could not be completed as written (date field cannot be driven, F-19-1/F-19-2); the date is untested in the new build.
- `server.json` check: C build, after each of its 4 starts, all three files under `app/build` showed `http://localhost:10002`; D build: `generateServerJson` was run first and, after the start, all showed `http://localhost:10001` (`logs/server-json-check.txt`). The token was written by `set_site_token.py` with the app stopped; for the first start of C it was set after the check, for later starts it was already in settings.json (the first start, with no token, was checked before).
- Sessions: FT-1 `fedf88a7...`, FT-4 `93fd4aa1...`, FT-2 `51d0931f...`, FT-3 (v1.0.6) `2f098ca5...`, FT-5 (v1.0.6) `a986f736...`.

## Steps
| # | Step | Result | Notes / finding |
|---|---|---|---|
| Web 1-3 | a3_site_config base | pass | all lines ok, "Třes" = `tres` (`logs/site-config-base.json`) |
| Web 2 | A1 screenshots | skipped | `E2E_SAVE=0 a1_create_protocol.py` cannot retake them once the protocol exists: "Create" stays disabled (duplicate name), the script times out. Used the C6/C7 dialog pictures (they contain the web preview) instead. F-19-5 |
| C1 | Form: fields, order, labels, controls 📷 | pass | `C1-form-top.png`, `C1-form-bottom.png`: radios, dropdown "Choose…", three checkboxes, Weight with `kg`, MDS-UPDRS III, date control with calendar icon; no hint text. Matches the web preview in `C6-identifiers-dialog.png` (the preview shows required stars, the app does not: styling). Participant code keeps its catalogue help text. |
| C2 | Continue on empty form 📷 | pass | `C2-empty-errors.png`: "This field is required." under Participant code and Handedness only, plus "Please check the highlighted fields."; no session folder |
| C3 | Fill form, Continue 📷 | partial | Code, Left-handed, PD, Třes + Bradykinesia, weight typed as `72,5` (field shows `72.5`), 32 filled. **Date could not be entered** (F-19-1, F-19-2). Session started. `participant.json`: `left`, `PD`, `tres;bradykinesia`, `72.5`, `32`, all strings, `diagnosis_date` key absent. `C3-filled-form.png` |
| C4 | Calibrate, record, process 📷 | pass (no date) | Clip `E2E1216-FT-1_left_32__0_PHONATION_Rep1.wav` (empty date gives `32__0`); mean volume -10.1 dB, 8.2 s; editor not shown (enableEditor false); ZIP participant.json equals folder's. `C4-calibration.png`, `C4-after-stop.png`, `C4-result.png` |
| C5 | Upload, check_upload 📷 | pass on redo, fail on first | First upload (FT-1, pure 220 Hz tone) is `invalid / malformed` on the server (F-19-3, evidence `F-19-3-invalid-upload-pure-tone.png`). Redone with tone+noise audio as FT-4: status valid, only the code visible before Show values (API null, UI dots), after it `left`, `PD`, `tres;bradykinesia`, `72.5`, `32` equal. Only `diagnosis_date` checks fail (no date entered). `C5-app-upload.png`, `C5-before-show.png`, `C5-after-show.png` (FT-4; the reveal was done twice for FT-4 because the first screenshots were overwritten by the D3 check, F-19-4) |
| C6 | Label "Left hand", FT-2 📷 | pass | `a3 c6` all ok, protocol 18->20 (v3). App shows "Left hand", stored `left`; clip `E2E1216-FT-2_left___0_PHONATION_Rep1.wav` (check_session c6 all passed; mean -9.6 dB). `C6-identifiers-dialog.png`, `C6-form-left-hand.png` |
| C7 | MSA added, HC removed 📷 | pass | `a3 c7` all ok (protocol 20->22, v4). Dropdown: Choose…, Parkinson's disease, Multiple system atrophy. Session 1 `participant.json` unchanged. `C7-dropdown-open.png`, `C7-identifiers-dialog.png` |
| C8 | Server away, cached config 📷 | pass | App and relay stopped, `curl localhost:10002` fails (HTTP 000), app restarted: "Offline – using the configuration saved on 16. 12. 2026", same controls, "Left hand", dropdown with PD and MSA. `C8-offline-form.png`, `C8-offline-dropdown.png`. Relay restarted afterwards. |
| C9 | Czech 📷 | pass | App texts Czech: title "Údaje o pacientovi", "Kód účastníka" (catalogue field, translated by the app), errors "Toto pole je povinné.", empty entry "Vyberte…", buttons "Zpět" / "Pokračovat" (semantic tree). Custom labels and option labels unchanged (Handedness, Left hand, Diagnosis, Symptoms, Weight, Date of diagnosis). `C9-cs-errors-dropdown.png`. Language put back to English. |
| C10 | Older protocol (Paris) 📷 | pass with question | Form: Handedness radios (required) and a "Finger" box; empty Continue gives the required error; "abc" in Finger gives "Please enter a number." `C10-paris-*.png`. But the served Paris protocol "Local check" already carries `type` keys (see F-19-7), so the legacy path was not exercised against the server. Not compared with a run 03 picture: its fields differ. The E2E clinic was put back (token script, installation id dropped). |
| D1 | v1.0.6: config loads, text boxes with hints | pass | All 7 fields are text boxes; the hints (`left / right`, `PD / MSA`, `tres;rigidity;bradykinesia`, `30.5 – 250 kg`, `0 – 132`, `yyyy-MM-dd`) appear as placeholder when the box is focused (shown for Handedness, others from the cached config). `D1-old-form.png`, `D1-old-form-focus-handedness.png` |
| D2 | `Left-handed` refused | pass | "Please check the format of this field."; no session. `D2-refused-left-handed.png` |
| D3 | FT-3 accepted, stored values | pass | `check_session c3 --n 3 --expect diagnosis=PD`: all values incl. `2020-01-31`, clip `E2E1216-FT-3_left_32_2020-01-31_0_PHONATION_Rep1.wav`, ZIP equal. Recorded, uploaded: `check_upload` all 17 checks pass (`D3-web-before-show.png`, `D3-web-after-show.png`) |
| D4 | Weight 500 accepted | pass | session FT-5 created, `weight":"500"`. `D4-weight-500-filled.png` |
| D5 | Weight `72,5` refused | pass | "Please check the format of this field." `D5-refused-comma.png` |
| extra | Escape in the open date dialog | not checked | The dialog cannot be opened without a real pointer press (F-19-1); no tool to send real input without root (python-xlib XTEST: pointer motion ignored by XWayland, no effect) |

## Findings

<a id="f-19-1"></a>

### F-19-1: Date dialog cannot be opened by the test tooling (environment)

Index ID: **F-153**

- **Severity:** major (for this run; blocks C3 date, the Escape check and the clip-name part of C4)
- **Area:** environment
- **Run / step:** run 19, C3
- **Expected:** the date can be entered through the MCP like the other fields.
- **Actual:** the MCP `click` only gives the field focus; the dialog opens only on a real pointer release (or Enter/Space with real key events), see `DateField.kt`. The semantic tree has no node for the calendar icon, and the field is read-only so `type_text` does not apply. Real input: no `xdotool`/`ydotool`/`wtype`; XTEST through python-xlib does not move the pointer under XWayland. The date `31 January 2020` was never entered in the new build; `diagnosis_date` is only verified in the old build (D3, as text).
- **Repro:** C3, click the Date of diagnosis node (focused, no dialog).
- **Evidence:** `screenshots/C3-filled-form.png` (date empty, field focused).
- **Notes:** plan gap: it assumes the date can be driven. A way is needed (a test hook, a real input tool, or a user step).
- **Status:** open. Second pass: date entry works through the new calendar button, so the blocker is gone; screenshots of an open dialog are still impossible (F-19-9).

<a id="f-19-2"></a>

### F-19-2: The date field has no accessible click action that opens the dialog

Index ID: **F-154**

- **Severity:** minor
- **Area:** desktop-app
- **Run / step:** run 19, C3
- **Expected:** a screen reader or accessibility "click" on the date field opens the calendar.
- **Actual:** the semantic `onClick` on `patientInfo.field.diagnosis_date` only moves focus; the open is wired to a pointer `PressInteraction.Release` in `DateField` (and Enter/Space keys). The icon is a decorative image (`contentDescription = null`).
- **Repro:** semantic click on the field in the running app.
- **Evidence:** `DateField.kt` lines 55-60; tree before/after click identical.
- **Notes:** also what makes F-19-1 hard to work around.
- **Status:** fixed in 5acb357, re-tested in pass 2 (calendar button `patientInfo.fieldCalendar.diagnosis_date` opens the dialog by semantic click)

<a id="f-19-3"></a>

### F-19-3: Pure sine-tone audio makes the server reject the upload as `malformed`

Index ID: **F-155**

- **Severity:** minor (test data / plan; question whether the web limit is right for very compressible audio)
- **Area:** environment
- **Run / step:** run 19, C5
- **Expected:** C5 upload of a session recorded from the virtual microphone is `valid` (§C5).
- **Actual:** the FT-1 ZIP (30 KB, 2.16 MB uncompressed, 71x) is `invalid` / `malformed`, check "Archive structure": "total uncompressed size too large (2158908 bytes)". The server caps the total uncompressed size at 20x the ZIP size (`archiveValidator.js`, `MAX_TOTAL_RATIO`). The app showed "Files successfully uploaded." anyway. With a tone plus white noise (`mic.sh` has none) the same flow is `valid`.
- **Repro:** `mic.sh tone 220 ...` as the microphone, record 8 s, upload.
- **Evidence:** `screenshots/F-19-3-invalid-upload-pure-tone.png`; session `fedf88a7...` stays invalid on the server.
- **Notes:** plan and `mic.sh tone` should use a noisy signal or speech. The app does not learn the server's verdict (by design?).
- **Status:** fixed in `mic.sh tone` (tone + noise), re-tested in pass 2 (FT-6 upload valid, mean -11.5 dB)

<a id="f-19-4"></a>

### F-19-4: `check_upload.py` overwrites `C5-*` screenshots of an earlier session

Index ID: **F-156**

- **Severity:** cosmetic
- **Area:** environment
- **Run / step:** run 19, C5 / D3
- **Actual:** the picture names are fixed, so the D3 check overwrote the C5 ones; each run also reveals the values once more (audited). I renamed the D3 pair and re-ran FT-4, so FT-4 has two audited reveals, FT-1 none, FT-3 one.
- **Notes:** a `--prefix` option would fix it.
- **Status:** fixed in `check_upload.py` (`-n<N>` in the names), re-tested in pass 2 (`C5-*-n6.png`)

<a id="f-19-5"></a>

### F-19-5: `E2E_SAVE=0 a1_create_protocol.py` cannot retake the A1 pictures

Index ID: **F-157**

- **Severity:** minor
- **Area:** environment
- **Run / step:** web set-up 2
- **Expected:** README and plan: it "saves nothing" and retakes the pictures for an existing protocol.
- **Actual:** it still presses "Create" in `new_protocol`; with an existing name the button is disabled, Playwright times out (twice). No A1 pictures exist in this run.
- **Status:** fixed by changing plan and README (no retake mode claimed)

<a id="f-19-6"></a>

### F-19-6: Window title and "App version" are 1.0.2 in both the branch and the v1.0.6 tag

Index ID: **F-158**

- **Severity:** cosmetic
- **Area:** desktop-app
- **Run / step:** run 19, Part D set-up
- **Expected:** plan D set-up 3: note the version of the old build in the report.
- **Actual:** `gradle.properties` has `appVersion=1.0.2` in both; the two builds cannot be told apart by the title. Identified by commit (3da7744) and by the form behaviour.
- **Status:** open

<a id="f-19-7"></a>

### F-19-7: The Paris demo protocol is already typed, so C10 does not test a pre-feature protocol

Index ID: **F-159**

- **Severity:** question
- **Area:** integration / docs
- **Run / step:** run 19, C10
- **Expected:** C10: "a protocol saved before this feature": text fields with placeholders and patterns.
- **Actual:** `/api/site-config/<paris token>` returns protocol "Local check" with `handedness` `type: SINGLE_CHOICE, display: RADIO` (and the old `placeholder`/`regex`) and `finger` `type: NUMBER`. The app renders them typed ("Please enter a number."). Either the server upgrades old protocols on read or the protocol was re-saved; the plan's wording is then wrong, and the app's handling of fields with no `type` is not run against the server (D covers only an old app, not a new app with an untyped config).
- **Evidence:** `screenshots/C10-paris-form.png`, `C10-paris-bad-finger.png`.
- **Status:** plan fixed (C10 uses the new `a4_plain_protocol.py`), pass 2 C10 pass; the question whether the server upgrades old protocols stays open

### F-19-8: Weight `72,5` is normalised to `72.5` while typing (observation, not a defect)
- Entered `72,5` in the new build; the field then holds `72.5` (semantic `editableText`) and `72.5` is stored. Matches the plan's expectation.

## Plan / script gaps
- Date entry (F-19-1); A1 retake (F-19-5); tone signal (F-19-3); screenshot names (F-19-4).
- Plan C3 says "no session folder" after C2 is fine; "Refresh the config" is Main -> Settings -> "Refresh configuration" -> "Save and go back" (not stated). Settings shows the token and installation id in clear text in the semantic tree (do not dump it).
- D set-up: `../recita-v1.0.6` from the worktree resolves to `.claude/worktrees/recita-v1.0.6`. The old worktree has no `app/build/native/ffmpeg` but recording and processing still worked.
- `mic.sh loop` plays a file forever (needed because a take and the calibration must overlap the signal).
- Window starts at 990x834 and had to be resized to 1000x820 after each start.
- `check_session.py` c3 fails when the date is absent (key missing, not ""); I used `--expect diagnosis_date= --clip <name>`.

## Script changes
None in `scripts/run-19`. Outside it, in my scratchpad only: `xin.py` (python-xlib, failed attempt at real input), `renv.sh`, noisy audio file. `python-xlib` was installed into the E2E venv.

## Not checked
- Date entry with the calendar in the new build (C3 date, `2020-01-31`, clip name part `_2020-01-31_`), the Escape key in the date dialog.
- Typing in Settings (token written by script instead).
- App behaviour with a config field that has no `type` (F-19-7).
- Czech first-hand look at the bottom buttons (read from the tree only).
- Upload of FT-2 and FT-5 (not required).

## Context updates
`reports/2026-12-16-context.json`: `run19.protocolId` 22, `protocolVersion` 4, `configVersionAfterC7`, and `sessions[]` with the five sessions above (FT-1 invalid on the server, FT-4 valid, FT-2, FT-3 valid, FT-5).

## State left
Both apps, the relay and the virtual mic stopped; default microphone restored to `alsa_input.pci-0000_80_1f.3.analog-stereo`; PID copy in the main checkout removed. Worktree `.claude/worktrees/recita-v1.0.6` left in place (detached at v1.0.6). `app/data` of both worktrees kept; the branch's settings.json holds the E2E clinic token (installation id dropped, so the next start registers again).


---

# SECOND PASS (same day, later)

- Runner: Sonnet. App commit: **5acb357** ("Date field: the calendar icon is a labelled button"), branch patient-field-types. First-pass results above are unchanged.
- `server.json` check: all three files under `app/build` `http://localhost:10002` after the start (the token was already in `settings.json` from the first pass; same build flags). Relay on 10002 for the pass, stopped at the end.
- Audio: `mic.sh tone 220 900` (new tone plus noise), gain 300, mean -11.5 dB, calibration in the band.

## Script changes (docs/testing/e2e/scripts/run-19, README, plan)
- `mic.sh`: `tone` is now a sine (volume 0.3) plus white noise (0.05), mean about -11.5 dB at the documented gain 300; header comment says why.
- `check_upload.py`: screenshots `C5-before-show-n<N>.png`, `C5-after-show-n<N>.png`.
- `a4_plain_protocol.py` (new) and `lib19.py` (`names()["plain"]`): creates "E2E <MMDD> Plain fields" (Participant code, Sex, text field `visit_code`, placeholder `V01`, pattern `V[0-9]{2}`, required), checks `/site-config`: all 5 checks ok, no `type` on any field. Protocol id 24, context `plainProtocolId`.
- F-19-5 solved by documentation: the plan and README no longer say `E2E_SAVE=0` retakes the pictures; they point to the C6/C7 dialog pictures.
- Plan (Run 19): date entry through the calendar button and text mode (Czech order DD.MM.YYYY), refresh-config route, resize at every start, no `shot.sh` while a dialog is open or when the window is hidden, Escape not possible, a4 in the web set-up, C3/C5 picture names, C10 rewritten.

## Steps
| # | Step | Result | Notes / evidence |
|---|---|---|---|
| P2-web | `a4_plain_protocol.py` | pass | all ok; the app now shows a protocol picker (Field types, Plain fields) |
| P2-C3 | FT-6, date 31 January 2020 through the dialog, Continue | pass | semantic click on "Open calendar" opens the dialog; "Switch to text input mode", `type_text` `20200131` into the "Date" input, Confirm; the field shows `2020-01-31`. `participant.json`: `left`, `PD`, `tres;bradykinesia`, `72.5`, `32`, `2020-01-31`, all strings; check_session c3 ok. (Handedness shows "Left hand", the C7 state, as expected.) No picture: see F-19-9 |
| P2-C4 | Calibrate, record, process | pass | clip `E2E1216-FT-6_left_32_2020-01-31_0_PHONATION_Rep1.wav`, mean -11.5 dB; `check_session.py ... c3 --n 6` all passed incl. ZIP |
| P2-C5 | Upload, `check_upload.py ... --n 6` | pass | status valid; before the reveal only the code; after: `left`, `PD`, `tres;bradykinesia`, `72.5`, `32`, `2020-01-31`; all 21 checks ok. `C5-before-show-n6.png`, `C5-after-show-n6.png` |
| P2-clear | Clear button | pass | `patientInfo.fieldClear.diagnosis_date` ("Vymazat datum" in Czech) empties the field and the button disappears (tree) |
| P2-reopen | Reopen the dialog with a stored date | pass | Czech: selection text `31. 1. 2020`, description "Aktuální výběr: pátek 31. ledna 2020", month "leden 2020", the 31st `selected` |
| P2-cs | Calendar in Czech | pass | "Výběr data", "prosinec 2026", Monday first, weekdays and months in Czech, "Zrušit" / "Potvrdit", input mode "Datum, DD.MM.YYYY" (`31012020` entered, stored `2020-01-31`), "Otevřít kalendář", "Přepnout na režim zadávání textu". The field's own label "Date of diagnosis" stays English (custom label, one text for all languages). The date in the field is shown as ISO also in Czech |
| P2-C10 | Plain protocol | pass | picker shows both protocols; Sex = radios Male / Female (catalogue); Visit code is a text box (cached config: placeholder `V01`, pattern `V[0-9]{2}`, required); `X1` gives "Please check the format of this field." (`patientInfo.fieldError.visit_code`), no session; `V01` starts the session, `participant.json` = `patient_code`, `sex` `female`, `visit_code` `V01` (session `E2E1216-FT-7`) |
| P2-Esc | Escape in the open date dialog | not checked | no way to send a real key without root on Wayland |

## New finding
<a id="f-19-9"></a>

### F-19-9: No screenshots of the app while a date dialog is open, or when the window is hidden

Index ID: **F-160**

- **Severity:** minor (environment)
- **Area:** environment
- **Run / step:** run 19 pass 2, C3
- **Expected:** `shot.sh` captures the window (plan set-up 5).
- **Actual:** with the date dialog open, `ffmpeg x11grab` of the window fails ("Permission denied", no file, yet `shot.sh` prints the path and exits 0). After the app was started in pass 2 the window was also `_NET_WM_STATE_HIDDEN` (minimised or on another desktop; `_NET_ACTIVE_WINDOW` and map requests had no effect), so no pass 2 picture of the app exists. The evidence is the semantic tree, the files and the web pictures.
- **Notes:** `shot.sh` now checks the file and exits 1 with a message (script change). The user should keep the Recita window visible.
- **Status:** open

## State left (pass 2)
App, relay and virtual mic stopped, default microphone restored (`alsa_input.pci-0000_80_1f.3.analog-stereo`), PID file copy removed, language back to English. Sessions on the server: FT-6 valid (new). Local: FT-7 (not recorded). Worktree `.claude/worktrees/recita-v1.0.6` still in place. Context updated (`plainProtocolId`, FT-6, FT-7, `appCommitPass2`).
