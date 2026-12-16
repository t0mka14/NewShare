package org.example.app.ui

/**
 * Stable `Modifier.testTag(...)` constants shared by prod and test code (§10.3).
 * Every interactive composable gets a tag from here — no ad-hoc string literals
 * at call sites, so a rename is a one-place edit and UI tests can't typo a tag.
 *
 * Structure/ownership (§10 boundary): QA owns this object's shape — one nested
 * object per screen, `SCREAMING_SNAKE_CASE` constants holding `"screen.element"`
 * strings (dot-separated, matching the §10.3 examples: `task.startButton`,
 * `calibration.confirmButton`, `patientInfo.field.code`). Per-item/dynamic tags
 * (e.g. one text field per configured patient field) are functions, not
 * constants, since the set of items comes from the remote config (§6) and isn't
 * known at compile time.
 *
 * UI-engineer adds tags here as each screen is built and wires the matching
 * `Modifier.testTag(...)` into the composable — this object only reserves the
 * naming convention and the tags already known to be needed. `Upload`/
 * `SessionBrowser`/`Editor` tags are reserved ahead of their chunk (placeholder
 * screens exist for the first two in the meantime, §12 "current state").
 */
object TestTags {

    /** Main menu (§3): New examination / Settings / protocol PDF / Upload / Sessions, plus
     * the top-right language flag. */
    object MainMenu {
        const val START_PROTOCOL_BUTTON = "mainMenu.startProtocolButton"
        const val UPLOAD_BUTTON = "mainMenu.uploadButton"
        const val SETTINGS_BUTTON = "mainMenu.settingsButton"
        const val SESSION_BROWSER_BUTTON = "mainMenu.sessionBrowserButton"
        /** Info lines under the title (§13 decision 54); absent when there is no value. */
        const val SITE_NAME = "mainMenu.siteName"
        const val APP_VERSION = "mainMenu.appVersion"
        /** "Offline - using the configuration saved on <date>" (F-048); absent while online. */
        const val OFFLINE_NOTICE = "mainMenu.offlineNotice"
        /** "No protocol is currently configured for this site." under New examination; only with a protocol-less config. */
        const val NO_PROTOCOL_MESSAGE = "mainMenu.noProtocolMessage"
        const val PROTOCOL_PDF_BUTTON = "mainMenu.protocolPdfButton"
        const val LANGUAGE_SELECTOR = "mainMenu.languageSelector"

        /** §8.4 one-time "interrupted sessions were recovered" dialog. */
        const val RECOVERY_DIALOG = "mainMenu.recovery.dialog"
        const val RECOVERY_LIST = "mainMenu.recovery.list"
        const val RECOVERY_OPEN_SESSIONS_BUTTON = "mainMenu.recovery.openSessionsButton"
        const val RECOVERY_OK_BUTTON = "mainMenu.recovery.okButton"

        /** One entry of the protocol-PDF picker, shown only when several protocols declare one. */
        fun protocolPdfOption(protocolName: String, project: String? = null) =
            "mainMenu.protocolPdfOption." + (project?.let { "$it/" } ?: "") + protocolName

        /** One language of the top-right flag dropdown, e.g. `mainMenu.languageOption.cs`. */
        fun languageOption(language: String) = "mainMenu.languageOption.$language"
    }

    /** Patient info screen (§8.10 participant.json; fields are config-driven, §6.2). */
    object PatientInfo {
        const val CONTINUE_BUTTON = "patientInfo.continueButton"
        const val BACK_BUTTON = "patientInfo.backButton"
        const val ERROR_TEXT = "patientInfo.errorText"

        /** One control per configured `PatientField.name` (text, number or date input, dropdown
         *  trigger, group of radio buttons or checkboxes), e.g. `patientInfo.field.patient_code`. */
        fun field(fieldName: String) = "patientInfo.field.$fieldName"

