package com.example.shanji.dev.ui

import android.Manifest
import android.provider.Settings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DeviceAccessTest {
    private val allowed = DeviceAccessSnapshot(true, true, true, true, true, true, 28)

    @Test fun locationPrecisionDoesNotHideSystemSwitchOrInventGpsFix() {
        assertEquals("精确位置", deviceLocationLabel(allowed.copy(locationEnabled = false)))
        assertEquals("大致位置", deviceLocationLabel(allowed.copy(preciseLocation = false)))
        assertEquals("未授权", deviceLocationLabel(allowed.copy(preciseLocation = false, approximateLocation = false)))
    }

    @Test fun oldAndroidStillReportsBlockedNotifications() {
        assertEquals("已关闭", deviceNotificationLabel(allowed.copy(notificationsEnabled = false)))
        assertEquals("记录通知已关闭", deviceNotificationLabel(allowed.copy(recordingChannelEnabled = false)))
        assertEquals("已开启", deviceNotificationLabel(allowed.copy(notificationPermissionGranted = false)))
    }

    @Test fun modernAndroidReportsPermissionSeparatelyFromChannels() {
        assertEquals("未授权", deviceNotificationLabel(allowed.copy(sdkInt = 33, notificationPermissionGranted = false)))
        assertEquals("已开启", deviceNotificationLabel(allowed.copy(sdkInt = 33)))
    }

    @Test fun settingsIntentsOnlyTargetTheRequestedSystemPage() {
        val app = deviceSettingsIntent("com.example.shanji.dev", DeviceSettingsTarget.APPLICATION)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app.action)
        assertEquals("package:com.example.shanji.dev", app.data.toString())
        assertEquals(Settings.ACTION_LOCATION_SOURCE_SETTINGS,
            deviceSettingsIntent("com.example.shanji.dev", DeviceSettingsTarget.LOCATION).action)
        val notifications = deviceSettingsIntent("com.example.shanji.dev", DeviceSettingsTarget.NOTIFICATIONS)
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, notifications.action)
        assertEquals("com.example.shanji.dev", notifications.getStringExtra(Settings.EXTRA_APP_PACKAGE))
    }

    @Test fun repeatedReadReflectsPermissionChangesWithoutRequestingLocation() {
        val application = RuntimeEnvironment.getApplication()
        val shadow = shadowOf(application)
        shadow.denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        assertFalse(readDeviceAccess(application).preciseLocation)
        assertFalse(readDeviceAccess(application).approximateLocation)
        shadow.grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        assertTrue(readDeviceAccess(application).approximateLocation)
        assertFalse(readDeviceAccess(application).preciseLocation)
        shadow.grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertTrue(readDeviceAccess(application).preciseLocation)
        shadow.denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        assertFalse(readDeviceAccess(application).approximateLocation)
    }
}
