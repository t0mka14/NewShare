# Run 19 scripts (typed participant fields, desktop app, Linux or Windows)

Python 3 + Playwright (Chromium) for the web side and the file checks; `mic.sh` for the Linux virtual microphone. The app itself is driven by the
runner through the compose-hot-reload MCP (clicks, typing), never by these scripts; `shot.sh <file.png>` takes its screenshots (Linux). Plan: `test-plan.md`, Run 19.
Server: the local test container, `http://localhost:10001` (`E2E_BASE`). Never malenia.

## Set-up once

    python3 -m venv $VENV && $VENV/bin/pip install playwright && $VENV/bin/python -m playwright install chromium     # Windows: $VENV\Scripts\...
    export E2E_VENV=$VENV E2E_STATE_DIR=<scratch folder outside the repo>     # holds auth.json, tokens.json (never committed)
    . docs/testing/e2e/scripts/run-19/env.sh                                  # from the repo root; sets PY, PYTHONPATH, E2E_* (no secrets)

`env.sh` is bash/zsh. On Windows set the same variables by hand: `E2E_BASE`, `E2E_MMDD`, `E2E_HEADLESS=1`, `E2E_STATE_DIR`, `E2E_CONTEXT`,
`E2E_SECRETS`, `E2E_RUN_DIR`, `PYTHONIOENCODING=utf-8`, and `PYTHONPATH=<scripts>\common;<scripts>\run-19`.
`E2E_MMDD` is the date in every name ("E2E 1216 ..."): `env.sh` fixes it to today; set it once if the run spans midnight.
Context file `reports/<date>-context.json` (ids, committed), secrets file `reports/<date>-secrets.json` (clinic token, gitignored, never quoted).

## Web side (in this order)

| Script | What it does |
|---|---|
| `E2E_PASSWORD=<master password, test plan §2> $PY $R19/login.py` | One master login (rate limited) into the state dir. |
| `$PY $R19/a0_setup.py` | Study "E2E <MMDD> Field types study", clinic "E2E <MMDD> Clinic A", the assignment. Idempotent. Ids go to the context file, the clinic token to the secrets file. |
| `$PY $R19/a1_create_protocol.py` | Protocol "E2E <MMDD> Field types" through the real editor: one phonation task, Participant code, the six custom fields, the file name template; screenshots `A1-identifiers-dialog`, `A1-identifiers-preview`, `A1-file-name-dialog`. Refuses to run twice (`E2E_FORCE=1` overrides). `E2E_SAVE=0` stops before the protocol Save (a dry run; it still needs a protocol name that does not exist yet, so it cannot retake the pictures later: use `C6-identifiers-dialog` for the preview). |
| `$PY $R19/a2_add_czech.py` | Adds the Czech variant (C9) and saves a new version. Idempotent. |
| `$PY $R19/a4_plain_protocol.py` | For C10: protocol "E2E <MMDD> Plain fields" with untyped fields only (Participant code, Sex, text field `visit_code` with placeholder `V01` and pattern `V[0-9]{2}`, required); checks in `/site-config` that no field has a `type`. Refuses to run twice (`E2E_FORCE=1`). Screenshot `A4-identifiers-dialog`. |
| `$PY $R19/a3_site_config.py [base\|c6\|c7] [out.json]` | Checks `/site-config` of the clinic: field order, types, display, required, option codes and labels, number limits, template, "Třes" = `tres`. Exit 1 on a failed check. The saved JSON has no token. |
| `$PY $R19/c67_edit_protocol.py c6` / `c7` | C6: label "Left-handed" -> "Left hand", code kept. C7: add "Multiple system atrophy" (`MSA`), remove "Healthy control". Each Save makes a new protocol version; the context file follows. Then `a3_site_config.py c6` / `c7`. |
| `$PY $R19/check_session.py <session dir> c3\|c6 [--n 1]` | Read-only. `participant.json` values (all strings) against the case, no other non-blank value, clip name, `examination.json` clipFile, and the ZIP's `participant.json` if `archive/*.zip` exists. Code is `E2E<MMDD>-FT-<n>`. `--expect key=value`, `--clip NAME` override. |
| `$PY $R19/check_upload.py <sessionId> c3\|c6 [--n 1]` | The server record: status valid; before a reveal only the code is visible (API and UI); presses **Show values** in the web UI and compares the codes; screenshots `C5-before-show-n<N>`, `C5-after-show-n<N>` (N = `--n`; installation ids blacked out). The reveal is audited: run it once per session. |
| `$PY $R19/set_site_token.py --data-dir <app data dir> [--key K\|--paris\|--clear] [--drop-installation-id]` | Writes the clinic token into the app's `config/settings.json` (app stopped), never prints it. Default key: this run's clinic. Needed when typing the token in Settings is not wanted. |

Session ids: the folder name is `<date>_<code>_<sessionId>`; the id is its last part.

## Server relay (C8)

`$PY $R19/relay.py` (in the background) forwards `localhost:10002` to the server on 10001. The app under test is built for 10002, so stopping the relay
takes the server away from the app without root and without touching the server.

## Linux virtual microphone

`mic.sh up` (virtual source "E2E Virtual Mic" as the default PipeWire source) / `tone` (sine plus white noise: a pure tone makes the server reject the ZIP) / `play FILE` / `loop FILE` / `check` / `down`. Needs `pw-loopback`,
`pw-play`, `pactl`, `ffmpeg`. It changes the desktop's default microphone until `down`. Java Sound lists ALSA devices and `[default]`; the virtual mic is picked through `[default]`.

## Self-test of the checkers (no app needed)

`selftest_fake_session.py --out <dir> --n 9 [--upload]` builds a hand-made session folder with the C3 values (and uploads its ZIP as a fake computer; the session stays on the
server). Run `check_session.py <folder> c3 --n 9` and `check_upload.py <id> c3 --n 9`; both must pass. Changing a value (`--expect weight=72.6`) or removing the clip must make them fail.
Use a scratch `E2E_MMDD` (for example 0001) with its own `E2E_CONTEXT` / `E2E_SECRETS` so no stray session lands in the real run's clinic. Not a run step.

## Reused / changed in common/

New `common/state.py` (context and secrets files, login, `redact`, `blackout_ids`). `common.py`, `ui.py`, `pe.py` are used unchanged.
