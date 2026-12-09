package io.calcifer.hibi.demo

import androidx.compose.ui.graphics.Color

internal object NeptuneTheme : HibiTheme {
    override val id = "neptune"
    override val labelKey = "appearance.neptune"
    override val light = ShellColors(
        canvas = Color(0xFFEAF3FF), paper = Color(0xFFF7FAFF), ink = Color(0xFF101F3E), muted = Color(0xFF435B82),
        line = Color(0xFF6780A9), tint = Color(0xFFDCEAFF), detail = Color(0xFF244D9A),
        solid = Color(0xFF2449BD), onSolid = Color(0xFFF6FAFF), danger = Color(0xFFA2253A), onDanger = Color(0xFFFFF7F8),
    )
    override val dark = ShellColors(
        canvas = Color(0xFF08162F), paper = Color(0xFF102346), ink = Color(0xFFEDF4FF), muted = Color(0xFFADC4E7),
        line = Color(0xFF698BBD), tint = Color(0xFF18335C), detail = Color(0xFFB4D5FF),
        solid = Color(0xFF8CAEFF), onSolid = Color(0xFF0B204D), danger = Color(0xFFFF9FAD), onDanger = Color(0xFF4A1226),
    )
}