        /** One radio button, checkbox or dropdown item, by stored value and not by label, e.g.
         *  `patientInfo.fieldOption.sex.male`. The empty entry of an optional dropdown has the value "". */
        fun fieldOption(fieldName: String, option: String) = "patientInfo.fieldOption.$fieldName.$option"

        /** Validation error text for one configured field, child of [field]. */
        fun fieldError(fieldName: String) = "patientInfo.fieldError.$fieldName"

        /** Clears the answer of an optional date field; shown only while it has one. */
        fun fieldClear(fieldName: String) = "patientInfo.fieldClear.$fieldName"

        /** Opens the calendar of a date field, as a click on the field itself does. */
        fun fieldCalendar(fieldName: String) = "patientInfo.fieldCalendar.$fieldName"

        /** The calendar dialog of a date field; only one can be open. */
        const val DATE_DIALOG = "patientInfo.dateDialog"
        const val DATE_CONFIRM_BUTTON = "patientInfo.dateDialog.confirmButton"
        const val DATE_CANCEL_BUTTON = "patientInfo.dateDialog.cancelButton"
    }

    /** Calibration screen (§6.2 CALIBRATION task, mandatory before the first VOCAL task). */
    object Calibration {
        const val CONFIRM_BUTTON = "calibration.confirmButton"
        const val LEVEL_INDICATOR = "calibration.levelIndicator"
        const val MIC_IMAGE = "calibration.micImage"
        const val CONTENT = "calibration.content"
        const val DEVICE_LOST_ERROR = "calibration.deviceLostError"
        const val DEVICE_SELECT = "calibration.deviceSelect"
        const val MIC_ERROR = "calibration.micError"
        const val MIC_ERROR_RESTART = "calibration.micErrorRestart"
        const val RETRY_BUTTON = "calibration.retryButton"
    }

    /** Task screen state machine (§8.6): Idle/Capturing/Stopped/Failed button set. */
    object Task {
        const val CONTENT = "task.content"
        const val START_BUTTON = "task.startButton"
        const val STOP_BUTTON = "task.stopButton"
        const val REPEAT_BUTTON = "task.repeatButton"
        const val REPEAT_HOLD_HINT = "task.repeatHoldHint"
        const val NEXT_BUTTON = "task.nextButton"
        const val SKIP_BUTTON = "task.skipButton"
        /** "Skip this task?" confirmation (F-022). */
        const val SKIP_DIALOG = "task.skipDialog"
        const val SKIP_CONFIRM_BUTTON = "task.skipConfirmButton"
        const val SKIP_CANCEL_BUTTON = "task.skipCancelButton"
        /** Notice that the previous task was skipped, on the screen after it. */
        const val PREVIOUS_SKIPPED_NOTICE = "task.previousSkippedNotice"
        const val LEVEL_INDICATOR = "task.levelIndicator"
        /** VOCAL only: the instruction cards, which scroll when the window is too short. */
        const val INSTRUCTIONS = "task.instructions"
        const val INSTRUCTIONS_SCROLLBAR = "task.instructionsScrollbar"
        /** READING only: the passage panel, shown on every repetition. */
        const val READING_PASSAGE = "task.readingPassage"
        const val ERROR_DIALOG = "task.errorDialog"
        const val ERROR_DIALOG_DISMISS_BUTTON = "task.errorDialogDismissButton"
        const val DEVICE_LOST_ERROR = "task.errorDialog.deviceLost"

        /** Example-audio playback button (§8.6, follow-up) — disabled while `Capturing`. */
        const val EXAMPLE_AUDIO_BUTTON = "task.exampleAudioButton"

        /** VIDEO task: the live camera preview surface. */
        const val VIDEO_PREVIEW = "task.videoPreview"

        /** VIDEO task: inline capture-failure message (no dialog — the screen stays usable). */
        const val VIDEO_ERROR = "task.videoError"

        /** VIDEO task: shown while the camera is opening, before the first frame. */
        const val VIDEO_STARTING = "task.videoStarting"

        /** VOCAL task with `recordVideo`: the camera is unusable and takes record audio only. */
        const val VIDEO_AUDIO_ONLY = "task.videoAudioOnly"

