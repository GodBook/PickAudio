package com.pickaudio

import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pickaudio.data.model.ShuffleWeight
import com.pickaudio.data.model.Track
import com.pickaudio.ui.components.MusicTrackRow
import com.pickaudio.ui.theme.PickAudioTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ShuffleWeightDialogUiTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun rowMenuValidatesPersistsCancelsAndResetsOnlyOnSave() {
        val app = compose.activity.application as PickAudioApplication
        val prefs = app.userPreferences
        val track = Track("weight_ui_${UUID.randomUUID()}", "权重验证", "测试", "", 2_000L)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            compose.activity.setContent { PickAudioTheme { MusicTrackRow(track, onClick = {}) } }
        }

        fun open() {
            compose.onNodeWithContentDescription("${track.title}的更多操作").performClick()
            compose.onNodeWithText("随机播放权重").performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 1
            }
        }
        fun waitClosed() = compose.waitUntil(5_000) {
            compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()
        }
        fun persisted(): Int = runBlocking { prefs.observeShuffleWeight(track).first() }

        try {
            open()
            compose.onNode(hasSetTextAction()).assertTextContains("10")
            for (invalid in listOf("0", "101", "9.5", "")) {
                compose.onNode(hasSetTextAction()).performTextReplacement(invalid)
                compose.onNodeWithText("保存").assertIsNotEnabled()
            }
            for (edge in listOf("1", "100")) {
                compose.onNode(hasSetTextAction()).performTextReplacement(edge)
                compose.onNodeWithText("保存").assertIsEnabled()
            }
            compose.onNode(hasSetTextAction()).performTextReplacement("75")
            compose.onNodeWithText("取消").performClick()
            waitClosed()
            assertEquals(10, persisted())
            open()
            compose.onNode(hasSetTextAction()).performTextReplacement("75")
            compose.onNodeWithText("保存").performClick()
            waitClosed()
            assertEquals(75, persisted())
            open()
            compose.onNode(hasSetTextAction()).assertTextContains("75")
            compose.onNodeWithText("恢复默认（10）").performClick()
            compose.onNodeWithText("取消").performClick()
            waitClosed()
            assertEquals(75, persisted())
            open()
            compose.onNodeWithText("恢复默认（10）").performClick()
            compose.onNodeWithText("保存").performClick()
            waitClosed()
            assertEquals(10, persisted())
        } finally {
            // Only the synthetic, unique test song is touched.
            runBlocking { prefs.setShuffleWeight(track, ShuffleWeight.DEFAULT) }
        }
    }
}
