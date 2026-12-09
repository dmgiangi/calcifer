package io.calcifer.hibi.demo

import androidx.compose.ui.graphics.Color

internal object VenusTheme : HibiTheme {
    override val id = "venus"
    override val labelKey = "appearance.venus"
    override val light = ShellColors(
        canvas = Color(0xFFFBE9E1), paper = Color(0xFFFFF5EF), ink = Color(0xFF341F29), muted = Color(0xFF704D56),
        line = Color(0xFFA16B71), tint = Color(0xFFF3DAD7), detail = Color(0xFF774253),
        solid = Color(0xFF864F50), onSolid = Color(0xFFFFF5EF), danger = Color(0xFFA0194B), onDanger = Color(0xFFFFF5F8),
    )
    override val dark = ShellColors(
        canvas = Color(0xFF261923), paper = Color(0xFF33212D), ink = Color(0xFFFCEDE9), muted = Color(0xFFDDBAC3),
        line = Color(0xFFB28391), tint = Color(0xFF462D3A), detail = Color(0xFFF3C4CE),
        solid = Color(0xFFDDA99A), onSolid = Color(0xFF361B26), danger = Color(0xFFFF8CAC), onDanger = Color(0xFF48091F),
    )
}
