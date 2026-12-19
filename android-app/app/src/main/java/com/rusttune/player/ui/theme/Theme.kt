package com.rusttune.player.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import java.io.File

data class RustTuneColors(
    val surfacePrimary: Color,
    val surfaceSecondary: Color,
    val surfaceElevated: Color,
    val hairlineBorder: Color,
    val contentPrimary: Color,
    val contentSecondary: Color,
    val accentSignal: Color,
    val isDark: Boolean,
)

private val LightPalette = RustTuneColors(
    surfacePrimary = Color(0xFFFFFFFF),
    surfaceSecondary = Color(0xFFF5F5F7),
    surfaceElevated = Color(0xFFFFFFFF),
    hairlineBorder = Color(0xFFE5E5EA),
    contentPrimary = Color(0xFF111114),
    contentSecondary = Color(0xFF5E5E66),
    accentSignal = Color(0xFFC81E3A),
    isDark = false,
)

private val DarkPalette = RustTuneColors(
    surfacePrimary = Color(0xFF0D0D0F),
    surfaceSecondary = Color(0xFF18181C),
    surfaceElevated = Color(0xFF232329),
    hairlineBorder = Color(0xFF32323A),
    contentPrimary = Color(0xFFF5F5F7),
    contentSecondary = Color(0xFFA1A1AA),
    accentSignal = Color(0xFFFF4F6B),
    isDark = true,
)

val LocalRustTuneColors = staticCompositionLocalOf { DarkPalette }

val RustTuneTypography = Typography(
    headlineLarge = TextStyle(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold),
    headlineMedium = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        fontFeatureSettings = "tnum",
    ),
)

@Composable
fun RustTuneTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val palette = if (darkTheme) DarkPalette else LightPalette
    val m3Scheme = if (darkTheme) {
        darkColorScheme(
            primary = palette.accentSignal,
            background = palette.surfacePrimary,
            surface = palette.surfaceSecondary,
            surfaceVariant = palette.surfaceElevated,
            onBackground = palette.contentPrimary,
            onSurface = palette.contentPrimary,
            onSurfaceVariant = palette.contentSecondary,
        )
    } else {
        lightColorScheme(
            primary = palette.accentSignal,
            background = palette.surfacePrimary,
            surface = palette.surfaceSecondary,
            surfaceVariant = palette.surfaceElevated,
            onBackground = palette.contentPrimary,
            onSurface = palette.contentPrimary,
            onSurfaceVariant = palette.contentSecondary,
        )
    }

    CompositionLocalProvider(LocalRustTuneColors provides palette) {
        MaterialTheme(
            colorScheme = m3Scheme,
            typography = RustTuneTypography,
            content = content,
        )
    }
}

@Composable
fun TrackArtwork(
    coverPath: String?,
    size: Dp,
    cornerRadius: Dp = 10.dp,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRustTuneColors.current
    val shape = RoundedCornerShape(cornerRadius)
    val file = coverPath?.let { File(it) }?.takeIf { it.exists() }

    if (file != null) {
        AsyncImage(
            model = file,
            contentDescription = "专辑封面",
            contentScale = ContentScale.Crop,
            modifier = modifier.size(size).clip(shape),
        )
    } else {
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(colors.surfaceSecondary),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.MusicNote,
                contentDescription = null,
                tint = colors.contentSecondary,
                modifier = Modifier.size(size * 0.42f),
            )
        }
    }
}

fun formatDurationMs(ms: Long): String {
    val totalSecs = (ms / 1000L).coerceAtLeast(0L)
    val mins = totalSecs / 60L
    val secs = totalSecs % 60L
    return "%02d:%02d".format(mins, secs)
}
