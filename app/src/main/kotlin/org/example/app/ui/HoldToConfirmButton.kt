package org.example.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How long "Retry task" must be held before it fires (§13 decision 70). */
const val HOLD_TO_REPEAT_MILLIS = 1000

/** A press that begins this soon after entering Stopped is ignored entirely (a double-click on STOP). */
const val REPEAT_GUARD_MILLIS = 300

/** How long the "Hold to retry" hint stays after an early release. */
const val HINT_MILLIS = 2000

private const val FILL_RESET_MILLIS = 200

/**
 * Looks like the M3 [androidx.compose.material3.Button] but only confirms after a [holdMillis] hold
 * (pointer or Enter/Space/NumPadEnter), drawing a darker left-to-right fill while held. There is
 * deliberately no click path: a quick press calls [onTooShort] and the fill animates back.
 * [onConfirm] gets `true` when a key (not the pointer) confirmed, so the caller can keep focus.
 *
 * Each hold belongs to the input that started it: only that input's release ends it. A key hold
 * also ends when the button loses focus (its KeyUp would go elsewhere), and any hold ends without
 * firing when the button is disabled mid-hold.
 *
 * [guardKey] identifies one entry into the state that shows this button: when it changes the
 * [guardMillis] guard restarts; a press that begins before the guard is over is ignored entirely.
 */
@Composable
fun HoldToConfirmButton(
    onConfirm: (byKey: Boolean) -> Unit,
    onTooShort: () -> Unit,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    guardKey: Any? = null,
    holdMillis: Int = HOLD_TO_REPEAT_MILLIS,
    guardMillis: Int = REPEAT_GUARD_MILLIS,
    content: @Composable RowScope.() -> Unit,
) {
    val progress = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    var armed by remember { mutableStateOf(false) }
    var pressed by remember { mutableStateOf(false) }
    LaunchedEffect(guardKey) {
        armed = false
        delay(guardMillis.toLong())
        armed = true
    }

    val currentOnConfirm by rememberUpdatedState(onConfirm)
    val currentOnTooShort by rememberUpdatedState(onTooShort)
    val currentEnabled by rememberUpdatedState(enabled)
    val currentArmed by rememberUpdatedState(armed)

    // One hold at a time, owned by the input that started it.
    val state = remember { HoldState() }
    fun press(source: HoldSource) {
        if (!currentEnabled || !currentArmed || state.job != null) return
        pressed = true
        state.completed = false
        state.source = source
        state.job = scope.launch {
            progress.snapTo(0f)
            progress.animateTo(1f, tween(holdMillis, easing = LinearEasing))
            state.completed = true
            currentOnConfirm(source == HoldSource.KEY)
            progress.snapTo(0f)
        }
    }
    /** Ends the hold [source] started; [hint] is false for a cancel the clinician did not cause. */
    fun release(source: HoldSource, hint: Boolean = true) {
        val job = state.job ?: return
        if (state.source != source) return
        state.job = null
        state.source = null
        pressed = false
        if (state.completed) return
        job.cancel(CancellationException("released early"))
        scope.launch { progress.animateTo(0f, tween(FILL_RESET_MILLIS)) }
        if (hint) currentOnTooShort()
    }
    LaunchedEffect(enabled) {
        if (!enabled) state.source?.let { release(it, hint = false) }
    }

    val container = if (enabled) containerColor else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    val contentTint = if (enabled) contentColor else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)

    Surface(
        modifier = modifier
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (!enabled) disabled()
            }
            .onFocusChanged { focus ->
                if (!focus.isFocused && state.keyHeld) {
                    state.keyHeld = false
                    release(HoldSource.KEY)
                }
            }
            .onPreviewKeyEvent { event ->
                if (event.key !in CONFIRM_KEYS) return@onPreviewKeyEvent false
                when (event.type) {
                    KeyEventType.KeyDown -> {
                        // Key auto-repeat arrives as further KeyDowns: only the first one counts.
                        if (!state.keyHeld) {
                            state.keyHeld = true
                            press(HoldSource.KEY)
                        }
                        true
                    }
                    KeyEventType.KeyUp -> {
                        state.keyHeld = false
                        release(HoldSource.KEY)
                        true
                    }
                    else -> false
                }
            }
            .focusable(enabled)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    // A right or middle click is not a press; touch and pen have no buttons.
                    if (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                    press(HoldSource.POINTER)
                    waitForUpOrCancellation()
                    release(HoldSource.POINTER)
                }
            },
        shape = ButtonDefaults.shape,
        color = container,
        contentColor = contentTint,
        shadowElevation = if (pressed) 4.dp else 2.dp,
    ) {
        Box(
            modifier = Modifier.drawBehind {
                val p = progress.value
                if (p > 0f) {
                    drawRect(Color.Black.copy(alpha = 0.25f), size = Size(size.width * p, size.height))
                }
            },
        ) {
            CompositionLocalProvider(LocalContentColor provides contentTint) {
                ProvideTextStyle(MaterialTheme.typography.labelLarge) {
                    Row(
                        Modifier
                            .defaultMinSize(minWidth = ButtonDefaults.MinWidth, minHeight = ButtonDefaults.MinHeight)
                            .padding(ButtonDefaults.ContentPadding),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                        content = content,
                    )
                }
            }
        }
    }
}

private enum class HoldSource { POINTER, KEY }

private class HoldState {
    var job: Job? = null
    var source: HoldSource? = null
    var completed = false
    var keyHeld = false
}

private val CONFIRM_KEYS = setOf(Key.Enter, Key.NumPadEnter, Key.Spacebar)
