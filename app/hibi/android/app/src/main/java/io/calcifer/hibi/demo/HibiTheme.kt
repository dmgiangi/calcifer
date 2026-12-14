package io.calcifer.hibi.demo

import android.app.LocaleManager
import android.content.Context
import android.content.SharedPreferences
import android.os.LocaleList
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog

internal data class ShellColors(
    val canvas: Color, val paper: Color, val ink: Color, val muted: Color, val line: Color,
    val tint: Color, val detail: Color, val solid: Color, val onSolid: Color, val danger: Color, val onDanger: Color,
)

internal sealed interface HibiTheme {
    val id: String
    val labelKey: String
    val light: ShellColors
    val dark: ShellColors

    fun colors(darkMode: Boolean): ShellColors = if (darkMode) dark else light
}

internal object TerraTheme : HibiTheme {
    override val id = "terra"
    override val labelKey = "appearance.terra"
    override val light = ShellColors(
        canvas = Color(0xFFFBF5E9), paper = Color(0xFFFFFAF0), ink = Color(0xFF2B211B), muted = Color(0xFF604D40),
        line = Color(0xFF95806C), tint = Color(0xFFF2E8D9), detail = Color(0xFF4F3A2B),
        solid = Color(0xFFA4291B), onSolid = Color(0xFFFFFAF0), danger = Color(0xFFA4291B), onDanger = Color(0xFFFFFAF0),
    )
    override val dark = ShellColors(
        canvas = Color(0xFF261E18), paper = Color(0xFF33281F), ink = Color(0xFFF9EDDD), muted = Color(0xFFD9C4AF),
        line = Color(0xFFAC9279), tint = Color(0xFF453528), detail = Color(0xFFF0D8BD),
        solid = Color(0xFFFFB5A5), onSolid = Color(0xFF491708), danger = Color(0xFFFFB5A5), onDanger = Color(0xFF491708),
    )
}

internal object ForestTheme : HibiTheme {
    override val id = "forest"
    override val labelKey = "appearance.forest"
    override val light = ShellColors(
        canvas = Color(0xFFF3F5EB), paper = Color(0xFFFBFCF6), ink = Color(0xFF172B20), muted = Color(0xFF465B4D),
        line = Color(0xFF6E806F), tint = Color(0xFFE3EDDF), detail = Color(0xFF2D513B),
        solid = Color(0xFF285D42), onSolid = Color(0xFFF6FFF7), danger = Color(0xFF9E3329), onDanger = Color(0xFFFFF8F5),
    )
    override val dark = ShellColors(
        canvas = Color(0xFF18251D), paper = Color(0xFF213227), ink = Color(0xFFE6F3E6), muted = Color(0xFFB7CBB9),
        line = Color(0xFF829E86), tint = Color(0xFF2F4435), detail = Color(0xFFD0E6D1),
        solid = Color(0xFFA5D5A8), onSolid = Color(0xFF183925), danger = Color(0xFFFFB4A7), onDanger = Color(0xFF4B1C16),
    )
}

internal val hibiThemes: List<HibiTheme> = listOf(
    TerraTheme, ForestTheme,
    SunTheme, MercuryTheme, VenusTheme, MoonTheme, MarsTheme, JupiterTheme, SaturnTheme, UranusTheme, NeptuneTheme,
)
internal val LocalHibiColors = compositionLocalOf { TerraTheme.light }

internal enum class HibiDisplayMode(val id: String, val labelKey: String) {
    SYSTEM("system", "appearance.mode_system"),
    LIGHT("light", "appearance.mode_light"),
    DARK("dark", "appearance.mode_dark");

    fun isDark(systemDark: Boolean): Boolean = when (this) {
        SYSTEM -> systemDark
        LIGHT -> false
        DARK -> true
    }
}

internal data class HibiAppearance(val theme: HibiTheme, val mode: HibiDisplayMode)

/** Installation-local settings, independent of sign-in and space membership. */
internal class HibiThemePreference(context: Context, name: String = "hibi_appearance") {
    private val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    fun read(): HibiAppearance {
        val themeId = preferences.getString(THEME_KEY, null)
        val modeId = preferences.getString(MODE_KEY, null)
        return HibiAppearance(
            hibiThemes.firstOrNull { it.id == themeId } ?: TerraTheme,
            HibiDisplayMode.entries.firstOrNull { it.id == modeId } ?: HibiDisplayMode.SYSTEM,
        )
    }