        /** VIDEO task: PTZ cluster. Absent unless the host has a PTZ backend *and* `havePTZ`. */
        const val PTZ_CONTROLS = "task.ptzControls"
        fun ptzButton(action: String) = "task.ptz.$action"
    }

    /** QUESTIONNAIRE task rendering (§8.6): one answer input per configured question. */
    object Questionnaire {
        /** The scrolling list of questions, and its scrollbar (shown only while the questions overflow). */
        const val CONTAINER = "questionnaire.container"
        const val SCROLLBAR = "questionnaire.scrollbar"

        /** The bordered frame around the question pane (fixed size; CONTAINER and SCROLLBAR sit inside it). */
        const val FRAME = "questionnaire.frame"

        /** The divider between two adjacent questions; one node per divider, none after the last question. */
        const val DIVIDER = "questionnaire.divider"

        fun answerField(questionKey: String) = "questionnaire.answer.$questionKey"

        /** One option toggle (radio/checkbox) within a SINGLE_CHOICE/MULTIPLE_CHOICE question. */
        fun answerOption(questionKey: String, option: String) = "questionnaire.answer.$questionKey.$option"

        /** Per-question validation error text, child of [answerField]. */
        fun validationError(questionKey: String) = "questionnaire.validationError.$questionKey"
    }

    /** Device-loss reconnect dialog (§8.5) — blocking Compose dialog, not an OS window (§5.2). */
    object DeviceLostDialog {
        /** One-click retry with the same device that was in use before the loss. */
        const val RECONNECT_BUTTON = "deviceLostDialog.reconnectButton"
        const val DEVICE_SELECT = "deviceLostDialog.deviceSelect"

        /** Confirms a device picked via [DEVICE_SELECT] (two-step select-then-resume flows). */
        const val RESUME_BUTTON = "deviceLostDialog.resumeButton"
    }

    /** Session-start failure and the post-protocol summary stub (§8.6 Bootstrapping/Failed). */
    object Session {
        const val FAILED_MESSAGE = "session.failedMessage"
        const val BACK_TO_MENU_BUTTON = "session.backToMenuButton"
    }

    /** Minimal post-protocol summary shown before returning to the main menu. */
    object SessionSummary {
        const val DONE_BUTTON = "sessionSummary.doneButton"
        const val PROCESSED_TEXT = "sessionSummary.processedText"
    }

    /** Waveform boundary editor (§8.7), shown when `enableEditor` is true. */
    object Editor {
        const val WAVEFORM_CANVAS = "editor.waveformCanvas"
        const val START_BOUNDARY_HANDLE = "editor.startBoundaryHandle"
        const val STOP_BOUNDARY_HANDLE = "editor.stopBoundaryHandle"
        const val PLAY_SEGMENT_BUTTON = "editor.playSegmentButton"
        const val PREVIOUS_SEGMENT_BUTTON = "editor.previousSegmentButton"
        const val NAVIGATION_GROUP = "editor.navigationGroup"
        const val ACTIONS_GROUP = "editor.actionsGroup"
        const val NEXT_SEGMENT_BUTTON = "editor.nextSegmentButton"
        const val ACCEPT_BUTTON = "editor.acceptButton"
        const val SEGMENT_LABEL = "editor.segmentLabel"
        const val RESET_SEGMENT_BUTTON = "editor.resetSegmentButton"
        const val DISCARD_BUTTON = "editor.discardButton"
        const val DISCARD_DIALOG = "editor.discardDialog"
        const val DISCARD_CONFIRM_BUTTON = "editor.discardConfirmButton"
        const val DISCARD_CANCEL_BUTTON = "editor.discardCancelButton"

