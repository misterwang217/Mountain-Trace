package com.example.shanji.dev.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner

internal data class DeviceAccessSnapshot(
    val preciseLocation: Boolean,
    val approximateLocation: Boolean,
    val locationEnabled: Boolean,
    val notificationsEnabled: Boolean,
    val recordingChannelEnabled: Boolean,
    val notificationPermissionGranted: Boolean,
    val sdkInt: Int,
)

internal fun readDeviceAccess(context: Context): DeviceAccessSnapshot {
    fun granted(permission: String) = ContextCompat.checkSelfPermission(context, permission) ==
        PackageManager.PERMISSION_GRANTED
    val locations = context.getSystemService(LocationManager::class.java)
    val notifications = context.getSystemService(NotificationManager::class.java)
    return DeviceAccessSnapshot(
        preciseLocation = granted(Manifest.permission.ACCESS_FINE_LOCATION),
        approximateLocation = granted(Manifest.permission.ACCESS_COARSE_LOCATION),
        locationEnabled = locations != null && LocationManagerCompat.isLocationEnabled(locations),
        notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled(),
        recordingChannelEnabled = notifications?.getNotificationChannel("recording-location")
            ?.importance != NotificationManager.IMPORTANCE_NONE,
        notificationPermissionGranted = Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS),
        sdkInt = Build.VERSION.SDK_INT,
    )
}

internal fun deviceLocationLabel(state: DeviceAccessSnapshot): String = when {
    state.preciseLocation -> "精确位置"
    state.approximateLocation -> "大致位置"
    else -> "未授权"
}

internal fun deviceNotificationLabel(state: DeviceAccessSnapshot): String = when {
    state.sdkInt >= 33 && !state.notificationPermissionGranted -> "未授权"
    !state.notificationsEnabled -> "已关闭"
    !state.recordingChannelEnabled -> "记录通知已关闭"
    else -> "已开启"
}

internal enum class DeviceSettingsTarget { APPLICATION, LOCATION, NOTIFICATIONS }

internal fun deviceSettingsIntent(packageName: String, target: DeviceSettingsTarget): Intent = when (target) {
    DeviceSettingsTarget.APPLICATION -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", packageName, null))
    DeviceSettingsTarget.LOCATION -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
    DeviceSettingsTarget.NOTIFICATIONS -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
}.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

@Composable
internal fun DeviceAccessCard(onOpenRecording: () -> Unit) {
    val context = LocalContext.current
    var snapshot by remember(context) { mutableStateOf(runCatching { readDeviceAccess(context) }.getOrNull()) }
    var settingsFailed by remember { mutableStateOf(false) }
    val refresh = { snapshot = runCatching { readDeviceAccess(context) }.getOrNull() }
    val lifecycleOwner = context.deviceAccessLifecycleOwner()
    DisposableEffect(context, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose { lifecycleOwner?.lifecycle?.removeObserver(observer) }
    }
    fun openSettings(target: DeviceSettingsTarget) {
        settingsFailed = runCatching {
            context.startActivity(deviceSettingsIntent(context.packageName, target))
        }.isFailure
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val current = snapshot
        DeviceAccessRow("位置权限", current?.let(::deviceLocationLabel) ?: "—") {
            openSettings(DeviceSettingsTarget.APPLICATION)
        }
        DeviceAccessRow("系统定位", current?.let { if (it.locationEnabled) "已开启" else "已关闭" } ?: "—") {
            openSettings(DeviceSettingsTarget.LOCATION)
        }
        DeviceAccessRow("通知", current?.let(::deviceNotificationLabel) ?: "—") {
            openSettings(DeviceSettingsTarget.NOTIFICATIONS)
        }
        if (current == null) {
            Text("暂时无法读取权限状态", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = refresh) { Text("重试") }
        }
        if (settingsFailed) Text("无法打开系统设置", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = onOpenRecording) { Text("前往记录页") }
    }
}

@Composable
private fun DeviceAccessRow(label: String, status: String, onSettings: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = onSettings, modifier = Modifier.semantics { contentDescription = "${label}设置" }) {
            Text("设置")
        }
    }
}

private tailrec fun Context.deviceAccessLifecycleOwner(): LifecycleOwner? = when (this) {
    is LifecycleOwner -> this
    is ContextWrapper -> baseContext.deviceAccessLifecycleOwner()
    else -> null
}
