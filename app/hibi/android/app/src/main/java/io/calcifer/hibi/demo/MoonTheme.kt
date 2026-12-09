package io.calcifer.hibi.demo

import androidx.compose.ui.graphics.Color

internal object MoonTheme : HibiTheme {
    override val id = "moon"
    override val labelKey = "appearance.moon"
    override val light = ShellColors(
        canvas = Color(0xFFF2F1F5), paper = Color(0xFFFBF9FC), ink = Color(0xFF292432), muted = Color(0xFF5B5368),
        line = Color(0xFF81778F), tint = Color(0xFFE5E1EC), detail = Color(0xFF534564),
        solid = Color(0xFF64567E), onSolid = Color(0xFFFBF9FC), danger = Color(0xFF9B374C), onDanger = Color(0xFFFFF7F8),
    )
    override val dark = ShellColors(
        canvas = Color(0xFF211A2C), paper = Color(0xFF2C2338), ink = Color(0xFFF2EBF7), muted = Color(0xFFC1B4CE),
        line = Color(0xFF8B7B9F), tint = Color(0xFF392D49), detail = Color(0xFFD3BFE8),
        solid = Color(0xFFBCA8D8), onSolid = Color(0xFF2D213E), danger = Color(0xFFF4A4B0), onDanger = Color(0xFF461E2A),
    )
}
