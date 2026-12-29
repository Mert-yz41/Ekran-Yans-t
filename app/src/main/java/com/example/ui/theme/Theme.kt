package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val StudioDarkColorScheme = darkColorScheme(
    primary = LiveCyan,
    onPrimary = LiveCyanDark,
    primaryContainer = LiveCyanContainer,
    onPrimaryContainer = LiveCyan,
    secondary = ReceiverBlue,
    onSecondary = ReceiverBlueDark,
    secondaryContainer = ReceiverBlueContainer,
    onSecondaryContainer = ReceiverBlue,
    tertiary = SignalAmber,
    onTertiary = StudioCanvas,
    tertiaryContainer = SignalAmberContainer,
    onTertiaryContainer = SignalAmber,
    error = AlertCoral,
    onError = StudioCanvas,
    errorContainer = AlertCoralContainer,
    onErrorContainer = AlertCoral,
    background = StudioCanvas,
    onBackground = InkPrimary,
    surface = StudioSurface,
    onSurface = InkPrimary,
    surfaceVariant = StudioSurfaceHigh,
    onSurfaceVariant = InkSecondary,
    outline = StudioSurfaceBorder,
    outlineVariant = StudioSurfaceBorder,
)

private val AppShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun EkranYansitTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = StudioDarkColorScheme,
        typography = AppTypography,
        shapes = AppShapes,
        content = content,
    )
}
