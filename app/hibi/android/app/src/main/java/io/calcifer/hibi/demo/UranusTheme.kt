package io.calcifer.hibi.demo

import androidx.compose.ui.graphics.Color

internal object UranusTheme : HibiTheme {
    override val id = "uranus"
    override val labelKey = "appearance.uranus"
    override val light = ShellColors(
        canvas = Color(0xFFF0FAFA), paper = Color(0xFFF9FEFF), ink = Color(0xFF102E35), muted = Color(0xFF3C5C64),
        line = Color(0xFF5F8289), tint = Color(0xFFD9F0F1), detail = Color(0xFF155764),
        solid = Color(0xFF006574), onSolid = Color(0xFFF3FFFF), danger = Color(0xFFA02843), onDanger = Color(0xFFFFF7F9),
    )
    override val dark = ShellColors(
        canvas = Color(0xFF0B2026), paper = Color(0xFF112B32), ink = Color(0xFFE6FAFB), muted = Color(0xFFA9CCD1),
        line = Color(0xFF739DA5), tint = Color(0xFF193A42), detail = Color(0xFFB0EEEF),
        solid = Color(0xFF83E2E6), onSolid = Color(0xFF0A3038), danger = Color(0xFFFFB0BC), onDanger = Color(0xFF4A1425),
    )
}
