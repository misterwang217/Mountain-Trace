package com.example.shanji.dev

import com.example.shanji.dev.domain.track.FieldTrialMode

/** Test-package selection affects calculated display copies only, never recorder persistence. */
object FieldTrialConfiguration {
    val mode: FieldTrialMode = FieldTrialMode.valueOf(BuildConfig.FIELD_TRIAL_MODE)
    val active: Boolean get() = mode != FieldTrialMode.NONE
    val title: String get() = when (mode) {
        FieldTrialMode.THREE_POINT_START -> "测试 A · 三点启动确认"
        FieldTrialMode.BEST_ACCURACY_15S -> "测试 B · 15秒启动观察"
        FieldTrialMode.ACCURACY_10M -> "测试 C · 10米精度筛选"
        FieldTrialMode.NONE -> ""
    }
    const val EXPLANATION = "GPS记录显示本版候选路线；原轨迹和距离保留，导入轨迹原样显示。候选路线更顺不代表实际位置更准。"
}