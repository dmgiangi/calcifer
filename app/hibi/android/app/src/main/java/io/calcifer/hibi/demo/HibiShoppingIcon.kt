package io.calcifer.hibi.demo

import android.util.Xml
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import java.io.ByteArrayInputStream
import org.xmlpull.v1.XmlPullParser

internal data class ShoppingCatalogIcon(
    val paths: List<Path>, val viewBox: List<Float>, val width: Float, val cap: StrokeCap, val join: StrokeJoin,
)

internal val shoppingManualIcon = ShoppingCatalogIcon(
    paths = listOf(Path().apply {
        moveTo(8f, 8f)
        cubicTo(8f, 5.8f, 9.8f, 4f, 12f, 4f)
        cubicTo(14.2f, 4f, 16f, 5.8f, 16f, 8f)
        cubicTo(16f, 11f, 12f, 11f, 12f, 14.5f)
        moveTo(12f, 19f)
        lineTo(12f, 19.2f)
    }),
    viewBox = listOf(0f, 0f, 24f, 24f), width = 1.5f, cap = StrokeCap.Round, join = StrokeJoin.Round,
)

private const val svgNumberPattern = "[-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?"
private val svgNumber = Regex(svgNumberPattern)
private val svgViewBox = Regex(List(4) { "($svgNumberPattern)" }.joinToString("(?:[ \\t\\r\\n]*,[ \\t\\r\\n]*|[ \\t\\r\\n]+)"))
private const val svgNamespace = "http://www.w3.org/2000/svg"

internal fun readShoppingIcon(bytes: ByteArray): ShoppingCatalogIcon {
    val xml = Xml.newPullParser()
    xml.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
    xml.setInput(ByteArrayInputStream(bytes), null)
    val paths = mutableListOf<Path>()
    var root: Map<String, String>? = null
    var title = false
    var insideTitle = false
    while (true) {
        when (xml.nextToken()) {
            XmlPullParser.END_DOCUMENT -> break
            XmlPullParser.START_TAG -> {
                require(xml.namespace == svgNamespace)
                val fields = (0 until xml.attributeCount).associate { index ->
                    require(xml.getAttributeNamespace(index).isEmpty())
                    xml.getAttributeName(index) to xml.getAttributeValue(index)
                }
                when (xml.depth) {
                    1 -> {
                        require(root == null && xml.name == "svg")
                        require(fields.keys.all { it in setOf("fill", "stroke", "viewBox", "stroke-width", "stroke-linecap", "stroke-linejoin") })
                        require(fields["fill"] == "none" && fields["stroke"] == "currentColor")
                        root = fields
                    }
                    2 -> when (xml.name) {
                        "path" -> {
                            require(fields.keys == setOf("d"))
                            val data = fields.getValue("d").trim()
                            require(data.isNotEmpty() && data.first() in "Mm")
                            paths += PathParser().parsePathString(data).toPath()
                        }
                        "title" -> {
                            require(!title && fields.isEmpty())
                            title = true
                            insideTitle = true
                        }
                        else -> error("Unknown Shopping SVG element")
                    }
                    else -> error("Nested Shopping SVG elements are unsupported")
                }
            }
            XmlPullParser.END_TAG -> if (xml.name == "title") insideTitle = false
            XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF, XmlPullParser.IGNORABLE_WHITESPACE ->
                require(insideTitle || xml.text.isNullOrBlank())
            else -> error("Unsupported Shopping SVG markup")
        }
    }
    require(paths.isNotEmpty())
    val fields = requireNotNull(root)
    val viewBox = requireNotNull(svgViewBox.matchEntire(fields.getValue("viewBox").trim(' ', '\t', '\r', '\n')))
        .groupValues.drop(1).map(::shoppingSvgNumber)
    require(viewBox[2] > 0f && viewBox[3] > 0f)
    val width = shoppingSvgNumber((fields["stroke-width"] ?: "1").trim().removeSuffix("px"))
    require(width >= 0f)
    val cap = when (fields["stroke-linecap"] ?: "butt") {
        "butt" -> StrokeCap.Butt
        "round" -> StrokeCap.Round
        "square" -> StrokeCap.Square
        else -> error("Unknown Shopping SVG stroke cap")
    }
    val join = when (fields["stroke-linejoin"] ?: "miter") {
        "miter", "miter-clip" -> StrokeJoin.Miter
        "round", "arcs" -> StrokeJoin.Round
        "bevel" -> StrokeJoin.Bevel
        else -> error("Unknown Shopping SVG stroke join")
    }
    return ShoppingCatalogIcon(paths, viewBox, width, cap, join)
}

private fun shoppingSvgNumber(text: String): Float {
    require(svgNumber.matches(text))
    return text.toFloat().also { require(it.isFinite()) }
}

@Composable
internal fun ShoppingProductIcon(icon: ShoppingCatalogIcon, color: Color, modifier: Modifier) {
    Canvas(modifier) {
        val (left, top, width, height) = icon.viewBox
        val factor = minOf(size.width / width, size.height / height)
        if (!factor.isFinite() || factor <= 0f || icon.width == 0f) return@Canvas
        withTransform({
            translate((size.width - factor * width) / 2f, (size.height - factor * height) / 2f)
            scale(factor, factor, Offset.Zero)
            translate(-left, -top)
        }) {
            icon.paths.forEach { drawPath(it, color, style = Stroke(icon.width, cap = icon.cap, join = icon.join)) }
        }
    }
}
