package ru.zavod.naryadfoto.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Палитра приложения — цвета иконки «НарядФото» (решение владельца: «цвет
// в приложении не голубой/синий, а зеленоватый как фон у иконки»).
// Прежняя схема была динамической (Material You, из обоев телефона) — она
// и давала синий оттенок. Динамические схемы убраны, тон фиксированный:
// primary #189197 (акцент иконки), тона от градиента фона #1FA8AF -> #117378,
// тёмные нейтрали от #2A363E. Ошибки остались красными.

private val TealLight = lightColorScheme(
    primary = Color(0xFF189197),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFA6F1EC),
    onPrimaryContainer = Color(0xFF003836),
    secondary = Color(0xFF4A6563),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCDE9E6),
    onSecondaryContainer = Color(0xFF05201E),
    tertiary = Color(0xFF4A6557),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFCCEBD7),
    onTertiaryContainer = Color(0xFF052013),
    background = Color(0xFFF6FAF7),
    onBackground = Color(0xFF171D1A),
    surface = Color(0xFFF6FAF7),
    onSurface = Color(0xFF171D1A),
    surfaceVariant = Color(0xFFDAE5E1),
    onSurfaceVariant = Color(0xFF3F4945),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF0F5F2),
    surfaceContainer = Color(0xFFEAF0EC),
    surfaceContainerHigh = Color(0xFFE4EAE7),
    surfaceContainerHighest = Color(0xFFDEE4E1),
    outline = Color(0xFF6F7975),
    inverseSurface = Color(0xFF2C312F),
    inverseOnSurface = Color(0xFFEEF2EF),
    inversePrimary = Color(0xFF7BD8CF),
)

private val TealDark = darkColorScheme(
    primary = Color(0xFF7CD8CE),
    onPrimary = Color(0xFF003834),
    primaryContainer = Color(0xFF00504C),
    onPrimaryContainer = Color(0xFFA6F1EC),
    secondary = Color(0xFFB1CCC7),
    onSecondary = Color(0xFF1C3531),
    secondaryContainer = Color(0xFF334B48),
    onSecondaryContainer = Color(0xFFCDE9E6),
    tertiary = Color(0xFFA6CBBE),
    onTertiary = Color(0xFF1D3529),
    tertiaryContainer = Color(0xFF334B40),
    onTertiaryContainer = Color(0xFFCCEBD7),
    background = Color(0xFF0F1512),
    onBackground = Color(0xFFDCE4E0),
    surface = Color(0xFF0F1512),
    onSurface = Color(0xFFDCE4E0),
    surfaceVariant = Color(0xFF404945),
    onSurfaceVariant = Color(0xFFBFC9C4),
    surfaceContainerLowest = Color(0xFF090F0C),
    surfaceContainerLow = Color(0xFF161C19),
    surfaceContainer = Color(0xFF1A201D),
    surfaceContainerHigh = Color(0xFF232A26),
    surfaceContainerHighest = Color(0xFF2D342F),
    outline = Color(0xFF89938E),
    inverseSurface = Color(0xFFDCE4E0),
    inverseOnSurface = Color(0xFF29312E),
    inversePrimary = Color(0xFF1A8C86),
)

@Composable
fun NaryadFotoTheme(content: @Composable () -> Unit) {
    val colorScheme = if (androidx.compose.foundation.isSystemInDarkTheme()) TealDark else TealLight
    MaterialTheme(colorScheme = colorScheme, content = content)
}
