// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app.ui.theme

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.text.Html
import android.text.Spanned
import android.text.style.StyleSpan
import androidx.annotation.StringRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import dev.ipabox.app.ContainerSettings

@Immutable
data class IpaBoxStatusColors(
    val ok: Color,
    val warning: Color,
    val error: Color,
)

private val DarkStatusColors = IpaBoxStatusColors(
    ok = Color(0xFF3DDC84),
    warning = Color(0xFFFFB340),
    error = Color(0xFFFF5449),
)

private val LightStatusColors = IpaBoxStatusColors(
    ok = Color(0xFF006D3B),
    warning = Color(0xFF8C5000),
    error = Color(0xFFBA1A1A),
)

val LocalStatusColors = staticCompositionLocalOf { DarkStatusColors }

private val EmeraldDarkColorScheme = darkColorScheme(
    primary = Color(0xFF3DDC84),
    onPrimary = Color(0xFF00391C),
    primaryContainer = Color(0xFF00522B),
    onPrimaryContainer = Color(0xFFA7F7C1),
    secondary = Color(0xFFB7CCB9),
    onSecondary = Color(0xFF233427),
    secondaryContainer = Color(0xFF394B3C),
    onSecondaryContainer = Color(0xFFD3E8D4),
    tertiary = Color(0xFFA2CED9),
    onTertiary = Color(0xFF02363F),
    tertiaryContainer = Color(0xFF204D56),
    onTertiaryContainer = Color(0xFFBEEAF6),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0E1113),
    onBackground = Color(0xFFE1E3E0),
    surface = Color(0xFF0E1113),
    onSurface = Color(0xFFE1E3E0),
    surfaceVariant = Color(0xFF414942),
    onSurfaceVariant = Color(0xFFC1C9C0),
    outline = Color(0xFF8B938B),
    outlineVariant = Color(0xFF2B312E),
    surfaceContainerLowest = Color(0xFF090C0E),
    surfaceContainerLow = Color(0xFF15191C),
    surfaceContainer = Color(0xFF1A1F23),
    surfaceContainerHigh = Color(0xFF242A2F),
    surfaceContainerHighest = Color(0xFF2F363B),
)

private val EmeraldLightColorScheme = lightColorScheme(
    primary = Color(0xFF006D3B),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFA7F7C1),
    onPrimaryContainer = Color(0xFF00210E),
    secondary = Color(0xFF506353),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD3E8D4),
    onSecondaryContainer = Color(0xFF0E1F13),
    tertiary = Color(0xFF3A656F),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFBEEAF6),
    onTertiaryContainer = Color(0xFF001F25),
    background = Color(0xFFF6FBF4),
    onBackground = Color(0xFF181D19),
    surface = Color(0xFFF6FBF4),
    onSurface = Color(0xFF181D19),
    surfaceVariant = Color(0xFFDDE5DB),
    onSurfaceVariant = Color(0xFF414942),
    outline = Color(0xFF717971),
    outlineVariant = Color(0xFFC1C9C0),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF0F5EE),
    surfaceContainer = Color(0xFFEAEFE8),
    surfaceContainerHigh = Color(0xFFE5EAE3),
    surfaceContainerHighest = Color(0xFFDFE4DD),
)

private val IpaBoxShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

object IpaBoxThemeTokens {
    val status: IpaBoxStatusColors
        @Composable
        @ReadOnlyComposable
        get() = LocalStatusColors.current
}

object AppThemeState {
    private var initialized = false
    private val modeState = mutableIntStateOf(ContainerSettings.THEME_SYSTEM)

    fun current(context: Context): Int {
        if (!initialized) {
            initialized = true
            modeState.intValue = ContainerSettings.getThemeMode(context.applicationContext)
        }
        return modeState.intValue
    }

    fun setMode(context: Context, mode: Int) {
        initialized = true
        ContainerSettings.setThemeMode(context.applicationContext, mode)
        modeState.intValue = ContainerSettings.getThemeMode(context.applicationContext)
    }
}

@Composable
fun IpaBoxTheme(
    darkTheme: Boolean? = null,
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val useDarkTheme = darkTheme ?: when (AppThemeState.current(context)) {
        ContainerSettings.THEME_LIGHT -> false
        ContainerSettings.THEME_DARK -> true
        else -> isSystemInDarkTheme()
    }
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (useDarkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        useDarkTheme -> EmeraldDarkColorScheme
        else -> EmeraldLightColorScheme
    }
    val statusColors = if (useDarkTheme) DarkStatusColors else LightStatusColors

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insets = WindowCompat.getInsetsController(window, view)
            insets.isAppearanceLightStatusBars = !useDarkTheme
            insets.isAppearanceLightNavigationBars = !useDarkTheme
        }
    }

    CompositionLocalProvider(LocalStatusColors provides statusColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            shapes = IpaBoxShapes,
            content = content,
        )
    }
}

@Composable
fun htmlStringResource(@StringRes id: Int): AnnotatedString {
    val raw = stringResource(id)
    val spanned: Spanned = Html.fromHtml(raw, Html.FROM_HTML_MODE_COMPACT)
    return buildAnnotatedString {
        append(spanned.toString())
        val spans = spanned.getSpans(0, spanned.length, StyleSpan::class.java)
        for (span in spans) {
            if (span.style == Typeface.BOLD || span.style == Typeface.BOLD_ITALIC) {
                addStyle(
                    SpanStyle(fontWeight = FontWeight.Bold),
                    spanned.getSpanStart(span),
                    spanned.getSpanEnd(span),
                )
            }
        }
    }
}
