package io.calcifer.hibi.demo

import androidx.compose.ui.graphics.Color

internal object SunTheme : HibiTheme {
    override val id = "sun"
    override val labelKey = "appearance.sun"
    override val light = ShellColors(
        canvas = Color(0xFFFFF5D9), paper = Color(0xFFFFFBF0), ink = Color(0xFF2E210F), muted = Color(0xFF66502D),
        line = Color(0xFF9A7632), tint = Color(0xFFFCE6AE), detail = Color(0xFF785100),
        solid = Color(0xFFB27A00), onSolid = Color(0xFF201300), danger = Color(0xFF982653), onDanger = Color(0xFFFFF4F8),
    )
    override val dark = ShellColors(
        canvas = Color(0xFF24170F), paper = Color(0xFF302014), ink = Color(0xFFFFF0D5), muted = Color(0xFFD5B68A),
        line = Color(0xFFB28B4F), tint = Color(0xFF412B1B), detail = Color(0xFFF1D093),
        solid = Color(0xFFFFC63A), onSolid = Color(0xFF301B00), danger = Color(0xFFFF9ABB), onDanger = Color(0xFF400C2B),
    )
}
