package org.example.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.center
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.compose.foundation.layout.size
import com.arkivanov.decompose.DefaultComponentContext
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import org.example.app.domain.audio.AudioInputDevice
import org.example.app.domain.config.VocalSubtype
import org.example.app.domain.config.VocalTask
import org.example.app.domain.localization.LocalizedStringProvider
import org.example.app.domain.timeline.TaskInstance
import org.example.app.domain.timeline.TimelineEventType
import org.example.app.fakes.FakeAudioPlaybackService
import org.example.app.fakes.FakeClock
import org.example.app.fakes.FakeContinuousSessionRecorder
import org.example.app.fakes.TestCoroutineDispatchers
import org.example.app.navigation.DefaultTaskComponent
import org.example.app.navigation.TaskComponent
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** §13 decision 70: "Retry task" needs a 1 s hold, with a 300 ms guard after Stop. */
@OptIn(ExperimentalTestApi::class)
class HoldToRepeatUiTest {

    private val device = AudioInputDevice(id = "default", name = "Default Mic", eligible = true)
    private val localization = UiLocalization(LocalizedStringProvider(), "en", null)

    private class Rig(val component: TaskComponent, val rejected: () -> Int)

    private fun rig(): Rig {
        val recorder = FakeContinuousSessionRecorder(FakeClock())
        kotlinx.coroutines.runBlocking { recorder.startWriting(Path.of("master.wav")) }
        var rejected = 0
        val component = DefaultTaskComponent(
            componentContext = DefaultComponentContext(LifecycleRegistry()),
            taskInstance = TaskInstance(
                taskIndex = 0,
                repetition = 1,
                task = VocalTask(titleKey = "t", subtype = VocalSubtype.PHONATION, instructionKeys = listOf("i"), canRepeat = true),
            ),
            recorder = recorder,
            dispatchers = TestCoroutineDispatchers(),
            positionInProtocol = 1,
            totalInstanceCount = 1,
            availableDevices = kotlinx.coroutines.flow.MutableStateFlow(listOf(device)),
            currentDevice = device,
            resolvedAudioExamplePath = null,
            audioPlaybackService = FakeAudioPlaybackService(),
            eventLogger = { type, _, _ -> if (type == TimelineEventType.TAKE_REJECTED) rejected++ },
            nextPartFile = { Path.of("part2.wav") },
            onResumeRecorded = { _, _ -> },
            onTaskFinished = {},
        )
        return Rig(component, { rejected })
    }

    /** Shows the task, presses Start and Stop, and leaves the clock manual right after entering Stopped. */
    private fun ComposeUiTest.stopped(rig: Rig) {
        setContent { TaskContent(rig.component, localization) }
        waitForIdle()
        onNodeWithTag(TestTags.Task.START_BUTTON).performClick()
        waitForIdle()
        mainClock.autoAdvance = false
        onNodeWithTag(TestTags.Task.STOP_BUTTON).performClick()
        mainClock.advanceTimeByFrame()
        onNodeWithTag(TestTags.Task.REPEAT_BUTTON).assertIsDisplayed()
    }

    private fun ComposeUiTest.hintCount() =
        onAllNodesWithTagCount(TestTags.Task.REPEAT_HOLD_HINT)

    private fun ComposeUiTest.onAllNodesWithTagCount(tag: String) =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().size

    private fun ComposeUiTest.press() = onNodeWithTag(TestTags.Task.REPEAT_BUTTON).performTouchInput { down(center) }
    // The button may already be gone (it fired while held), so lift the pointer from the root.
    private fun ComposeUiTest.release() = onRoot().performTouchInput { up() }

    @Test
    fun `a plain click does not repeat, shows the hint for 2 s then hides it`() = runDesktopComposeUiTest {
        val rig = rig()
        stopped(rig)
        mainClock.advanceTimeBy(400)
        onNodeWithTag(TestTags.Task.REPEAT_BUTTON).performClick()
        mainClock.advanceTimeBy(300)
        assertEquals(0, rig.rejected())
        assertEquals(1, hintCount())
        onNodeWithTag(TestTags.Task.REPEAT_HOLD_HINT).assertIsDisplayed()
        mainClock.advanceTimeBy(2500) // 2 s, plus the fade-out
        assertEquals(0, hintCount())
        onNodeWithTag(TestTags.Task.REPEAT_BUTTON).assertIsDisplayed()
    }

    @Test
    fun `holding just under 1000 ms does not repeat`() = runDesktopComposeUiTest {
        val rig = rig()
        stopped(rig)
        mainClock.advanceTimeBy(400)
        press()
        mainClock.advanceTimeBy(HOLD_TO_REPEAT_MILLIS - 16L) // one frame short
        release()
        mainClock.advanceTimeBy(100)
        assertEquals(0, rig.rejected())
        assertEquals(1, hintCount())
    }

