package io.calcifer.hibi.demo

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class HibiButtonVariant(val filled: Boolean = false, val destructive: Boolean = false) {
    Primary(filled = true), Secondary, Tonal, Quiet, Danger(destructive = true), DangerPrimary(filled = true, destructive = true),
}

internal val hibiMinTouchTarget = 48.dp
internal val hibiButtonInset = 12.dp

/** Labelled action or choice. Pass the intent, not colors or borders for each screen. */
@Composable
internal fun HibiButton(
    label: String, colors: ShellColors, modifier: Modifier = Modifier,
    variant: HibiButtonVariant = HibiButtonVariant.Secondary, enabled: Boolean = true,
    selected: Boolean? = null, expanded: Boolean? = null, onClick: () -> Unit,
) {
    val inDialog = LocalHibiDialogStyle.current
    val control = if (expanded == null) modifier else {
        val description = hibiExpansionDescription(expanded)
        modifier.semantics { stateDescription = description }
    }
    val width = if (inDialog || selected != null) control.fillMaxWidth() else control
    Box(
        width.hibiButtonSurface(colors, variant = variant, enabled = enabled, selected = selected,
            role = if (selected == null) Role.Button else Role.RadioButton, onClick = onClick)
            .padding(horizontal = hibiButtonInset, vertical = 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        val foreground = when {
            inDialog && variant == HibiButtonVariant.Tonal -> hibiTonalDialogForeground(colors, enabled)
            !enabled -> colors.muted
            variant.filled -> if (variant.destructive) colors.onDanger else colors.onSolid
            variant.destructive -> colors.danger
            variant == HibiButtonVariant.Quiet -> colors.detail
            else -> colors.ink
        }
        val labelStyle = hibiControlText(foreground).let {
            if (selected == true) it.copy(fontWeight = FontWeight.Bold) else it
        }
        if (expanded != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                BasicText(label, Modifier.weight(1f), style = labelStyle)
                Glyph(Modifier.size(16.dp)) {
                    val outer = if (expanded) 15f else 9f
                    glyphPath(foreground, 5f, outer, 12f, 24f - outer, 19f, outer)
                }
            }
        } else {
            BasicText(label, style = labelStyle)
        }
    }
}

@Composable
internal fun hibiExpansionDescription(expanded: Boolean): String =
    hibiText(if (expanded) "common.expanded" else "common.collapsed")

/** The same surface and interaction states for controls with a custom layout, such as wheel rows. */
@Composable
internal fun Modifier.hibiButtonSurface(
    colors: ShellColors, variant: HibiButtonVariant = HibiButtonVariant.Secondary,
    enabled: Boolean = true, selected: Boolean? = null, role: Role = Role.Button, onClick: () -> Unit,
): Modifier {
    val inDialog = LocalHibiDialogStyle.current
    val tonalDialog = inDialog && variant == HibiButtonVariant.Tonal
    val shape = if (inDialog) hibiDialogControlShape else RectangleShape
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val pressed by source.collectIsPressedAsState()
    val solid = variant.filled && enabled
    val solidFill = if (variant.destructive) colors.danger else colors.solid
    val focusColor = if (!solid) colors.ink else if (variant.destructive) colors.onDanger else colors.onSolid
    val fill = when {
        solid && pressed -> lerp(solidFill, focusColor, 0.12f)
        solid -> solidFill
        tonalDialog -> colors.tint
        variant == HibiButtonVariant.Tonal -> if (enabled && pressed) lerp(colors.tint, focusColor, 0.12f) else colors.tint
        selected == true || variant.filled || (enabled && pressed) -> colors.tint
        else -> Color.Transparent
    }
    val rule = when {
        solid -> lerp(solidFill, colors.ink, 0.24f)
        !enabled -> colors.line.copy(alpha = 0.55f)
        selected == true -> colors.detail
        else -> colors.line
    }
    val outlineWidth = when {
        tonalDialog && focused && pressed -> 3.dp
        focused -> 2.dp
        tonalDialog && enabled && pressed -> 1.dp
        else -> 0.dp
    }
    val outlineColor = if (tonalDialog && !focused) colors.detail else focusColor
    return sizeIn(minWidth = hibiMinTouchTarget, minHeight = hibiMinTouchTarget)
        .hibiButtonTarget(source, role, enabled, selected, onClick)
        .then(if (inDialog) Modifier.clip(shape) else Modifier)
        .background(fill)
        .drawBehind {
            val thickness = (if (solid) 2.dp else 1.dp).roundToPx().coerceAtLeast(1).toFloat()
            drawRect(rule, topLeft = Offset(0f, size.height - thickness), size = Size(size.width, thickness))
        }
        .then(if (outlineWidth > 0.dp) Modifier.border(outlineWidth, outlineColor, shape) else Modifier)
}

/** Share tap/selection semantics with icon controls while leaving their sizing and graphics local. */
internal fun Modifier.hibiButtonTarget(
    source: MutableInteractionSource, role: Role = Role.Button, enabled: Boolean = true,
    selected: Boolean? = null, onClick: () -> Unit,
): Modifier = if (selected == null) {
    clickable(source, indication = null, enabled = enabled, role = role, onClick = onClick)
} else {
    selectable(selected, source, indication = null, enabled = enabled, role = role, onClick = onClick)
}

internal fun hibiTonalDialogForeground(colors: ShellColors, enabled: Boolean): Color =
    if (enabled) colors.muted else colors.muted.copy(alpha = 0.58f)

internal fun hibiControlText(color: Color) = TextStyle(color = color, fontSize = 14.sp,
    lineHeight = 20.sp, fontWeight = FontWeight.SemiBold)
