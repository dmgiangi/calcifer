package io.calcifer.hibi.demo

import androidx.compose.ui.graphics.Color

internal object JupiterTheme : HibiTheme {
    override val id = "jupiter"
    override val labelKey = "appearance.jupiter"
    override val light = ShellColors(
        canvas = Color(0xFFEEE6DF), paper = Color(0xFFFCF9F6), ink = Color(0xFF2D231F), muted = Color(0xFF665149),
        line = Color(0xFF8D7164), tint = Color(0xFFE7D5C8), detail = Color(0xFF70452F),
        solid = Color(0xFF93451E), onSolid = Color(0xFFFCF9F6), danger = Color(0xFF8A2249), onDanger = Color(0xFFFFF4F8),
    )
    override val dark = ShellColors(
        canvas = Color(0xFF241B19), paper = Color(0xFF332724), ink = Color(0xFFF8ECE6), muted = Color(0xFFD1B8AB),
        line = Color(0xFFB28D7B), tint = Color(0xFF49362F), detail = Color(0xFFF1C7A9),
        solid = Color(0xFFF0A46B), onSolid = Color(0xFF361C12), danger = Color(0xFFFFA8CA), onDanger = Color(0xFF480E2A),
    )
}
