package com.example.shanji.dev.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.example.shanji.dev.data.AppTheme

private val ShanjiColors = lightColorScheme(
    primary = Color(0xFF194C38),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE5EEE6),
    onPrimaryContainer = Color(0xFF214735),
    secondary = Color(0xFF527266),
    onSecondary = Color(0xFFFFFFFF),
    tertiary = Color(0xFFD85B16),
    onTertiary = Color(0xFFFFFFFF),
    background = Color(0xFFFAFAF8),
    onBackground = Color(0xFF161A17),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF161A17),
    surfaceTint = Color(0xFF194C38),
    surfaceDim = Color(0xFFE8EEE8),
    surfaceBright = Color(0xFFFFFFFF),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFAFBF8),
    surfaceContainer = Color(0xFFF4F7F2),
    surfaceContainerHigh = Color(0xFFF0F3EF),
    surfaceContainerHighest = Color(0xFFE7ECE6),
    onSurfaceVariant = Color(0xFF66716C),
    surfaceVariant = Color(0xFFF0F3EF),
    outline = Color(0xFF7C8A82),
    outlineVariant = Color(0xFFE0E6E1),
    secondaryContainer = Color(0xFFE3EAE2),
    onSecondaryContainer = Color(0xFF294338),
    tertiaryContainer = Color(0xFFF3E7D2),
    onTertiaryContainer = Color(0xFF5A4021),
)

private val ShanjiDarkColors = darkColorScheme(
    primary = Color(0xFFA7D0B8),
    onPrimary = Color(0xFF17382C),
    primaryContainer = Color(0xFF2D4537),
    onPrimaryContainer = Color(0xFFD1E8D7),
    secondary = Color(0xFFB5C9BA),
    onSecondary = Color(0xFF283A30),
    tertiary = Color(0xFFE1BD8F),
    onTertiary = Color(0xFF3F2D16),
    background = Color(0xFF151B17),
    onBackground = Color(0xFFE1E8E1),
    surface = Color(0xFF202923),
    onSurface = Color(0xFFE1E8E1),
    surfaceTint = Color(0xFFA7D0B8),
    surfaceDim = Color(0xFF151B17),
    surfaceBright = Color(0xFF2A352E),
    surfaceContainerLowest = Color(0xFF151B17),
    surfaceContainerLow = Color(0xFF1C251F),
    surfaceContainer = Color(0xFF202923),
    surfaceContainerHigh = Color(0xFF2A352E),
    surfaceContainerHighest = Color(0xFF344139),
    onSurfaceVariant = Color(0xFFBEC9BF),
    surfaceVariant = Color(0xFF2A352E),
    outlineVariant = Color(0xFF435148),
    secondaryContainer = Color(0xFF34473A),
    onSecondaryContainer = Color(0xFFD5E6D7),
    tertiaryContainer = Color(0xFF51402B),
    onTertiaryContainer = Color(0xFFF4DEBD),
)

private val ShanjiTypography = Typography(
    headlineLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Bold, fontSize = 30.sp, lineHeight = 38.sp),
    headlineMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Bold, fontSize = 26.sp, lineHeight = 34.sp),
    titleLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 30.sp),
    titleMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 26.sp),
    bodyLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 16.sp, lineHeight = 24.sp),
    bodyMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 15.sp, lineHeight = 23.sp),
    bodySmall = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 13.sp, lineHeight = 20.sp),
)

private val ShanjiShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp), small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp), large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(22.dp),
)

@Composable
fun ShanjiTheme(theme: AppTheme = AppTheme.SYSTEM, content: @Composable () -> Unit) {
    val useDarkTheme = when (theme) {
        AppTheme.SYSTEM -> isSystemInDarkTheme()
        AppTheme.LIGHT -> false
        AppTheme.DARK -> true
    }
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            view.context.findActivity()?.let { activity ->
                WindowCompat.getInsetsController(activity.window, view).apply {
                    isAppearanceLightStatusBars = !useDarkTheme
                    isAppearanceLightNavigationBars = !useDarkTheme
                }
            }
        }
    }
    MaterialTheme(
        colorScheme = if (useDarkTheme) ShanjiDarkColors else ShanjiColors,
        typography = ShanjiTypography,
        shapes = ShanjiShapes,
        content = content,
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