    fun select(theme: HibiTheme) {
        preferences.edit().putString(THEME_KEY, theme.id).apply()
    }

    fun selectMode(mode: HibiDisplayMode) {
        preferences.edit().putString(MODE_KEY, mode.id).apply()
    }

    @Composable
    fun observe(): State<HibiAppearance> {
        val selected = remember(this) { mutableStateOf(read()) }
        DisposableEffect(this) {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == THEME_KEY || key == MODE_KEY || key == null) selected.value = read()
            }
            preferences.registerOnSharedPreferenceChangeListener(listener)
            selected.value = read()
            onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        return selected
    }

    private companion object {
        const val THEME_KEY = "theme"
        const val MODE_KEY = "display_mode"
    }
}

@Composable
internal fun hibiColors(): ShellColors = LocalHibiColors.current

@Composable
internal fun HibiThemeDialog(
    appearance: HibiAppearance, onSelectTheme: (HibiTheme) -> Unit, onSelectMode: (HibiDisplayMode) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = hibiColors()
    HibiDialog(hibiText("appearance.theme"), colors, onDismiss, dismissLabel = hibiText("common.done")) {
        BodyText(hibiText("appearance.device_only"), colors)
        HibiChoiceGroup(HibiDisplayMode.entries, appearance.mode, colors, title = hibiText("appearance.mode"),
            labelKey = { it.labelKey }, tag = { "hibi-mode-${it.id}" }, onSelect = onSelectMode)
        HibiChoiceGroup(hibiThemes, appearance.theme, colors, title = hibiText("appearance.palette"),
            labelKey = { it.labelKey }, tag = { "hibi-theme-${it.id}" }, onSelect = onSelectTheme)
    }
}

internal fun hibiTitleStyle(colors: ShellColors, align: TextAlign = TextAlign.Start, wordmark: Boolean = false) =
    TextStyle(color = colors.ink, fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold,
        fontSize = if (wordmark) 48.sp else 32.sp, lineHeight = if (wordmark) 54.sp else 38.sp, textAlign = align)

@Composable
internal fun HibiLanguageDialog(onDismiss: () -> Unit) {
    val manager = LocalContext.current.getSystemService(LocaleManager::class.java)
    val currentLanguage = manager.applicationLocales[0]?.language.orEmpty()
    val selected = HibiLanguageChoice.entries.firstOrNull { it.localeTag == currentLanguage } ?: HibiLanguageChoice.SYSTEM
    val colors = hibiColors()
    HibiDialog(hibiText("appearance.language"), colors, onDismiss, dismissLabel = hibiText("common.close")) {
        BodyText(hibiText("appearance.device_only"), colors)
        HibiChoiceGroup(HibiLanguageChoice.entries, selected, colors,
            labelKey = { it.labelKey }, tag = { "hibi-language-${it.id}" }) { choice ->
            if (currentLanguage != choice.localeTag) {
                onDismiss()
                manager.applicationLocales = LocaleList.forLanguageTags(choice.localeTag)
            }
        }
    }
}

@Composable
private fun <T> HibiChoiceGroup(
    options: List<T>, selected: T, colors: ShellColors, title: String? = null,
    labelKey: (T) -> String, tag: (T) -> String, onSelect: (T) -> Unit,
) {
    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title != null) BasicText(title, Modifier.semantics { heading() }, style = hibiControlText(colors.ink))
        options.forEach { option ->
            val checked = selected == option
            Row(
                Modifier.fillMaxWidth().testTag(tag(option))
                    .hibiButtonSurface(colors, selected = checked, role = Role.RadioButton, onClick = { onSelect(option) })
                    .padding(horizontal = hibiButtonInset, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(18.dp).border(2.dp, colors.detail, CircleShape), contentAlignment = Alignment.Center) {
                    if (checked) Box(Modifier.size(8.dp).background(colors.detail, CircleShape))
                }
                val labelStyle = hibiControlText(colors.ink)
                BasicText(hibiText(labelKey(option)), Modifier.weight(1f),
                    style = if (checked) labelStyle.copy(fontWeight = FontWeight.Bold) else labelStyle)
            }
        }
    }
}