        // Enhanced editor (cut / zoom).
        const val ZOOM_IN_BUTTON = "editor.zoomInButton"
        const val ZOOM_OUT_BUTTON = "editor.zoomOutButton"
        const val ZOOM_FIT_BUTTON = "editor.zoomFitButton"
        const val PAN_BAR = "editor.panBar"
        const val SELECTION_LABEL = "editor.selectionLabel"
        const val SELECTION_BAND = "editor.selectionBand"
        const val SELECTION_START_HANDLE = "editor.selectionStartHandle"
        const val SELECTION_STOP_HANDLE = "editor.selectionStopHandle"
        const val SELECTION_GROUP = "editor.selectionGroup"
        const val PLAY_SELECTION_BUTTON = "editor.playSelectionButton"
        const val CUT_SELECTION_BUTTON = "editor.cutSelectionButton"
        const val CLEAR_SELECTION_BUTTON = "editor.clearSelectionButton"
        const val CUT_REJECTION_MESSAGE = "editor.cutRejectionMessage"
        const val VIDEO_NOT_CUT_NOTE = "editor.videoNotCutNote"
        const val DURATION_LABEL = "editor.durationLabel"
        const val CUT_BAND_PREFIX = "editor.cutBand."
        const val RESTORE_CUT_BUTTON_PREFIX = "editor.restoreCutButton."
        fun cutBand(index: Int) = CUT_BAND_PREFIX + index
        fun restoreCutButton(index: Int) = RESTORE_CUT_BUTTON_PREFIX + index
    }

    /** Processing progress screen (§8.8) — blocks navigation while `ProcessSessionUseCase` runs. */
    object Processing {
        const val STEP_LABEL = "processing.stepLabel"
        const val PROGRESS_BAR = "processing.progressBar"
        const val ERROR_TEXT = "processing.errorText"
        const val RETRY_BUTTON = "processing.retryButton"
        const val BACK_BUTTON = "processing.backButton"
    }

    /** Protocol picker (§3 follow-up) — shown on the main menu only when the config has more
     * than one protocol; a single-protocol config skips straight to patient info. */
    object ProtocolPicker {
        /** Project-qualified: the same protocol name can be listed under several projects. */
        fun protocolButton(protocolName: String, project: String? = null) =
            "protocolPicker.protocolButton." + (project?.let { "$it/" } ?: "") + protocolName
        fun projectHeader(project: String) = "protocolPicker.projectHeader.$project"
        /** The protocol's `descriptionKey` line under its button; same qualification as [protocolButton]. */
        fun protocolDescription(protocolName: String, project: String? = null) =
            "protocolPicker.protocolDescription." + (project?.let { "$it/" } ?: "") + protocolName
        const val BACK_BUTTON = "protocolPicker.backButton"
    }

    /** Upload screen (§8.9), reached via the main-screen Upload button. */
    object Upload {
        const val UPLOAD_BUTTON = "upload.uploadButton"
        const val BACK_BUTTON = "upload.backButton"
        const val PROGRESS_BAR = "upload.progressBar"
        const val READY_COUNT_TEXT = "upload.readyCountText"
        const val SUCCESS_MESSAGE = "upload.successMessage"

        /** One row per session eligible for upload; error reason is a child of the row, §8.9. */
        fun sessionRow(sessionId: String) = "upload.sessionRow.$sessionId"
        fun sessionErrorText(sessionId: String) = "upload.sessionErrorText.$sessionId"
        fun sessionInfo(sessionId: String) = "upload.sessionInfo.$sessionId"
    }

    /** Session browser (§8.11). */
    object SessionBrowser {
        const val BACK_BUTTON = "sessionBrowser.backButton"
        const val GO_TO_UPLOAD_BUTTON = "sessionBrowser.goToUploadButton"
        /** The one result line after processing started from Sessions (F-104); absent when none. */
        const val RESULT_MESSAGE = "sessionBrowser.resultMessage"

        fun sessionRow(sessionId: String) = "sessionBrowser.sessionRow.$sessionId"
        fun reprocessButton(sessionId: String) = "sessionBrowser.reprocessButton.$sessionId"
        fun openEditorButton(sessionId: String) = "sessionBrowser.openEditorButton.$sessionId"
        fun retryUploadButton(sessionId: String) = "sessionBrowser.retryUploadButton.$sessionId"
    }

