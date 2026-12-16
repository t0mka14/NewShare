# UI dev notes

Terse reference for `ui/`/`navigation/` work. See `docs/Project_Specification.md` §5.2 (layers),
§10.3 (testTags), §13 decision 36 (legacy 1:1 restyle) for the normative rules; this is the
practical companion.

## Visual language (extracted from `/home/tomas/IdeaProjects/shareapp`)

- **Material3 only** (the Material2 stack was dropped 2026-07-16 at user request; there must
  be no `androidx.compose.material.*` widget imports — `androidx.compose.material.icons.*`
  is the icon artifacts' namespace and is fine). **One M3 theme** (the second one,
  `ShareLegacyM3Theme`, was folded into it 2026-08-22):
  `org.example.app.ui.theme.ShareTheme`, a full `ColorScheme` from the legacy seed values
  (`shareapp/src/main/kotlin/materials/Color.kt`) with `secondary`/`tertiary` remapped to the
  legacy tertiary green — this app's screens use `secondary` as the green accent: primary
  `#00668A`, secondary `#006E2A` (light) / `#7BD0FF`, `#64DF7A` (dark). `ShareAccentOrange`/
  `ShareAccentOrangeContainer` are the legacy `SoundLevelBar` accent family (calibration bar).
  No screen applies a theme of its own: `Main.kt` wraps `RootContent` in `ShareTheme` and the
  test `ScenarioApp` does the same, so scenario screenshots match production. Previews are the
  exception — neither `PreviewHarness` nor the IDE preview pane wraps its content, so
  `CalibrationPreviews`/`EditorPreviews` apply `ShareTheme` themselves.
- **Type scale**: the app-wide `ShareTheme` is proportioned like the legacy's but capped; the
  former M2 slots map onto M3 at identical sizes (`headlineLarge` 40sp ←h4, `headlineMedium`
  32sp ←h5, `headlineSmall` 22sp ←h6, `titleMedium` 18sp ←subtitle1, `bodyLarge` 20sp ←body1,
  `bodyMedium` 16sp ←body2, `labelLarge` 18sp ←button, `bodySmall` 13sp ←caption), all Roboto
  (M3 has no `defaultFontFamily`; every slot sets it explicitly). Task/Calibration used to
  read the legacy literal sizes through `ShareLegacyM3Theme`, whose slot names were inverted
  (`bodySmall` 18sp larger than `bodyMedium` 20sp larger than `bodyLarge` 16sp); when it was
  folded in, each call site moved to the `ShareTheme` slot of the *same size* — task titles
  35sp→`headlineMedium` 32sp, the timer 30sp→`headlineMedium`, button top-lines and question
  text 20sp→`bodyLarge`, button subtitles 18sp→`titleMedium`, instruction-card text
  16sp→`bodyMedium`, validation errors 12sp→`bodySmall` 13sp. Button labels are the one real
  change: legacy 30sp → `labelLarge` 18sp, the M3 button slot the rest of the app already
  uses.