private enum class HibiLanguageChoice(val id: String, val localeTag: String, val labelKey: String) {
    SYSTEM("system", "", "appearance.language_system"),
    ENGLISH("en", "en", "appearance.language_english"),
    ITALIAN("it", "it", "appearance.language_italian"),
}

@Composable
internal fun HibiDivider(colors: ShellColors, modifier: Modifier = Modifier) {
    Spacer(modifier.fillMaxWidth().height(1.dp).background(colors.line.copy(alpha = 0.45f)))
}

@Composable
internal fun HibiAccentRule(colors: ShellColors, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(2.dp)) {
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.line))
        Spacer(Modifier.width(32.dp).height(2.dp).background(colors.solid))
    }
}

@Composable
internal fun HibiStatus(
    text: String, colors: ShellColors, modifier: Modifier = Modifier, isError: Boolean = false, announce: Boolean = true,
) {
    val status = if (announce) modifier.semantics { liveRegion = LiveRegionMode.Polite } else modifier
    BasicText(text, status,
        TextStyle(color = if (isError) colors.danger else colors.muted, fontSize = 14.sp, lineHeight = 20.sp))
}

internal val LocalHibiDialogStyle = staticCompositionLocalOf { false }
private val hibiDialogShape = RoundedCornerShape(10.dp)
internal val hibiDialogControlShape = RoundedCornerShape(6.dp)

internal data class HibiDialogAction(
    val label: String, val tag: String? = null, val enabled: Boolean = true,
    val variant: HibiButtonVariant = HibiButtonVariant.Primary, val onClick: () -> Unit,
)

internal data class HibiDialogRefresh(
    val enabled: Boolean, val refreshing: Boolean, val showButton: Boolean = true, val onRefresh: () -> Unit,
)

@Composable
internal fun HibiDialog(
    title: String, colors: ShellColors, onDismiss: () -> Unit, context: String? = null,
    dismissLabel: String = hibiText("common.cancel"), dismissEnabled: Boolean = true, primaryAction: HibiDialogAction? = null,
    refresh: HibiDialogRefresh? = null, scrollKey: Any? = null, content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = { if (dismissEnabled) onDismiss() }) {
        HibiDialogSurface(title, colors, context, refresh, scrollKey) {
            content()
            if (refresh?.showButton == true) {
                HibiButton(hibiText("common.refresh"), colors, Modifier.testTag("hibi-dialog-refresh"),
                    variant = HibiButtonVariant.Quiet, enabled = refresh.enabled && !refresh.refreshing,
                    onClick = refresh.onRefresh)
            }
            HibiDialogActions(colors, dismissLabel, dismissEnabled, onDismiss, primaryAction)
        }
    }
}

@Composable
internal fun HibiDialogActions(
    colors: ShellColors, dismissLabel: String, dismissEnabled: Boolean, onDismiss: () -> Unit,
    primaryAction: HibiDialogAction?,
) {
    val dismiss: @Composable (Modifier) -> Unit = { modifier ->
        HibiButton(dismissLabel, colors, modifier.testTag("hibi-dialog-dismiss"),
            variant = HibiButtonVariant.Quiet, enabled = dismissEnabled, onClick = onDismiss)
    }
    if (primaryAction == null) {
        dismiss(Modifier)
        return
    }
    val confirm: @Composable (Modifier) -> Unit = { modifier ->
        val target = primaryAction.tag?.let { modifier.testTag(it) } ?: modifier
        HibiButton(primaryAction.label, colors, target, variant = primaryAction.variant,
            enabled = primaryAction.enabled, onClick = primaryAction.onClick)
    }
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val style = hibiControlText(colors.ink)
    val dismissWidth = with(density) {
        maxOf(hibiMinTouchTarget, textMeasurer.measure(dismissLabel, style, maxLines = 1).size.width.toDp() + hibiButtonInset * 2)
    }
    val confirmWidth = with(density) {
        maxOf(hibiMinTouchTarget, textMeasurer.measure(primaryAction.label, style, maxLines = 1).size.width.toDp() + hibiButtonInset * 2)
    }
    val gap = 8.dp
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val available = maxWidth - gap
        if (maxWidth >= 240.dp && density.fontScale <= 1.2f && available >= dismissWidth + confirmWidth) {
            val width = (available * 0.4f).coerceIn(dismissWidth, available - confirmWidth)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap),
                verticalAlignment = Alignment.CenterVertically) {
                dismiss(Modifier.width(width))
                confirm(Modifier.weight(1f))
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                confirm(Modifier)
                dismiss(Modifier)
            }
        }
    }
}

