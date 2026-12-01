package com.example.shanji.dev.ui

import android.content.res.Configuration
import android.view.ViewGroup
import androidx.lifecycle.ViewModelProvider
import com.example.shanji.dev.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class MainActivityTest {
    @Test fun composeHostStartsAndImportStateSurvivesConfigurationChange() {
        val application = RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions(
            "${application.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
        )
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup().visible()
        try {
            val activity = controller.get()
            val model = ViewModelProvider(activity)[ImportViewModel::class.java]
            model.select("selected-activity")
            assertTrue(activity.findViewById<ViewGroup>(android.R.id.content).childCount > 0)
            controller.configurationChange(Configuration(activity.resources.configuration).apply {
                orientation = if (orientation == Configuration.ORIENTATION_LANDSCAPE)
                    Configuration.ORIENTATION_PORTRAIT else Configuration.ORIENTATION_LANDSCAPE
            })
            assertNotSame(activity, controller.get())
            val retained = ViewModelProvider(controller.get())[ImportViewModel::class.java]
            assertSame(model, retained)
            assertEquals("selected-activity", retained.state.selectedId)
        } finally { controller.pause().stop().destroy() }
    }
}
