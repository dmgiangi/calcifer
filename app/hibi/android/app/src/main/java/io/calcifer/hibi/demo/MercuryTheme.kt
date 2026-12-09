package io.calcifer.hibi.demo

import androidx.compose.ui.graphics.Color

internal object MercuryTheme : HibiTheme {
    override val id = "mercury"
    override val labelKey = "appearance.mercury"
    override val light = ShellColors(
        canvas = Color(0xFFF0F1F2), paper = Color(0xFFF9FAFA), ink = Color(0xFF24282B), muted = Color(0xFF535B61),
        line = Color(0xFF778087), tint = Color(0xFFE3E6E8), detail = Color(0xFF454F56),
        solid = Color(0xFF3E4C56), onSolid = Color(0xFFF6F8FA), danger = Color(0xFFA33430), onDanger = Color(0xFFFFF9F8),
    )
    override val dark = ShellColors(
        canvas = Color(0xFF1F2224), paper = Color(0xFF272B2E), ink = Color(0xFFEEF0F1), muted = Color(0xFFB0B8BE),
        line = Color(0xFF828D94), tint = Color(0xFF34393D), detail = Color(0xFFD0D8DE),
        solid = Color(0xFFB2C0CA), onSolid = Color(0xFF20282E), danger = Color(0xFFF5A6A0), onDanger = Color(0xFF421A17),
    )
}
