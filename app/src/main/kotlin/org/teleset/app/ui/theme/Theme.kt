// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import org.teleset.app.R

/** The 1920s telegraph-office palette. */
@Immutable
data class TelegraphColors(
    val paper: Color,
    val paperShade: Color,
    val ink: Color,
    val inkFaded: Color,
    val oxblood: Color,
    val brass: Color,
    val brassShadow: Color,
    val brassHighlight: Color,
    val bakelite: Color,
)

val DayTelegraph = TelegraphColors(
    paper = Color(0xFFEFE6D2),
    paperShade = Color(0xFFE2D6BC),
    ink = Color(0xFF1E1A16),
    inkFaded = Color(0xFF8C7B64),
    oxblood = Color(0xFF7A1E1E),
    brass = Color(0xFFB08D57),
    brassShadow = Color(0xFF7D6036),
    brassHighlight = Color(0xFFE3C88F),
    bakelite = Color(0xFF2A211B),
)

/** Night variant: dark sepia paper with cream ink. */
val NightTelegraph = TelegraphColors(
    paper = Color(0xFF221C16),
    paperShade = Color(0xFF2D251D),
    ink = Color(0xFFEDE3CC),
    inkFaded = Color(0xFF9C8B72),
    oxblood = Color(0xFFC0504A),
    brass = Color(0xFFC49E62),
    brassShadow = Color(0xFF7D6036),
    brassHighlight = Color(0xFFEBD39E),
    bakelite = Color(0xFF0F0C0A),
)

val LocalTelegraph = staticCompositionLocalOf { DayTelegraph }

val SpecialElite = FontFamily(Font(R.font.special_elite))
val CourierPrime = FontFamily(
    Font(R.font.courier_prime),
    Font(R.font.courier_prime_bold, FontWeight.Bold),
)

private val TelegraphTypography = Typography(
    displaySmall = TextStyle(fontFamily = SpecialElite, fontSize = 30.sp, letterSpacing = 1.5.sp),
    headlineSmall = TextStyle(fontFamily = SpecialElite, fontSize = 22.sp, letterSpacing = 1.sp),
    titleMedium = TextStyle(fontFamily = SpecialElite, fontSize = 16.sp, letterSpacing = 2.sp),
    bodyLarge = TextStyle(fontFamily = CourierPrime, fontSize = 16.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontFamily = CourierPrime, fontSize = 14.sp, lineHeight = 20.sp),
    labelLarge = TextStyle(fontFamily = CourierPrime, fontWeight = FontWeight.Bold, fontSize = 14.sp, letterSpacing = 2.sp),
    labelSmall = TextStyle(fontFamily = CourierPrime, fontSize = 11.sp, letterSpacing = 1.sp),
)

@Composable
fun TelegraphTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val t = if (dark) NightTelegraph else DayTelegraph
    val scheme = if (dark) {
        darkColorScheme(primary = t.brass, secondary = t.oxblood, background = t.paper, surface = t.paper, onBackground = t.ink, onSurface = t.ink)
    } else {
        lightColorScheme(primary = t.oxblood, secondary = t.brass, background = t.paper, surface = t.paper, onBackground = t.ink, onSurface = t.ink)
    }
    CompositionLocalProvider(LocalTelegraph provides t) {
        MaterialTheme(colorScheme = scheme, typography = TelegraphTypography, content = content)
    }
}
