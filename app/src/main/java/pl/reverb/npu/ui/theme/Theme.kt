package pl.reverb.npu.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.graphics.Color

private val DarkColors = darkColorScheme(
    primary = Color(0xFF7CB8FF),
    onPrimary = Color(0xFF00315C),
    primaryContainer = Color(0xFF0B487E),
    onPrimaryContainer = Color(0xFFD4E7FF),
    secondary = Color(0xFF66DDB3),
    onSecondary = Color(0xFF003828),
    secondaryContainer = Color(0xFF00513B),
    onSecondaryContainer = Color(0xFF84FADB),
    background = Color(0xFF0E141B),
    surface = Color(0xFF151D26),
    surfaceVariant = Color(0xFF202B38)
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF135CA3),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6E6FF),
    onPrimaryContainer = Color(0xFF001B3A),
    secondary = Color(0xFF006C4F),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF88F8CE),
    onSecondaryContainer = Color(0xFF002116),
    background = Color(0xFFF6F8FC),
    surface = Color.White,
    surfaceVariant = Color(0xFFE8EEF6)
)

@Composable
fun ReverbTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content
    )
}
