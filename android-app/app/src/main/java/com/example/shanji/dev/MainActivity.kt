package com.example.shanji.dev

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.app.NotificationManager
import android.os.Bundle
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import com.example.shanji.dev.recording.shouldOpenRecordingFromNotification
import com.example.shanji.dev.navigation.ACTION_OPEN_NAVIGATION
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.ViewModelProvider
import com.example.shanji.dev.ui.LocationAccess
import com.example.shanji.dev.ui.ImportViewModel
import com.example.shanji.dev.ui.NotificationAccess
import com.example.shanji.dev.ui.RecordAction
import com.example.shanji.dev.ui.RecordViewModel
import com.example.shanji.dev.ui.AppSettingsViewModel
import com.example.shanji.dev.ui.MapViewModel
import com.example.shanji.dev.ui.PersonalRouteViewModel
import com.example.shanji.dev.ui.CommunityViewModel
import com.example.shanji.dev.ui.ShanjiApp
import com.example.shanji.dev.ui.theme.ShanjiTheme

class MainActivity : ComponentActivity() {
    private lateinit var recording: RecordViewModel
    private lateinit var personalRoutes: PersonalRouteViewModel
    private var openRecordingRequest by mutableIntStateOf(0)
    private var openNavigationRequest by mutableIntStateOf(0)
    private val permissionPrefs by lazy { getSharedPreferences("recording_permission_state", MODE_PRIVATE) }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        refreshPermissionState()
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        refreshPermissionState()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        consumeRecordingNavigation(intent)
        val imports = ViewModelProvider(this)[ImportViewModel::class.java]
        recording = ViewModelProvider(this)[RecordViewModel::class.java]
        personalRoutes = ViewModelProvider(this)[PersonalRouteViewModel::class.java]
        val settings = ViewModelProvider(this)[AppSettingsViewModel::class.java]
        val map = ViewModelProvider(this)[MapViewModel::class.java]
        val community = ViewModelProvider(this)[CommunityViewModel::class.java]
        setContent {
            ShanjiTheme(settings.theme) {
                ShanjiApp(imports, recording, settings, map, ::handleRecordAction, openRecordingRequest, openNavigationRequest,
                    personalRoutes = personalRoutes, community = community)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeRecordingNavigation(intent)
    }

    private fun consumeRecordingNavigation(intent: Intent?) {
        if (intent?.action == ACTION_OPEN_NAVIGATION) {
            openNavigationRequest++
            intent.action = null
        }
        if (shouldOpenRecordingFromNotification(intent)) {
            openRecordingRequest++
            // Consume navigation only; configuration changes must not replay it over a user's chosen tab.
            intent?.action = null
        }
    }

    override fun onStart() {
        super.onStart()
        recording.observeWhileVisible(this)
        refreshPermissionState()
    }

    override fun onStop() {
        recording.stopObserving()
        super.onStop()
    }

    private fun handleRecordAction(action: RecordAction) {
        when (action) {
            RecordAction.REQUEST_LOCATION_PERMISSION -> {
                permissionPrefs.edit().putBoolean(KEY_LOCATION_REQUESTED, true).apply()
                locationPermissionLauncher.launch(arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                ))
            }
            RecordAction.REQUEST_NOTIFICATION_PERMISSION -> {
                if (Build.VERSION.SDK_INT >= 33) {
                    permissionPrefs.edit().putBoolean(KEY_NOTIFICATION_REQUESTED, true).apply()
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    refreshPermissionState()
                }
            }
            RecordAction.OPEN_LOCATION_SETTINGS -> {
                val intent = if (recording.state.locationAccess == LocationAccess.SYSTEM_LOCATION_DISABLED) {
                    Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                } else appSettingsIntent()
                runCatching { startActivity(intent) }
            }
            RecordAction.OPEN_NOTIFICATION_SETTINGS -> {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                runCatching { startActivity(intent) }
            }
            RecordAction.START -> recording.start(this, personalRoutes.state.selected?.id, personalRoutes.state.selected?.revision)
            RecordAction.PAUSE -> recording.pause(this)
            RecordAction.RESUME -> recording.resume(this)
            RecordAction.FINISH -> recording.finish(this)
            RecordAction.CHECK_RECOVERY -> recording.checkRecovery(this)
            RecordAction.RESUME_RECOVERED -> recording.resumeRecovered(this)
            RecordAction.FINISH_RECOVERED -> recording.finishRecovered(this)
            RecordAction.ABANDON_EMPTY_RECOVERED -> recording.abandonEmptyRecovered(this)
            RecordAction.REPAIR_RECOVERED_TAIL -> recording.repairRecovered(this)
        }
    }

    private fun refreshPermissionState() {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val locationManager = getSystemService(LocationManager::class.java)
        val locationEnabled = locationManager != null && LocationManagerCompat.isLocationEnabled(locationManager)
        val locationAccess = when {
            !locationEnabled -> LocationAccess.SYSTEM_LOCATION_DISABLED
            fine -> LocationAccess.PRECISE
            coarse -> LocationAccess.APPROXIMATE
            permissionPrefs.getBoolean(KEY_LOCATION_REQUESTED, false) &&
                !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION) &&
                !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION) ->
                LocationAccess.PERMANENTLY_DENIED
            permissionPrefs.getBoolean(KEY_LOCATION_REQUESTED, false) -> LocationAccess.NOT_GRANTED
            else -> LocationAccess.NOT_GRANTED
        }
        val notificationAccess = when {
            Build.VERSION.SDK_INT < 33 -> NotificationAccess.NOT_REQUIRED
            !permissionPrefs.getBoolean(KEY_NOTIFICATION_REQUESTED, false) &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED -> NotificationAccess.UNKNOWN
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED -> NotificationAccess.DENIED
            !NotificationManagerCompat.from(this).areNotificationsEnabled() -> NotificationAccess.DENIED
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                getSystemService(NotificationManager::class.java)
                    ?.getNotificationChannel("recording-location")?.importance == NotificationManager.IMPORTANCE_NONE ->
                NotificationAccess.DENIED
            else -> NotificationAccess.GRANTED
        }
        recording.refreshAccess(locationAccess, notificationAccess)
        recording.reconcileLocationAccess(this, fineGranted = fine, coarseGranted = coarse)
    }

    private fun appSettingsIntent() = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", packageName, null),
    )

    companion object {
        private const val KEY_LOCATION_REQUESTED = "location_permission_requested"
        private const val KEY_NOTIFICATION_REQUESTED = "notification_permission_requested"
    }
}
