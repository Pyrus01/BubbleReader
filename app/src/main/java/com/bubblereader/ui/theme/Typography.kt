package com.bubblereader.ui.theme

import androidx.annotation.FontRes
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import com.bubblereader.R

private val BaseTypography = Typography()
private val BrandWidth = arrayOf(FontVariation.width(94f))

@OptIn(ExperimentalTextApi::class)
fun TextStyle.voice(
    @FontRes font: Int,
    weight: Int,
    vararg axes: FontVariation.Setting,
    opticalSizing: Boolean = true,
): TextStyle {
    val variationSettings = buildList {
        add(FontVariation.weight(weight))
        if (opticalSizing && fontSize.isSp) {
            add(FontVariation.opticalSizing(fontSize))
        }
        addAll(axes)
    }.toTypedArray()

    return copy(
        fontWeight = FontWeight(weight),
        fontFamily = FontFamily(
            Font(
                resId = font,
                weight = FontWeight(weight),
                variationSettings = FontVariation.Settings(*variationSettings),
            ),
        ),
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
val BubbleReaderTypography: Typography = BaseTypography.copy(
    displayLarge = BaseTypography.displayLarge.voice(R.font.bricolage_grotesque, 700, *BrandWidth),
    displayMedium = BaseTypography.displayMedium.voice(R.font.bricolage_grotesque, 700, *BrandWidth),
    displaySmall = BaseTypography.displaySmall.voice(R.font.bricolage_grotesque, 700, *BrandWidth),
    headlineLarge = BaseTypography.headlineLarge.voice(R.font.bricolage_grotesque, 700, *BrandWidth),
    headlineMedium = BaseTypography.headlineMedium.voice(R.font.bricolage_grotesque, 700, *BrandWidth),
    headlineSmall = BaseTypography.headlineSmall.voice(R.font.bricolage_grotesque, 650, *BrandWidth),
    titleLarge = BaseTypography.titleLarge.voice(R.font.bricolage_grotesque, 650, *BrandWidth),
    titleMedium = BaseTypography.titleMedium.voice(R.font.google_sans_flex, 500),
    titleSmall = BaseTypography.titleSmall.voice(R.font.google_sans_flex, 500),
    bodyLarge = BaseTypography.bodyLarge.voice(R.font.google_sans_flex, 400),
    bodyMedium = BaseTypography.bodyMedium.voice(R.font.google_sans_flex, 400),
    bodySmall = BaseTypography.bodySmall.voice(R.font.google_sans_flex, 400),
    labelLarge = BaseTypography.labelLarge.voice(R.font.google_sans_flex, 500),
    labelMedium = BaseTypography.labelMedium.voice(R.font.google_sans_flex, 500),
    labelSmall = BaseTypography.labelSmall.voice(R.font.google_sans_flex, 500),
    displayLargeEmphasized = BaseTypography.displayLargeEmphasized.voice(R.font.bricolage_grotesque, 800, *BrandWidth),
    displayMediumEmphasized = BaseTypography.displayMediumEmphasized.voice(R.font.bricolage_grotesque, 800, *BrandWidth),
    displaySmallEmphasized = BaseTypography.displaySmallEmphasized.voice(R.font.bricolage_grotesque, 800, *BrandWidth),
    headlineLargeEmphasized = BaseTypography.headlineLargeEmphasized.voice(R.font.bricolage_grotesque, 800, *BrandWidth),
    headlineMediumEmphasized = BaseTypography.headlineMediumEmphasized.voice(R.font.bricolage_grotesque, 800, *BrandWidth),
    headlineSmallEmphasized = BaseTypography.headlineSmallEmphasized.voice(R.font.bricolage_grotesque, 750, *BrandWidth),
    titleLargeEmphasized = BaseTypography.titleLargeEmphasized.voice(R.font.bricolage_grotesque, 750, *BrandWidth),
    titleMediumEmphasized = BaseTypography.titleMediumEmphasized.voice(R.font.google_sans_flex, 650),
    titleSmallEmphasized = BaseTypography.titleSmallEmphasized.voice(R.font.google_sans_flex, 650),
    bodyLargeEmphasized = BaseTypography.bodyLargeEmphasized.voice(R.font.google_sans_flex, 500),
    bodyMediumEmphasized = BaseTypography.bodyMediumEmphasized.voice(R.font.google_sans_flex, 500),
    bodySmallEmphasized = BaseTypography.bodySmallEmphasized.voice(R.font.google_sans_flex, 500),
    labelLargeEmphasized = BaseTypography.labelLargeEmphasized.voice(R.font.google_sans_flex, 700),
    labelMediumEmphasized = BaseTypography.labelMediumEmphasized.voice(R.font.google_sans_flex, 700),
    labelSmallEmphasized = BaseTypography.labelSmallEmphasized.voice(R.font.google_sans_flex, 700),
)

private val MonoLabelStyle: TextStyle = BaseTypography.labelMedium
    .voice(R.font.google_sans_code, 500, opticalSizing = false)
    .copy(fontFeatureSettings = "tnum")

private val MonoSmallStyle: TextStyle = BaseTypography.labelSmall
    .voice(R.font.google_sans_code, 500, opticalSizing = false)
    .copy(fontFeatureSettings = "tnum")

@Composable
fun monoLabelStyle(): TextStyle = MonoLabelStyle

@Composable
fun monoSmallStyle(): TextStyle = MonoSmallStyle
