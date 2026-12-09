package io.calcifer.hibi.demo

import androidx.compose.ui.graphics.Color

internal object MarsTheme : HibiTheme {
    override val id = "mars"
    override val labelKey = "appearance.mars"
    override val light = ShellColors(
        canvas = Color(0xFFEFD2C3), paper = Color(0xFFFBE5D9), ink = Color(0xFF2D1817), muted = Color(0xFF623F37),
        line = Color(0xFF975D4B), tint = Color(0xFFE8BEAA), detail = Color(0xFF792F22),
        solid = Color(0xFF973A22), onSolid = Color(0xFFFFF0E7), danger = Color(0xFF8C1740), onDanger = Color(0xFFFFF1F4),
    )
    override val dark = ShellColors(
        canvas = Color(0xFF1F1819), paper = Color(0xFF2D2020), ink = Color(0xFFFCE9E0), muted = Color(0xFFDEB7A8),
        line = Color(0xFFB17D6E), tint = Color(0xFF3F2A29), detail = Color(0xFFF7BD9F),
        solid = Color(0xFFF2A17C), onSolid = Color(0xFF391B14), danger = Color(0xFFFF8EAB), onDanger = Color(0xFF450D25),
    )
}
