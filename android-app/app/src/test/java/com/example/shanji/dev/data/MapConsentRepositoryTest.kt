package com.example.shanji.dev.data

import android.content.Context
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class MapConsentRepositoryTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val preferences get() = context.getSharedPreferences("map_consent", Context.MODE_PRIVATE)

    @Before fun clearConsent() {
        preferences.edit().clear().commit()
    }

    @After fun clearConsentAfterTest() {
        preferences.edit().clear().commit()
    }

    @Test fun defaultsToNotAccepted() {
        assertFalse(MapConsentRepository(context).isAccepted())
    }

    @Test fun savesAcceptanceForANewRepositoryInstance() {
        MapConsentRepository(context).setAccepted(true)

        assertTrue(MapConsentRepository(context).isAccepted())

        MapConsentRepository(context).setAccepted(false)
        assertFalse(MapConsentRepository(context).isAccepted())
    }

    @Test fun rejectsAcceptanceFromAnotherNoticeVersion() {
        preferences.edit()
            .putBoolean("accepted", true)
            .putInt("privacy_notice_version", 2)
            .commit()

        assertFalse(MapConsentRepository(context).isAccepted())
    }
}
