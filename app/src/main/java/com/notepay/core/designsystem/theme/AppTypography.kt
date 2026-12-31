package com.notepay.core.designsystem.theme

import androidx.compose.material3.Typography
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.notepay.R

val FrauncesFontFamily = FontFamily(
    Font(R.font.fraunces_variable)
)

val InterFontFamily = FontFamily(
    Font(R.font.inter_variable)
)

/**
 * Single source of truth for Material 3 [Typography] (consolidated from legacy `Type.kt`).
 * Display/headline styles use Fraunces; titles, body, labels, and tabular amounts use Inter.
 * Every style honors the 12sp minimum for WCAG readability.
 */
internal val NotePayTypography = Typography(
    displayLarge = TextStyle(
        fontFamily = FrauncesFontFamily,
        fontSize = 32.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 38.sp,
        letterSpacing = (-0.01).sp,
    ),
    displayMedium = TextStyle(
        fontFamily = FrauncesFontFamily,
        fontSize = 28.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 34.sp,
    ),
    displaySmall = TextStyle(
        fontFamily = FrauncesFontFamily,
        fontSize = 24.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 30.sp,
    ),
    headlineLarge = TextStyle(
        fontFamily = FrauncesFontFamily,
        fontSize = 22.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 28.sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = FrauncesFontFamily,
        fontSize = 20.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 26.sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = FrauncesFontFamily,
        fontSize = 18.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 24.sp,
    ),
    titleLarge = TextStyle(
        fontFamily = InterFontFamily,
        fontSize = 19.sp,
        fontWeight = FontWeight.Bold,
        lineHeight = 24.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = InterFontFamily,
        fontSize = 17.sp,
        fontWeight = FontWeight.Bold,
        lineHeight = 22.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = InterFontFamily,
        fontSize = 15.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 20.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = InterFontFamily,
        fontSize = 16.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 22.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = InterFontFamily,
        fontSize = 14.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 20.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = InterFontFamily,
        fontSize = 12.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 16.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = InterFontFamily,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = InterFontFamily,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 16.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = InterFontFamily,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        lineHeight = 16.sp,
        letterSpacing = 0.08.sp,
    ),
)

/**
 * Semantic NotePay typography tokens (DESIGN.md §3).
 * Amounts always use Inter + `tnum`, never serif. All styles remain >= 12sp.
 */
@Immutable
data class AppTypography(
    val displaySerif: TextStyle,
    val eyebrow: TextStyle,
    val amountHero: TextStyle,
    val amountCard: TextStyle,
    val amountRow: TextStyle,
    val displayLarge: TextStyle = NotePayTypography.displayLarge,
    val displayMedium: TextStyle = NotePayTypography.displayMedium,
    val displaySmall: TextStyle = NotePayTypography.displaySmall,
    val headlineLarge: TextStyle = NotePayTypography.headlineLarge,
    val headlineMedium: TextStyle = NotePayTypography.headlineMedium,
    val headlineSmall: TextStyle = NotePayTypography.headlineSmall,
    val titleLarge: TextStyle = NotePayTypography.titleLarge,
    val titleMedium: TextStyle = NotePayTypography.titleMedium,
    val titleSmall: TextStyle = NotePayTypography.titleSmall,
    val bodyLarge: TextStyle = NotePayTypography.bodyLarge,
    val bodyMedium: TextStyle = NotePayTypography.bodyMedium,
    val bodySmall: TextStyle = NotePayTypography.bodySmall,
    val labelLarge: TextStyle = NotePayTypography.labelLarge,
    val labelMedium: TextStyle = NotePayTypography.labelMedium,
    val labelSmall: TextStyle = NotePayTypography.labelSmall,
)

val DefaultAppTypography = AppTypography(
    displaySerif = TextStyle(
        fontFamily = FrauncesFontFamily,
        fontSize = 26.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 30.sp,
    ),
    eyebrow = TextStyle(
        fontFamily = InterFontFamily,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 16.sp,
        letterSpacing = 0.08.em,
    ),
    amountHero = TextStyle(
        fontFamily = InterFontFamily,
        fontSize = 44.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 48.sp,
        letterSpacing = (-0.03).em,
        fontFeatureSettings = "tnum",
    ),
    amountCard = TextStyle(
        fontFamily = InterFontFamily,
        fontSize = 20.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 26.sp,
        fontFeatureSettings = "tnum",
    ),
    amountRow = TextStyle(
        fontFamily = InterFontFamily,
        fontSize = 15.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 20.sp,
        fontFeatureSettings = "tnum",
    ),
)

val LocalAppTypography = staticCompositionLocalOf { DefaultAppTypography }
