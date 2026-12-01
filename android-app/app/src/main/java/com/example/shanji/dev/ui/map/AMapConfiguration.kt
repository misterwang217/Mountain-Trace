package com.example.shanji.dev.ui.map

import android.content.Context
import android.content.pm.PackageManager
import com.amap.api.maps.MapsInitializer
import com.example.shanji.dev.data.MapConsentRepository

/** Keeps all AMap setup behind an explicit, persisted user consent and a configured app key. */
object AMapConfiguration {
    @Volatile
    private var privacyAgreementEnabled = false

    fun hasKey(context: Context): Boolean = runCatching {
        val appInfo = context.packageManager.getApplicationInfo(
            context.packageName,
            PackageManager.GET_META_DATA,
        )
        !appInfo.metaData?.getString(API_KEY_METADATA).isNullOrBlank()
    }.getOrDefault(false)

    /** Call only after the user has seen the notice and affirmatively accepted it. */
    fun initializeAfterConsent(context: Context) {
        val appContext = context.applicationContext
        if (!hasKey(appContext) || !MapConsentRepository(appContext).isAccepted()) return
        MapsInitializer.updatePrivacyShow(appContext, true, true)
        MapsInitializer.updatePrivacyAgree(appContext, true)
        privacyAgreementEnabled = true
    }

    /** Persist withdrawal before notifying the SDK so future surfaces cannot be created. */
    fun withdrawConsent(context: Context) {
        val appContext = context.applicationContext
        MapConsentRepository(appContext).setAccepted(false)
        if (privacyAgreementEnabled) {
            MapsInitializer.updatePrivacyAgree(appContext, false)
            privacyAgreementEnabled = false
        }
    }

    internal fun canCreateMap(context: Context): Boolean =
        hasKey(context) && MapConsentRepository(context.applicationContext).isAccepted() && privacyAgreementEnabled

    private const val API_KEY_METADATA = "com.amap.api.v2.apikey"
}
