package io.calcifer.hibi.demo

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale

internal val glyphStroke = Stroke(width = 1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round)

@Composable
internal fun Glyph(modifier: Modifier, draw: DrawScope.() -> Unit) {
    Canvas(modifier) {
        val unit = size.minDimension / 24f
        scale(unit, unit, pivot = Offset.Zero, block = draw)
    }
}

internal fun DrawScope.shoppingCartGlyph(color: Color, add: Boolean = false) {
    glyphPath(color, 2f, 5f, 5f, 5f, 8f, 16f, 18f, 16f, if (add) 19f else 21f, if (add) 13f else 8f)
    glyphPath(color, 6f, 9f, if (add) 12f else 21f, 9f)
    drawCircle(color, 1.2f, Offset(9f, 20f))
    drawCircle(color, 1.2f, Offset(17f, 20f))
    if (add) {
        glyphPath(color, 14f, 8f, 22f, 8f)
        glyphPath(color, 18f, 4f, 18f, 12f)
    }
}

internal fun DrawScope.languageGlyph(color: Color) {
    drawCircle(color, 8f, Offset(12f, 12f), style = glyphStroke)
    drawOval(color, Offset(8.5f, 4f), Size(7f, 16f), style = glyphStroke)
    glyphPath(color, 4f, 12f, 20f, 12f)
}

internal fun DrawScope.deleteAccountGlyph(color: Color) {
    glyphPath(color, 4f, 7f, 20f, 7f)
    glyphPath(color, 9f, 7f, 9f, 4f, 15f, 4f, 15f, 7f)
    glyphPath(color, 6f, 7f, 7.5f, 20f, 16.5f, 20f, 18f, 7f)
    glyphPath(color, 10f, 10f, 10.5f, 17f)
    glyphPath(color, 14f, 10f, 13.5f, 17f)
}

internal fun DrawScope.glyphPath(color: Color, vararg xy: Float, closed: Boolean = false) {
    val path = Path().apply {
        moveTo(xy[0], xy[1])
        for (i in 2 until xy.size step 2) lineTo(xy[i], xy[i + 1])
        if (closed) close()
    }
    drawPath(path, color, style = glyphStroke)
}