    /** Settings screen (§3): mic device, site token, installation ID, language, refresh config. */
    object Settings {
        const val DEVICE_SELECT = "settings.deviceSelect"
        /** Re-enumerates the devices listed in [DEVICE_SELECT]. */
        const val DEVICE_REFRESH_BUTTON = "settings.deviceRefreshButton"
        /** Where a preselected (not yet saved) microphone came from; absent once the examiner picked one. */
        /** Camera dropdown next to the microphone one (F-019). */
        const val CAMERA_SELECT = "settings.cameraSelect"
        /** Shown instead of the dropdown while cameras are being listed. */
        const val CAMERA_LOADING = "settings.cameraLoading"
        const val CAMERA_NONE_NOTE = "settings.cameraNoneNote"
        const val CAMERA_AUTOMATIC_OPTION = "settings.cameraOption.automatic"
        fun cameraOption(deviceId: String) = "settings.cameraOption.$deviceId"
        const val DEVICE_DEFAULT_HINT = "settings.deviceDefaultHint"
        /** Microphone level slider under the device dropdown (§13 decision 44). */
        const val MIC_GAIN_SLIDER = "settings.micGainSlider"
        const val MIC_GAIN_VALUE = "settings.micGainValue"
        /** Note under the slider when the selected device's level cannot be read. */
        const val MIC_GAIN_UNAVAILABLE = "settings.micGainUnavailable"
        /** Clears the local level override; shown only while one exists and the config has a default. */
        const val MIC_GAIN_RESET_BUTTON = "settings.micGainResetButton"
        const val SITE_TOKEN_FIELD = "settings.siteTokenField"
        /** Read-only text: this computer's generated installation ID. */
        const val INSTALLATION_ID_FIELD = "settings.installationIdField"
        const val LANGUAGE_SELECT = "settings.languageSelect"
        const val REFRESH_CONFIG_BUTTON = "settings.refreshConfigButton"
        /** Note shown while the server says this computer belongs to another site (§13 decision 62). */
        const val OTHER_SITE_NOTE = "settings.otherSiteNote"
        const val BACK_BUTTON = "settings.backButton"

        /** One selectable item per enumerated device within [DEVICE_SELECT]'s dropdown. */
        fun deviceOption(deviceId: String) = "settings.deviceOption.$deviceId"

        /** One selectable item per configured language within [LANGUAGE_SELECT]'s dropdown. */
        fun languageOption(language: String) = "settings.languageOption.$language"
        /** Live recording indicator dropdown (§13 decision 53). */
        const val INDICATOR_SELECT = "settings.indicatorSelect"
        /** One item per `IndicatorType` within [INDICATOR_SELECT]'s dropdown, e.g. `settings.indicatorOption.WAVEFORM`. */
        fun indicatorOption(type: String) = "settings.indicatorOption.$type"
        /** Clears the local indicator override; shown only while one exists. */
        const val INDICATOR_RESET_BUTTON = "settings.indicatorResetButton"
        /** Material Switch enabling the enhanced editor (cut-outs, zoom). */
        const val ENHANCED_EDITOR_SWITCH = "settings.enhancedEditorSwitch"
    }

    /** Last-resort uncaught-error dialog rendered over any screen (ErrorReporter). */
    object ErrorDialog {
        const val DIALOG = "errorDialog"
        const val MESSAGE = "errorDialog.message"
        const val DISMISS_BUTTON = "errorDialog.dismissButton"
        const val EXIT_BUTTON = "errorDialog.exitButton"
    }

    /** Blocking screens with no config / no cache (§6.1) and the single-instance message (§5.2). */
    object Blocking {
        const val CONFIGURATION_REQUIRED_MESSAGE = "blocking.configurationRequiredMessage"
        const val SINGLE_INSTANCE_MESSAGE = "blocking.singleInstanceMessage"
        const val OPEN_SETTINGS_BUTTON = "blocking.openSettingsButton"
    }
}