- **Shapes**: `small` 8dp corners, `medium` 16dp, `large` = pill (`RoundedCornerShape(50)`,
  the legacy `materials/Shapes.kt`'s `RoundedCornerShape(200.dp)` in relative form). Used on
  Back/navigation buttons.
- **Spacing**: content columns are fraction-width (`fillMaxWidth(0.6-0.9f)`) or weighted, never
  fixed dp widths — this fixes the *actual* legacy scaling bugs (fixed `.width(350.dp)` buttons,
  `fillMaxSize(0.5f)` canvases). Screen padding is 20-32dp; card padding 16dp.
- **Fonts and icons**: the legacy Roboto TTFs are classpath resources (`fonts/roboto/`), loaded
  by the theme (the original's working-directory `File` loading was a packaging bug).
  Material icon packs are bundled (`material-icons-extended` 1.7.3, the final release of the
  icon artifacts — icons stopped being versioned with Compose there); the legacy task screen's
  Play/Close/Refresh/arrows/volume icons render 1:1.
- **Dialogs**: always Compose-level (`AlertDialog` inside the window scene), never a second OS
  window — required for `runComposeUiTest` to drive them (§5.2, §10.3).

## Screen inventory

| Screen | Component (`navigation/`) | Content (`ui/`) | testTag prefix |
|---|---|---|---|
| Main menu | `MainMenuComponent` | `MainMenuContent` | `mainMenu.*` |
| Protocol picker (>1 protocol) | `ProtocolPickerComponent` | `ProtocolPickerContent` | `protocolPicker.*` |
| Settings | `SettingsComponent` | `SettingsContent` | `settings.*` |
| Patient info | `PatientInfoComponent` | `PatientInfoContent` | `patientInfo.*` |
| Calibration | `CalibrationComponent` (child of `SessionComponent`) | `CalibrationContent` | `calibration.*` |
| Task (VOCAL/QUESTIONNAIRE/INFO) | `TaskComponent` (child of `SessionComponent`) | `TaskContent` + `TaskIndicators` | `task.*`, `questionnaire.*` |
| Device-lost dialog | n/a (driven by `TaskComponent`/`CalibrationComponent` state) | `DeviceLostDialog` | `deviceLostDialog.*` / `*.errorDialog.deviceLost` |
| Editor | `EditorComponent` | `EditorContent` | `editor.*` |
| Processing | `ProcessingComponent` | `ProcessingContent` | `processing.*` |
| Session summary | n/a (stateless stub) | `SessionSummaryContent` | `sessionSummary.*` |
| Upload | `UploadComponent` | `UploadContent` | `upload.*` |
| Session browser | `SessionBrowserComponent` | `SessionBrowserContent` | `sessionBrowser.*` |
| Blocking (no config) | n/a | `BlockingContent` | `blocking.*` |

`RootComponent`/`RootContent` own top-level navigation (`Config` sealed interface → `Child`
sealed class); `SessionComponent`/`SessionContent` own the in-progress-examination sub-stack
(Bootstrapping → Calibration → TaskScreen×N → Failed). Post-protocol flow:
`SessionComponent.onSessionEnded(folderName)` → `Editor` (only if `enableEditor`) → `Processing`
→ `SessionSummary`. From the session browser, Editor/Processing are pushed with
`returnToBrowser = true` and pop back instead.

`TaskComponent.State` carries everything the task screen needs directly — position/total among
navigable instances, the device list + device-in-use, `taskLengthSeconds` (timer highlight),
`nextTaskTitleKey` (legacy next-task button label), and per-content-type fields
(`Content.Vocal.showIndicator`/`exampleAudioAvailable`, `Content.Questionnaire.questions`) — computed
once by `SessionComponent` from the expanded task-instance list it already holds. There is no
re-expansion in the UI layer.

### Legacy task-screen layout and tag-role mapping (§13 decision 36)

`TaskContent` is a 1:1 copy of the legacy `StandardProtocolScreen`: title block ("Task X/Y"
over the 35sp title, repetition appended to the title line), instruction card(s) with the
example-audio row between them (hidden on repetitions > 1, where the component also swaps
the first card's key for `task.repeatInstruction`, decision 58), a weighted middle area (level
circle/waveform or the questionnaire), the legacy timer card (invisible until a take runs,
green once `taskLengthSeconds` is reached), and the legacy 3-button bottom row:

- *Left slot*: empty. The legacy prev-task button was gated behind a `showBackButton`
  preference defaulting to false; this app has no task back-navigation. The slot keeps the
  state button centered.
- *Center*: the legacy Start→Stop→Again cycling button. Its testTag follows its current role:
  `task.startButton` (Idle/Failed → `onStart`), `task.stopButton` (Capturing → `onStop`),
  `task.repeatButton` (Stopped → `onRepeat`, disabled when `!canRepeat`). VOCAL only.
- *Right slot*: the legacy next-task button ("Next task" over the upcoming task's title, or
  `task.endOfProtocol` on the last). On an unrecorded skippable task it performs `onSkip` and
  carries `task.skipButton`; otherwise `task.nextButton` → `onNext`. The legacy app had no
  skip concept — this mapping keeps `canSkip` reachable without a fourth button.

### Questionnaire pane

The questions sit in a 1 dp rounded frame that fills the middle area, so its size does not change
when questions appear or disappear. The list scrolls inside the frame, with its scrollbar (F-091).
A divider separates adjacent questions.

`Content.Questionnaire.questions` holds only the visible questions, already in display order, and
`indentLevels` holds their `showIf` depths. `TaskContent` renders that list as given and does not
evaluate rules itself; the rules are in `domain/config/QuestionRules.kt`.

There are two orders, on purpose:

- **Evaluation and answers** use config order (§4.2.1).
- **Display** puts a conditional question directly below its source, after any earlier conditional
  questions of that source, indented 24 dp per rule depth up to 3 levels.

The web preview keeps config order and indents flat, so the two can differ when a protocol does not
place a conditional question right after its source. Display order is not part of the contract.

Each question is wrapped in `key(questionKey)`, so focus stays with its question when another
question is inserted above it. This matters only when an answer changes without a click, because a
mouse click on a radio button moves focus anyway.

`CalibrationContent` is the legacy `CalibrationScreen` (mic-position photo + vertical
`SoundLevelBar` with the configured loudness band, pill Back / Continue buttons). Back aborts
to the main menu via `SessionContent`'s `onBackToMenu` (the session component's destroy stops
the recorder). The device dropdown has no legacy counterpart and stays below the bar row
(§8.5 requires device selection here).

## Participant form (decision 71)

`PatientInfoContent` lays out the fields; `PatientFieldInput` picks one control per field from
`PatientFieldCatalogue.kindOf(field)` (never from `type` directly, so the fallback to text lives
in one place).

| Kind | Control | Events (`PatientInfoComponent`) |
|---|---|---|
| text | `OutlinedTextField`, shows `placeholder` | `onFieldChanged`, `onFieldFocusLost` |
| `sex`, `education` | `RadioSelector`, no clearing | `onFieldChanged` |
| `SINGLE_CHOICE` | `RadioSelector` or `DropdownSelector` (unknown `display` = radio) | `onOptionClicked` (the chosen radio again clears it), `onFieldCleared` |
| `MULTIPLE_CHOICE` | `CheckboxSelector` | `onOptionClicked` toggles |
| `NUMBER` | text field with the `unit` as trailing text | `onFieldChanged`, `onFieldFocusLost` |
| `DATE` | `DateField` | `onFieldChanged`, `onFieldCleared` |

- **`CheckboxSelector`** (`DropdownSelector.kt`) is `RadioSelector` with checkboxes: the same
  label/tag contract, one `toggleable` row per item.
- **Clearing** exists only for optional fields (`onFieldCleared` ignores required ones): an
  optional dropdown gets an empty entry first (label `patientInfo.chooseOption`, tag value `""`), an
  optional date a clear button.
- **Number input** is normalised in the component (`TypedFieldValues.normalizeNumber`: trimmed,
  comma to point); the field only keeps the cursor where the user left it.
- **Errors wait for the click to end** (`AfterClick` in `PatientInfoContent.kt`): a mouse press takes
  the focus from a text field, and an error line appearing before the release would move the
  pressed control away and lose the click. Keyboard focus changes show the error at once.
- **Option labels** are `localization.resolvePlain(option.labelKey)`; option tags use the stored
  `value`, never the label.
- **Test tags:** `field(name)` (the control, or the group of radios/checkboxes),
  `fieldOption(name, value)`, `fieldError(name)`, `fieldCalendar(name)` (opens the calendar), `fieldClear(name)` (only while an optional date
  has an answer), and `DATE_DIALOG`, `DATE_CONFIRM_BUTTON`, `DATE_CANCEL_BUTTON`.
- **Error texts** are `patientInfo.error.*` (`notANumber`, `notAWholeNumber`, `outOfRange`,
  `belowMin`, `aboveMax`, `date`), English and Czech; the range ones take `{min}` and `{max}`.

### `DateField`

A read-only `OutlinedTextField` showing the stored ISO date; click, Enter or Space opens a
Material3 `DatePickerDialog` (years 1600..2999) with typed entry; Confirm is disabled while the
typed date is incomplete or not a real date.

- **The dialog changes the JVM default locale while it is open.** Material3's date picker takes
  its month and weekday names and typed format from `Locale.getDefault()` and has no parameter
  for them, so the app language would otherwise not apply. `DefaultLocaleOverride` sets it when
  the dialog is remembered and restores the default and the DISPLAY and FORMAT categories when it
  is forgotten or abandoned. Anything else reading the default locale in that time sees the
  override; tests check that it is restored.
- **English is `en-SE`, not `en-US`/`en-GB`,** so the typed format is `yyyy-MM-dd`, the same as
  the stored one (the two big orders are easily mistaken for each other). Region also sets the
  first weekday: without one the JVM starts weeks on Sunday. Czech is `cs-CZ`.
- **The conversion is UTC only.** The picker counts a day as that day's midnight in UTC;
  `isoDateToPickerMillis` and `pickerMillisToIsoDate` use `ZoneOffset.UTC` both ways. Any other
  zone shifts the date by a day for some users. Tests run with several system zones.

## Add-a-screen checklist

1. **Component** (`navigation/XyzComponent.kt`): interface with `state: Value<State>` + event
   methods; `DefaultXyzComponent` constructor-injected from `AppContainer`'s ports/use cases
   (never wires new ports itself — if a new port is needed, that's a cross-team interface change,
   coordinate through the lead). No `java.io.File`; `Path` via the repositories is fine.
2. **Content** (`ui/XyzContent.kt`): stateless `@Composable fun XyzContent(component: XyzComponent,
   localization: UiLocalization, ...)`. Read `component.state.subscribeAsState()`, render, forward
   events — no logic, no display literals (`localization.resolve("key")` only).
3. **testTags**: add a nested `object Xyz` to `TestTags.kt`; one tag per interactive element.
   Per-row/dynamic items are functions (`fun rowTag(id: String) = "xyz.row.$id"`), never
   string-interpolated ad hoc at the call site.
4. **Strings**: add every new key to `BuiltinStrings.en` (dotted `area.element[.detail]`,
   placeholders as `{name}`) — config-driven text (task titles/instructions) uses
   `titleKey`/`instructionKeys` from the config model instead, never a built-in key.
5. **Wiring**: add the `Config`/`Child` cases in `RootComponent` (or the owning parent component)
   and the `when` branch in the corresponding `Content` dispatcher (`RootContent`/`SessionContent`).
6. **Tests**: a component-level test (`navigation/XyzComponentTest.kt`, fakes only, no Compose) per
   state transition — this is the primary bar. Add a Compose smoke test
   (`ui/NewScreensSmokeTest.kt` or a dedicated file) only for screens with non-trivial rendering
   code (custom `Canvas`/`pointerInput`/gesture handling) that a component test can't exercise.
7. Run `./gradlew :app:test` before calling it done.
