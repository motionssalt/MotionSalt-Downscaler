@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.motionsalt.downscaler.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Seed #1FA39A. Roles are the table in docs/UI_DESIGN.md section 2.1. */
val MsLight: ColorScheme = lightColorScheme(
    primary = Color(0xFF1D6A64), onPrimary = Color(0xFFE1FFFB), primaryContainer = Color(0xFFA8F0E8), onPrimaryContainer = Color(0xFF035C56),
    secondary = Color(0xFF4A6461), onSecondary = Color(0xFFE2FFFA), secondaryContainer = Color(0xFFCCE8E4), onSecondaryContainer = Color(0xFF3D5654),
    tertiary = Color(0xFF36657A), onTertiary = Color(0xFFF3FAFF), tertiaryContainer = Color(0xFFB7E6FF), onTertiaryContainer = Color(0xFF25556A),
    error = Color(0xFFA83836), onError = Color(0xFFFFF7F6), errorContainer = Color(0xFFFA746F), onErrorContainer = Color(0xFF6E0A12),
    background = Color(0xFFF6FAF8), onBackground = Color(0xFF2A3433), surface = Color(0xFFF6FAF8), onSurface = Color(0xFF2A3433),
    surfaceVariant = Color(0xFFD9E5E2), onSurfaceVariant = Color(0xFF566160), outline = Color(0xFF727D7B), outlineVariant = Color(0xFFA9B4B2),
    surfaceContainerLowest = Color(0xFFFFFFFF), surfaceContainerLow = Color(0xFFEEF5F3), surfaceContainer = Color(0xFFE7F0ED),
    surfaceContainerHigh = Color(0xFFE1EAE8), surfaceContainerHighest = Color(0xFFD9E5E2), surfaceBright = Color(0xFFF6FAF8), surfaceDim = Color(0xFFD1DBD8),
    inverseSurface = Color(0xFF0A0F0E), inverseOnSurface = Color(0xFF999E9C), inversePrimary = Color(0xFFB3FBF3), surfaceTint = Color(0xFF1D6A64),
)

val MsDark: ColorScheme = darkColorScheme(
    primary = Color(0xFF9CD1CA), onPrimary = Color(0xFF0E4844), primaryContainer = Color(0xFF265B56), onPrimaryContainer = Color(0xFFB8EEE7),
    secondary = Color(0xFFB0CCC8), onSecondary = Color(0xFF2C4542), secondaryContainer = Color(0xFF27403D), onSecondaryContainer = Color(0xFFA9C5C1),
    tertiary = Color(0xFFDAF1FF), onTertiary = Color(0xFF2E5E73), tertiaryContainer = Color(0xFFB7E6FF), onTertiaryContainer = Color(0xFF25556A),
    error = Color(0xFFFA746F), onError = Color(0xFF490006), errorContainer = Color(0xFF871F21), onErrorContainer = Color(0xFFFF9993),
    background = Color(0xFF0A0F0E), onBackground = Color(0xFFDCE8E5), surface = Color(0xFF0A0F0E), onSurface = Color(0xFFDCE8E5),
    surfaceVariant = Color(0xFF1D2826), onSurfaceVariant = Color(0xFFA2ADAB), outline = Color(0xFF6D7876), outlineVariant = Color(0xFF3F4A48),
    surfaceContainerLowest = Color(0xFF000000), surfaceContainerLow = Color(0xFF0E1514), surfaceContainer = Color(0xFF131B1A),
    surfaceContainerHigh = Color(0xFF192120), surfaceContainerHighest = Color(0xFF1D2826), surfaceBright = Color(0xFF242E2D), surfaceDim = Color(0xFF0A0F0E),
    inverseSurface = Color(0xFFF6FAF8), inverseOnSurface = Color(0xFF515655), inversePrimary = Color(0xFF346763), surfaceTint = Color(0xFF9CD1CA),
)

/** Semantic extras outside the Material roles. Status is never colour-only; pills pair these with an icon and a word. */
@Immutable
data class MsColors(
    val success: Color, val onSuccess: Color, val successContainer: Color, val onSuccessContainer: Color,
    val warning: Color, val onWarning: Color, val warningContainer: Color, val onWarningContainer: Color,
)

val MsLightExtras = MsColors(Color(0xFF1B7F4B), Color(0xFFFFFFFF), Color(0xFFBDEFD3), Color(0xFF0B3D22), Color(0xFF8A5A00), Color(0xFFFFFFFF), Color(0xFFFFDDA3), Color(0xFF3B2600))
val MsDarkExtras = MsColors(Color(0xFF7FD6A2), Color(0xFF00391C), Color(0xFF0F5132), Color(0xFFBDEFD3), Color(0xFFF2C46B), Color(0xFF3B2600), Color(0xFF4A3000), Color(0xFFFFDDA3))

val LocalMsColors = staticCompositionLocalOf { MsDarkExtras }

object Ms {
    val colors: MsColors @Composable @ReadOnlyComposable get() = LocalMsColors.current
}

private fun style(size: Int, line: Int, weight: Int, mono: Boolean = false) = TextStyle(
    fontFamily = if (mono) FontFamily.Monospace else FontFamily.SansSerif, fontSize = size.sp, lineHeight = line.sp,
    fontWeight = FontWeight(weight), fontFeatureSettings = "tnum",
)

val MsTypography = Typography(
    displaySmall = style(36, 44, 600), headlineMedium = style(28, 36, 600), headlineSmall = style(24, 32, 600),
    titleLarge = style(22, 28, 600), titleMedium = style(16, 24, 600), titleSmall = style(14, 20, 600),
    bodyLarge = style(16, 24, 400), bodyMedium = style(14, 20, 400), bodySmall = style(12, 16, 400),
    labelLarge = style(14, 20, 600), labelMedium = style(12, 16, 600), labelSmall = style(11, 16, 600),
)

/** Monospace style for logs and the connection code. */
val MsMono = style(12, 16, 400, mono = true)
val MsMonoSmall = style(11, 16, 400, mono = true)

val MsShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp), small = RoundedCornerShape(12.dp), medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp), extraLarge = RoundedCornerShape(32.dp),
)

enum class ThemeChoice(val label: String) { Dark("Dark"), Light("Light"), System("System") }
enum class NavStyle(val label: String) { Docked("Docked"), Floating("Floating") }

@Composable
fun MsTheme(choice: ThemeChoice = ThemeChoice.Dark, dynamic: Boolean = false, content: @Composable () -> Unit) {
    val dark = when (choice) { ThemeChoice.Dark -> true; ThemeChoice.Light -> false; ThemeChoice.System -> isSystemInDarkTheme() }
    val context = LocalContext.current
    val scheme = if (dynamic && Build.VERSION.SDK_INT >= 31) {
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else if (dark) MsDark else MsLight
    CompositionLocalProvider(LocalMsColors provides if (dark) MsDarkExtras else MsLightExtras) {
        MaterialExpressiveTheme(colorScheme = scheme, motionScheme = MotionScheme.expressive(), shapes = MsShapes, typography = MsTypography, content = content)
    }
}