@Composable
internal fun HibiDialogSurface(
    title: String, colors: ShellColors, context: String? = null,
    refresh: HibiDialogRefresh? = null, scrollKey: Any? = null, content: @Composable ColumnScope.() -> Unit,
) {
    CompositionLocalProvider(LocalHibiDialogStyle provides true) {
        val scroll = key(scrollKey) { rememberScrollState() }
        val refreshActionLabel = if (refresh?.showButton == false) hibiText("common.refresh") else null
        val pull = if (refresh == null) Modifier else Modifier.hibiPullRefresh(
            enabled = refresh.enabled && !refresh.refreshing,
            atTop = { !scroll.canScrollBackward },
            onRefresh = refresh.onRefresh,
        )
        Column(
            Modifier.widthIn(max = 420.dp).fillMaxWidth()
                // Compose Dialog already reserves space for a custom shadow without changing hit bounds.
                .dropShadow(hibiDialogShape, Shadow(radius = 8.dp, offset = DpOffset(0.dp, 4.dp), alpha = 0.28f))
                .clip(hibiDialogShape).background(colors.canvas)
                .semantics { paneTitle = title }.then(pull).verticalScroll(scroll)
                .padding(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                BasicText(title, Modifier.semantics {
                    heading()
                    if (refreshActionLabel != null && refresh?.enabled == true && !refresh.refreshing) {
                        customActions = listOf(CustomAccessibilityAction(refreshActionLabel) { refresh.onRefresh(); true })
                    }
                }, hibiTitleStyle(colors).copy(fontSize = 28.sp, lineHeight = 34.sp))
                context?.let { BodyText(it, colors) }
            }
            HibiAccentRule(colors)
            if (refresh?.refreshing == true) HibiProgressIndicator(colors, hibiText("common.refreshing"))
            content()
        }
    }
}

@Composable
internal fun HibiField(
    label: String, tag: String, value: String, update: (String) -> Unit, colors: ShellColors,
    enabled: Boolean = true, validation: String? = null, multiline: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
    visualTransformation: VisualTransformation = VisualTransformation.None,
) {
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val inDialog = LocalHibiDialogStyle.current
    val shape = if (inDialog) hibiDialogControlShape else RoundedCornerShape(8.dp)
    Column {
        BasicText(label, Modifier.padding(bottom = 6.dp).clearAndSetSemantics { },
            TextStyle(color = colors.ink, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium))
        BasicTextField(
            value, update, enabled = enabled, singleLine = !multiline,
            minLines = if (multiline) 2 else 1, maxLines = if (multiline) 4 else 1,
            keyboardOptions = keyboardOptions, visualTransformation = visualTransformation,
            textStyle = TextStyle(color = colors.ink, fontSize = 16.sp, lineHeight = 22.sp),
            cursorBrush = SolidColor(colors.solid), interactionSource = interactions,
            modifier = Modifier.fillMaxWidth().heightIn(min = hibiMinTouchTarget)
                .then(if (inDialog) Modifier else Modifier.clip(shape))
                .background(if (enabled) colors.paper else colors.tint, shape)
                .border(if (focused) 2.dp else 1.dp,
                    if (validation != null) colors.danger else if (focused) colors.detail else colors.line, shape)
                .testTag(tag).semantics {
                    contentDescription = label
                    if (validation != null) error(validation)
                },
            decorationBox = { innerField -> Box(Modifier.padding(12.dp)) { innerField() } },
        )
        validation?.let { HibiStatus(it, colors, Modifier.padding(top = 4.dp), isError = true) }
    }
}
