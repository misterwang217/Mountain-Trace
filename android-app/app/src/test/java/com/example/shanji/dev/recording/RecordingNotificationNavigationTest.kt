package com.example.shanji.dev.recording

import android.content.Intent
import com.example.shanji.dev.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class RecordingNotificationNavigationTest {
    @Test
    fun openIntentOnlyNavigatesToExplicitActivity() {
        val context = RuntimeEnvironment.getApplication()
        val intent = recordingNotificationOpenIntent(context)

        assertEquals(MainActivity::class.java.name, intent.component?.className)
        assertEquals(context.packageName, intent.component?.packageName)
        assertEquals(ACTION_OPEN_RECORDING, intent.action)
        assertEquals(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP, intent.flags)
        assertNull(intent.extras)
        assertFalse(intent.action == RecordingServiceController.actionFinish())
        assertFalse(intent.action == RecordingServiceController.actionFinishRecovered())
    }

    @Test
    fun onlyExactNavigationActionOpensRecordPage() {
        assertTrue(shouldOpenRecordingFromNotification(Intent(ACTION_OPEN_RECORDING)))
        assertFalse(shouldOpenRecordingFromNotification(null))
        assertFalse(shouldOpenRecordingFromNotification(Intent()))
        assertFalse(shouldOpenRecordingFromNotification(Intent(Intent.ACTION_MAIN)))
        assertFalse(shouldOpenRecordingFromNotification(Intent(RecordingServiceController.actionFinish())))
    }

    @Test
    fun activeAndRecoveryStatesHaveDistinctDescriptions() {
        val expected = mapOf(
            RecordingStatus.WAITING_FOR_FIRST_FIX to "等待有效定位",
            RecordingStatus.PAUSED to "已暂停",
            RecordingStatus.STARTING to "启动中",
            RecordingStatus.STOPPING to "正在保存",
            RecordingStatus.RECORDING to "记录中",
            RecordingStatus.RECOVERY_REQUIRED to "需要恢复检查",
        )
        expected.forEach { (status, description) ->
            assertEquals("$description · 已安全保存 7 点", recordingNotificationText(
                RecordingServiceState("session", status, durableSequence = 999, durablePointCount = 7),
            ))
        }
    }

    @Test
    fun pointCountUsesDurablePointsAndClampsNegativeValues() {
        assertEquals("记录中 · 已安全保存 0 点", recordingNotificationText(
            RecordingServiceState("session", RecordingStatus.RECORDING, durableSequence = 99, durablePointCount = -1),
        ))
        assertEquals("记录中 · 已安全保存 0 点", recordingNotificationText(
            RecordingServiceState("session", RecordingStatus.RECORDING),
        ))
    }

    @Test
    fun missingAndOtherStatesOfferReadOnlyStatusEntry() {
        assertEquals("查看记录状态 · 已安全保存 0 点", recordingNotificationText(null))
        listOf(RecordingStatus.IDLE, RecordingStatus.COMPLETED, RecordingStatus.FAILED).forEach { status ->
            assertEquals("查看记录状态 · 已安全保存 3 点", recordingNotificationText(
                RecordingServiceState("session", status, durablePointCount = 3),
            ))
        }
    }
}