    @Test
    fun `holding 1000 ms repeats exactly once, before release`() = runDesktopComposeUiTest {
        val rig = rig()
        stopped(rig)
        mainClock.advanceTimeBy(400)
        press()
        mainClock.advanceTimeBy(HOLD_TO_REPEAT_MILLIS + 32L) // the animation starts on the frame after the press
        assertEquals(1, rig.rejected(), "fired while still held")
        onNodeWithTag(TestTags.Task.STOP_BUTTON).assertIsDisplayed()
        mainClock.advanceTimeBy(1000)
        release()
        mainClock.advanceTimeBy(500)
        assertEquals(1, rig.rejected())
    }

    @Test
    fun `a press that begins 100 ms after Stop is ignored even when held 1500 ms`() = runDesktopComposeUiTest {
        val rig = rig()
        stopped(rig)
        mainClock.advanceTimeBy(100)
        press()
        mainClock.advanceTimeBy(1500)
        release()
        mainClock.advanceTimeBy(300)
        assertEquals(0, rig.rejected())
        assertEquals(0, hintCount(), "an ignored press shows nothing")
        onNodeWithTag(TestTags.Task.REPEAT_BUTTON).assertIsDisplayed()
    }

    @Test
    fun `a press after the guard works`() = runDesktopComposeUiTest {
        val rig = rig()
        stopped(rig)
        mainClock.advanceTimeBy(350)
        press()
        mainClock.advanceTimeBy(1100)
        release()
        assertEquals(1, rig.rejected())
    }

    @Test
    fun `Enter held 1 s repeats`() = runDesktopComposeUiTest {
        val rig = rig()
        stopped(rig)
        mainClock.advanceTimeBy(400)
        onNodeWithTag(TestTags.Task.REPEAT_BUTTON).requestFocus()
        mainClock.advanceTimeByFrame()
        onNodeWithTag(TestTags.Task.REPEAT_BUTTON).performKeyInput { keyDown(Key.Enter) }
        mainClock.advanceTimeBy(1100)
        assertEquals(1, rig.rejected())
    }

    @Test
    fun `a quick Enter only shows the hint`() = runDesktopComposeUiTest {
        val rig = rig()
        stopped(rig)
        mainClock.advanceTimeBy(400)
        onNodeWithTag(TestTags.Task.REPEAT_BUTTON).requestFocus()
        mainClock.advanceTimeByFrame()
        onNodeWithTag(TestTags.Task.REPEAT_BUTTON).performKeyInput { keyDown(Key.Enter); keyUp(Key.Enter) }
        mainClock.advanceTimeBy(300)
        assertEquals(0, rig.rejected())
        assertEquals(1, hintCount())
    }

    @Test
    fun `the hint shows under the button inside a 784x561 window without moving the button`() = runDesktopComposeUiTest(784, 561) {
        val rig = rig()
        stopped(rig)
        mainClock.advanceTimeBy(400)
        val before = onNodeWithTag(TestTags.Task.REPEAT_BUTTON).getUnclippedBoundsInRoot()
        val next = onNodeWithTag(TestTags.Task.NEXT_BUTTON).getUnclippedBoundsInRoot()
        onNodeWithTag(TestTags.Task.REPEAT_BUTTON).performClick()
        mainClock.advanceTimeBy(500)
        val hint = onNodeWithTag(TestTags.Task.REPEAT_HOLD_HINT).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(before, onNodeWithTag(TestTags.Task.REPEAT_BUTTON).getUnclippedBoundsInRoot())
        assertEquals(next, onNodeWithTag(TestTags.Task.NEXT_BUTTON).getUnclippedBoundsInRoot())
        assertTrue(hint.top >= before.bottom, "hint $hint under button $before")
        assertTrue(hint.bottom <= 561.dp, "hint $hint inside window")
    }

