# Spec: typed fields in the participant form shown before a protocol

Approved 2026-12-16. Done the same day, run 19 included ([report](testing/e2e/reports/2026-12-16-run-19-typed-participant-fields/report.md)).

**Goal:** examiners click or pick structured values (choice, number, date) instead of typing codes, and one bad field never blocks a config.
**Source:** `02_desktop_brief.md` and `03_desktop_e2e_test_plan.md`. They are in `task_protocoller_web_app` (branch `newshare`), not in this repo. The contract is §5.1 of the web's JSON spec.
**Deliverable:** code, tests and docs in NewShare, on a new local branch `patient-field-types` from `old_ui`, in its own worktree. I commit per increment and push nothing.

## Done when
1. `SINGLE_CHOICE`, `MULTIPLE_CHOICE`, `NUMBER` and `DATE` show their own controls and store the values the contract defines.
2. Test plan parts A (A1–A12) and B (B1–B7) pass as automated scenarios, and the existing suite still passes.
3. An unknown `type` or unusable `options` gives a text field and a logged warning; the config still loads.
4. Fields without a `type` and catalogue fields (`sex`, `patient_code`, …) behave as they do today.
5. Parts C (live server) and D (old build, v1.0.6) are a permanent run in the existing E2E suite, `docs/testing/e2e/`, with reusable scripts.
6. That run has been carried out once from those scripts, with a report and no open blocker or major finding.

## Increments
0. **Setup (me):** create the branch, save this spec as `docs/SPEC-patient-field-types.md`, copy the web sample in as a test fixture.
1. **Domain (`domain-engineer`, Opus):** `PatientField`, tolerant decoding, `PatientFieldCatalogue.kindOf(field)`, `ParticipantValidator`, `ConfigValidator` warnings, unit tests. → Checkpoint: unit tests green, each new rule seen failing first.
2. **Review of 1 (separate Opus agent):** stored values, number limits, fallback to text, old configs unchanged. Fixes go in before step 3.
3. **Form (`ui-engineer`, Opus):** `PatientInfoComponent`, controls in `PatientInfoContent.kt`, clearing, English and Czech messages, component and UI tests. → Checkpoint: screenshots for you.
4. **Tests (`qa-engineer`, Sonnet):** written from the test plan, not from the code. App bugs go back to the engineer; tests are not bent to fit.
   - **4a. Automated, parts A and B:** scenario tests in `app/src/test/.../ui/scenario/`, run by `./gradlew :app:test`.
   - **4b. E2E suite, parts C and D:** a new "Run 19: Typed participant fields" section in `test-plan.md` (steps C1–C10 and D1–D5, coverage table in §8), plus code in `scripts/run-19/`:
     - create the protocol with all field types in the web editor, and check `/site-config`
     - change the label and options for C6 and C7
     - check the stored values in `participant.json`, the clip name, and the values the web shows after upload
     - a `README.md`, and an entry in `scripts/README.md`. Shared helpers go in `scripts/common/`; no ids or secrets in code.
   - App clicks stay runner steps through the hot-reload MCP, as in the other runs; the suite has no scripted app driver.
   - → Checkpoint: A and B green; run-19 scripts reviewed by me and checked against a server if one is reachable.
5. **Docs (Sonnet):** §5.1 in our JSON spec, a new decision 71 in the project spec, `docs/dev/ui.md` and `data-and-schemas.md`.
6. **Carry out run 19 (separate Sonnet runner):** uses only the plan section and scripts from 4b, so gaps in them show up. Needs web commit `4e734d8` or later, not production. Report in `reports/`, findings in `findings.md`. → Checkpoint: report.
7. **Final check:** `/verify` with a reviewer who wrote none of it, then I hand you the branch to merge.

## Decisions to veto
- **Clearing an optional answer:** clicking the chosen radio again clears it, the dropdown gets an empty entry, and the date gets a clear button tagged `fieldClear(name)`. Catalogue `sex` and `education` stay as they are.
- **Unanswered optional fields:** left out of `participant.json` if untouched, `""` if cleared. Text fields already work this way, and test A4 accepts both.
- **Date:** a read-only field that opens a calendar dialog with year selection and typed entry. A plain text box would need the `yyyy-MM-dd` hint that test A2 forbids.
- **Number:** a typed comma becomes a point immediately, so the form shows exactly what is stored.
- **Malformed settings** (for example `options` is not a list): also fall back to text with a warning, as `showIf` does. The brief doesn't cover this case.

## Test server (answered 2026-12-16)
Run 19 uses the local web container at `http://localhost:10001`. The default address in `gradle.properties` is production; run 19 in `docs/testing/e2e/test-plan.md` says how to build the app for the local server safely.

## Risks
- The suite's window and screenshot helpers are PowerShell. The new scripts will be Python so they work on both systems, but a run on Linux also needs a virtual microphone and may need other small adjustments.
- The calendar works in UTC, so a careless conversion shifts the date by a day. Tests will run in several time zones.
- 100 options with 200-character labels (A12) may need changes to the shared `RadioSelector` and `DropdownSelector`, which Settings also uses.

**Out of scope:** web changes, German texts (the app has only English and Czech), pushing, merging and releasing.
