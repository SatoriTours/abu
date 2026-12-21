package local.abu.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp

internal enum class ThemeMode(val label: String) {
    SYSTEM("跟随系统"), LIGHT("浅色"), DARK("深色");

    fun isDark(systemDark: Boolean) = when (this) {
        SYSTEM -> systemDark
        LIGHT -> false
        DARK -> true
    }
}

internal class ThemePreference(load: () -> String?, private val save: (String) -> Unit) {
    var mode by mutableStateOf(load().let { stored ->
        ThemeMode.entries.firstOrNull { it.name == stored } ?: ThemeMode.SYSTEM
    })
        private set

    fun choose(value: ThemeMode) {
        save(value.name)
        mode = value
    }
}

private val Light = lightColorScheme(
    primary = Color(0xFF6750A4),
    onPrimary = Color(0xFFFFFEFC),
    primaryContainer = Color(0xFFECE7F5),
    onPrimaryContainer = Color(0xFF29252F),
    secondary = Color(0xFF6750A4),
    onSecondary = Color(0xFFFFFEFC),
    secondaryContainer = Color(0xFFF3EEF8),
    onSecondaryContainer = Color(0xFF29252F),
    background = Color(0xFFF8F6F2),
    onBackground = Color(0xFF26242A),
    surface = Color(0xFFFFFEFC),
    onSurface = Color(0xFF26242A),
    surfaceVariant = Color(0xFFF0ECE7),
    onSurfaceVariant = Color(0xFF6C6670),
    outline = Color(0xFFD0C9C1),
    outlineVariant = Color(0xFFE5DFD8),
    error = Color(0xFFBB304F),
    onError = Color(0xFFFFFEFC),
    errorContainer = Color(0xFFFDE8EC),
    onErrorContainer = Color(0xFF7A1C30),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFB69FE0),
    onPrimary = Color(0xFF241F2B),
    primaryContainer = Color(0xFF3A3150),
    onPrimaryContainer = Color(0xFFF5F0FF),
    secondary = Color(0xFFB69FE0),
    onSecondary = Color(0xFF241F2B),
    secondaryContainer = Color(0xFF312A38),
    onSecondaryContainer = Color(0xFFF0EAF7),
    background = Color(0xFF191817),
    onBackground = Color(0xFFF3F0EC),
    surface = Color(0xFF211F1D),
    onSurface = Color(0xFFF3F0EC),
    surfaceVariant = Color(0xFF2D2A28),
    onSurfaceVariant = Color(0xFFC1B9C8),
    outline = Color(0xFF4A4545),
    outlineVariant = Color(0xFF3D3937),
    error = Color(0xFFF29AAB),
    onError = Color(0xFF49131E),
    errorContainer = Color(0xFF512A32),
    onErrorContainer = Color(0xFFFFDDE4),
)

private val AbuTypography = Typography().run {
    copy(
        bodyLarge = bodyLarge.copy(lineHeight = 25.sp, letterSpacing = 0.1.sp),
        bodyMedium = bodyMedium.copy(lineHeight = 21.sp, letterSpacing = 0.1.sp),
        labelMedium = labelMedium.copy(letterSpacing = 0.1.sp),
        labelSmall = labelSmall.copy(letterSpacing = 0.1.sp),
    )
}

internal val LocalAbuDark = staticCompositionLocalOf { false }

@Composable
internal fun AbuTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalAbuDark provides dark) {
        MaterialTheme(colorScheme = if (dark) Dark else Light, typography = AbuTypography, content = content)
    }
}
