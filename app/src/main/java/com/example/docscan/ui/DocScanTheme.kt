package com.example.docscan.ui

import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.example.R

val DisplayFontFamily = FontFamily(
    Font(R.font.be_vietnam_pro, FontWeight.Normal),
    Font(R.font.be_vietnam_pro, FontWeight.SemiBold),
    Font(R.font.be_vietnam_pro, FontWeight.Bold)
)

val BodyFontFamily = FontFamily(
    Font(R.font.plus_jakarta_sans, FontWeight.Normal),
    Font(R.font.plus_jakarta_sans, FontWeight.Medium),
    Font(R.font.plus_jakarta_sans, FontWeight.SemiBold),
    Font(R.font.plus_jakarta_sans, FontWeight.Bold)
)

object StudioPalette {
    val PaperBg = Color(0xFFF7F6F2)
    val CardWhite = Color(0xFFFFFFFF)
    val CardMuted = Color(0xFFEEECE5)
    val Hairline = Color(0xFFE4E0D6)

    val InkPrimary = Color(0xFF141824)
    val InkSecondary = Color(0xFF5D6475)

    val Cobalt = Color(0xFF2553E8)
    val CobaltDeep = Color(0xFF173699)
    val CobaltSoft = Color(0xFFE7EEFF)

    val Terracotta = Color(0xFFDC5B2E)
    val TerracottaSoft = Color(0xFFFFEDE6)

    val TealAccent = Color(0xFF0E9F8B)
    val TealSoft = Color(0xFFE0F7F3)

    val Danger = Color(0xFFD63838)
}

private val StudioLightColors = lightColorScheme(
    primary = StudioPalette.Cobalt,
    onPrimary = Color.White,
    primaryContainer = StudioPalette.CobaltSoft,
    onPrimaryContainer = StudioPalette.CobaltDeep,
    secondary = StudioPalette.Terracotta,
    onSecondary = Color.White,
    secondaryContainer = StudioPalette.TerracottaSoft,
    onSecondaryContainer = Color(0xFF7A280D),
    tertiary = StudioPalette.TealAccent,
    background = StudioPalette.PaperBg,
    onBackground = StudioPalette.InkPrimary,
    surface = StudioPalette.CardWhite,
    onSurface = StudioPalette.InkPrimary,
    surfaceVariant = StudioPalette.CardMuted,
    onSurfaceVariant = StudioPalette.InkSecondary,
    outline = StudioPalette.Hairline,
    error = StudioPalette.Danger
)

private val StudioDarkColors = darkColorScheme(
    primary = Color(0xFF8FB0FF),
    onPrimary = Color(0xFF0A2269),
    primaryContainer = Color(0xFF1A3A9C),
    onPrimaryContainer = Color(0xFFDCE5FF),
    secondary = Color(0xFFFFB59B),
    background = Color(0xFF0F131C),
    onBackground = Color(0xFFF2F3F7),
    surface = Color(0xFF171C28),
    onSurface = Color(0xFFF2F3F7),
    surfaceVariant = Color(0xFF222938),
    onSurfaceVariant = Color(0xFFB6BDCE),
    outline = Color(0xFF323A4E)
)

val DocScanTypography = Typography(
    headlineMedium = TextStyle(
        fontFamily = DisplayFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 26.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.5).sp
    ),
    titleLarge = TextStyle(
        fontFamily = DisplayFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 26.sp
    ),
    titleMedium = TextStyle(
        fontFamily = DisplayFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = BodyFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = BodyFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 13.5.sp,
        lineHeight = 19.sp
    ),
    labelLarge = TextStyle(
        fontFamily = BodyFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.5.sp,
        lineHeight = 18.sp
    ),
    labelSmall = TextStyle(
        fontFamily = BodyFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 11.5.sp,
        lineHeight = 15.sp
    )
)

@Composable
fun DocScanTheme(
    useDynamicColor: Boolean = false,
    darkTheme: Boolean = false,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = when {
        useDynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            dynamicLightColorScheme(context)
        }
        darkTheme -> StudioDarkColors
        else -> StudioLightColors
    }
    MaterialTheme(
        colorScheme = colorScheme,
        typography = DocScanTypography,
        content = content
    )
}
