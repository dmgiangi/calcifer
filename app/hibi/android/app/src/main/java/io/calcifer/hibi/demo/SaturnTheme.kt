package io.calcifer.hibi.demo

import androidx.compose.ui.graphics.Color

internal object SaturnTheme : HibiTheme {
    override val id = "saturn"
    override val labelKey = "appearance.saturn"
    override val light = ShellColors(
        canvas = Color(0xFFF4EEDC), paper = Color(0xFFFBF7EB), ink = Color(0xFF2C2B20), muted = Color(0xFF59543D),
        line = Color(0xFF807956), tint = Color(0xFFE9DFC4), detail = Color(0xFF4F512F),
        solid = Color(0xFF62603A), onSolid = Color(0xFFFBF7EB), danger = Color(0xFF943B46), onDanger = Color(0xFFFFF4F4),
    )
    override val dark = ShellColors(
        canvas = Color(0xFF242319), paper = Color(0xFF302D20), ink = Color(0xFFF7EFD7), muted = Color(0xFFC8BC9C),
        line = Color(0xFFA09570), tint = Color(0xFF413C2A), detail = Color(0xFFE2D4AE),
        solid = Color(0xFFD9C798), onSolid = Color(0xFF342D1B), danger = Color(0xFFF4A7AF), onDanger = Color(0xFF481A24),
    )
}
