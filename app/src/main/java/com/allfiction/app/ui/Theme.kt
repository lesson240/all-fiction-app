package com.allfiction.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Cyan = Color(0xFF00E5FF)
val Magenta = Color(0xFFFF2BD6)
val Good = Color(0xFF2EE59D)
val Warn = Color(0xFFFFC233)
val Bad = Color(0xFFFF4D5E)
val Muted = Color(0xFF8A8FA3)
val Panel = Color(0xFF14141F)
val Night = Color(0xFF0A0A12)

@Composable
fun AllFictionTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Cyan,
            onPrimary = Color.Black,
            secondary = Magenta,
            background = Night,
            surface = Panel,
            surfaceVariant = Color(0xFF1C1C2B),
        ),
        content = content,
    )
}