    @Test
    fun `the idle hold button has the bounds of the plain M3 button`() = runDesktopComposeUiTest {
        setContent {
            Column {
                Button(
                    onClick = {},
                    modifier = Modifier.testTag("plain"),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF71787D), contentColor = Color.Black),
                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 2.dp, pressedElevation = 4.dp),
                ) { Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Refresh, null, Modifier.size75()); Text("Retry task") } }
                HoldToConfirmButton(
                    onConfirm = {},
                    onTooShort = {},
                    modifier = Modifier.testTag("hold"),
                    containerColor = Color(0xFF71787D),
                    contentColor = Color.Black,
                ) { Icon(Icons.Filled.Refresh, null, Modifier.size75()); Text("Retry task") }
            }
        }
        waitForIdle()
        val plain = onNodeWithTag("plain").getUnclippedBoundsInRoot()
        val hold = onNodeWithTag("hold").getUnclippedBoundsInRoot()
        assertEquals(plain.width, hold.width)
        assertEquals(plain.height, hold.height)
    }

    // KeyInjectionScope refuses a second keyDown of a held key, so auto-repeat needs raw events.
    @OptIn(InternalComposeUiApi::class)
    private fun ComposeUiTest.key(key: Key, type: KeyEventType) =
        onNodeWithTag(TestTags.Task.REPEAT_BUTTON).performKeyPress(KeyEvent(key, type))

    private fun ComposeUiTest.focusRepeat() {
        onNodeWithTag(TestTags.Task.REPEAT_BUTTON).requestFocus()
        mainClock.advanceTimeByFrame()
    }

    @Test
    fun `key auto-repeat does not restart or double the hold`() = runDesktopComposeUiTest {
        val rig = rig()
        stopped(rig)
        mainClock.advanceTimeBy(400)
        focusRepeat()
        key(Key.Enter, KeyEventType.KeyDown)
        mainClock.advanceTimeBy(500)
        key(Key.Enter, KeyEventType.KeyDown) // auto-repeat
        mainClock.advanceTimeBy(300)
        key(Key.Enter, KeyEventType.KeyDown) // auto-repeat
        mainClock.advanceTimeBy(300) // 1100 ms after the first KeyDown: fires on the original hold
        assertEquals(1, rig.rejected())
    }

    @Test
    fun `Space and NumPadEnter hold like Enter`() {
        for (k in listOf(Key.Spacebar, Key.NumPadEnter)) runDesktopComposeUiTest {
            val rig = rig()
            stopped(rig)
            mainClock.advanceTimeBy(400)
            focusRepeat()
            key(k, KeyEventType.KeyDown)
            mainClock.advanceTimeBy(HOLD_TO_REPEAT_MILLIS + 32L)
            assertEquals(1, rig.rejected(), "$k")
        }
    }

    @Test
    fun `losing focus during a key hold aborts it`() = runDesktopComposeUiTest {
        val rig = rig()
        stopped(rig)
        mainClock.advanceTimeBy(400)
        focusRepeat()
        key(Key.Enter, KeyEventType.KeyDown)
        mainClock.advanceTimeBy(300)
        onNodeWithTag(TestTags.Task.NEXT_BUTTON).requestFocus() // Tab or a click elsewhere: the KeyUp goes there
        mainClock.advanceTimeBy(1500)
        assertEquals(0, rig.rejected(), "nothing is held any more")
        assertEquals(1, hintCount())
        // The lost KeyUp must not leave the key stuck: a fresh hold works.
        focusRepeat()
        key(Key.Enter, KeyEventType.KeyDown)
        mainClock.advanceTimeBy(HOLD_TO_REPEAT_MILLIS + 32L)
        assertEquals(1, rig.rejected())
    }

    @Test
    fun `a retry confirmed by a key hands focus to STOP`() = runDesktopComposeUiTest {
        val rig = rig()
        stopped(rig)
        mainClock.advanceTimeBy(400)
        focusRepeat()
        key(Key.Enter, KeyEventType.KeyDown)
        mainClock.advanceTimeBy(HOLD_TO_REPEAT_MILLIS + 32L)
        assertEquals(1, rig.rejected())
        mainClock.advanceTimeBy(100)
        onNodeWithTag(TestTags.Task.STOP_BUTTON).assertIsFocused()
    }

    @Test
    fun `a key release does not end a pointer hold`() = runDesktopComposeUiTest {
        val rig = rig()
        stopped(rig)
        mainClock.advanceTimeBy(400)
        focusRepeat()
        press()
        mainClock.advanceTimeBy(300)
        key(Key.Enter, KeyEventType.KeyDown) // ignored: a hold is already running
        key(Key.Enter, KeyEventType.KeyUp) // not the owner: does not end the pointer hold
        mainClock.advanceTimeBy(HOLD_TO_REPEAT_MILLIS.toLong())
        assertEquals(1, rig.rejected())
        assertEquals(0, hintCount())
        release()
    }

    @Test
    fun `a long right-click does nothing`() = runDesktopComposeUiTest {
        val rig = rig()
        stopped(rig)
        mainClock.advanceTimeBy(400)
        onNodeWithTag(TestTags.Task.REPEAT_BUTTON).performMouseInput { moveTo(center); press(MouseButton.Secondary) }
        mainClock.advanceTimeBy(1500)
        onRoot().performMouseInput { release(MouseButton.Secondary) }
        mainClock.advanceTimeBy(300)
        assertEquals(0, rig.rejected())
        assertEquals(0, hintCount())
    }

    @Test
    fun `a long left-click repeats`() = runDesktopComposeUiTest {
        val rig = rig()
        stopped(rig)
        mainClock.advanceTimeBy(400)
        onNodeWithTag(TestTags.Task.REPEAT_BUTTON).performMouseInput { moveTo(center); press(MouseButton.Primary) }
        mainClock.advanceTimeBy(HOLD_TO_REPEAT_MILLIS + 32L)
        assertEquals(1, rig.rejected())
        onRoot().performMouseInput { release(MouseButton.Primary) }
    }

    private fun Modifier.size75() = size(75.dp)
}
