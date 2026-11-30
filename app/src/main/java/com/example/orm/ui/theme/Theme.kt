package com.example.orm.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF9DBAFF),
    onPrimary = Color(0xFF10294E),
    primaryContainer = Color(0xFF263F67),
    onPrimaryContainer = Color(0xFFE0E9FF),
    secondary = Color(0xFFB8C8E1),
    tertiary = Color(0xFF71D4A8),
    background = Color(0xFF111720),
    surface = Color(0xFF171F2A),
    surfaceVariant = Color(0xFF273241),
)

private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF315FBD),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE7EEFC),
    onPrimaryContainer = Color(0xFF1D3D72),
    secondary = Color(0xFF55677D),
    onSecondary = Color.White,
    tertiary = Color(0xFF21815D),
    background = Color(0xFFF5F6F8),
    surface = Color.White,
    surfaceVariant = Color(0xFFEDF0F4),
    onSurface = Color(0xFF1D2939),
    onSurfaceVariant = Color(0xFF647286),
)

@Composable
fun ORMTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    // Dynamic color is available on Android 12+
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }

        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content
    )
}
