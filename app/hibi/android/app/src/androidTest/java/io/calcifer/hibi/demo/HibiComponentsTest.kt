package io.calcifer.hibi.demo

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeContent
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HibiComponentsTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun themeTokensKeepActionAndTextContrastInBothSystemModes() {
        fun ratio(foreground: Color, background: Color): Float {
            val fg = foreground.luminance()
            val bg = background.luminance()
            return (maxOf(fg, bg) + 0.05f) / (minOf(fg, bg) + 0.05f)
        }
        assertEquals(
            listOf("terra", "forest", "sun", "mercury", "venus", "moon", "mars", "jupiter", "saturn", "uranus", "neptune"),
            hibiThemes.map(HibiTheme::id),
        )
        for (theme in hibiThemes) for (dark in listOf(false, true)) {
            val colors = theme.colors(dark)
            val text = listOf(colors.ink to colors.canvas, colors.muted to colors.canvas,
                colors.detail to colors.tint, colors.danger to colors.canvas,
                colors.onSolid to colors.solid, colors.onDanger to colors.danger)
            for ((foreground, background) in text) {
                assertTrue("${theme.id}, dark=$dark, $foreground on $background", ratio(foreground, background) >= 4.5f)
            }
            assertTrue("${theme.id}, dark=$dark: control outline", ratio(colors.line, colors.canvas) >= 3f)
            if (theme != TerraTheme && theme != ForestTheme) {
                val surfaces = mapOf("canvas" to colors.canvas, "paper" to colors.paper, "tint" to colors.tint)
                val labels = mapOf("ink" to colors.ink, "muted" to colors.muted,
                    "detail" to colors.detail, "danger" to colors.danger)
                for ((surface, background) in surfaces) {
                    for ((role, foreground) in labels) {
                        assertTrue("${theme.id}, dark=$dark: $role on $surface", ratio(foreground, background) >= 4.5f)
                    }
                    assertTrue("${theme.id}, dark=$dark: outline on $surface", ratio(colors.line, background) >= 3f)
                }
                assertTrue("${theme.id}, dark=$dark: danger must differ from primary action", colors.danger != colors.solid)
            }
        }
        assertTrue(ForestTheme.light.solid != ForestTheme.light.danger)
        assertTrue(ForestTheme.dark.solid != ForestTheme.dark.danger)
    }

    @Test fun sharedButtonHonorsDisabledAndSelectedStates() {
        var submissions = 0
        val selected = mutableStateOf(false)
        compose.runOnIdle {
            compose.activity.setContent {
                val colors = hibiColors()
                Column(Modifier.windowInsetsPadding(WindowInsets.safeContent)) {
                    HibiButton("Save", colors, Modifier.testTag("save"), variant = HibiButtonVariant.Primary,
                        enabled = selected.value) { submissions++ }
                    HibiButton("Esselunga", colors, Modifier.testTag("cart"), selected = selected.value) { selected.value = true }
                }
            }
        }
        val save = compose.onNodeWithTag("save").assertIsNotEnabled()
        save.performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(0, submissions) }
        compose.onNodeWithTag("cart").performClick().assertIsSelected()
        save.performClick()
        compose.runOnIdle { assertEquals(1, submissions) }
    }

    @Test fun sharedWheelAcceptsCustomChoicesAndCommands() {
        val expanded = mutableStateOf(false)
        val actions = mutableListOf<String>()
        val anchor = HibiWheelAnchor("Tools", "tools", HibiWheelPlacement.BottomStart) { drawCircle(it, 5f) }
        val choice = HibiWheelItem("color-picker", "Color picker", icon = { drawCircle(it, 5f) }) { actions += "choice" }
        val command = HibiWheelItem("configure", "Configure") { actions += "command" }
        val commands = HibiWheelCommands("Tool commands", listOf(command))
        compose.runOnIdle {
            compose.activity.setContent {
                BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeContent)) {
                    HibiWheel(anchor, hibiColors(), expanded.value, listOf(choice),
                        commands = commands, collapsedPrompt = "Choose tool",
                    ) { expanded.value = it }
                }
            }
        }
        val toggle = compose.onNodeWithTag("tools")
        toggle.assertTextEquals("Choose tool").performClick().assertTextEquals("Close")
        compose.onNodeWithTag("color-picker").assertIsDisplayed().performTouchInput { click(center) }
        toggle.assertTextEquals("Choose tool").performClick()
        compose.onNodeWithTag("configure").assertIsDisplayed().performTouchInput { click(center) }
        toggle.assertTextEquals("Choose tool")
        compose.runOnIdle { assertEquals(listOf("choice", "command"), actions) }
    }

    @Test fun labelledActionsShareTheirBottomRuleInAndOutOfDialogs() {
        lateinit var palette: ShellColors
        compose.runOnIdle {
            compose.activity.setContent {
                val colors = hibiColors()
                palette = colors
                Column(Modifier.windowInsetsPadding(WindowInsets.safeContent).background(colors.canvas).width(280.dp)) {
                    HibiButton("Retry", colors, Modifier.width(112.dp).testTag("retry"), variant = HibiButtonVariant.Quiet) { }
                    HibiButton("New space", colors, Modifier.width(160.dp).testTag("space")) { }
                    CompositionLocalProvider(LocalHibiDialogStyle provides true) {
                        HibiDialogActions(colors, "Cancel", true, {}, HibiDialogAction("Add item", "confirm") { })
                    }
                }
            }
        }
        for (tag in listOf("retry", "space", "hibi-dialog-dismiss")) {
            val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
            val x = pixels.width - 8
            assertEquals(palette.canvas, pixels[x, 2])
            assertEquals(palette.canvas, pixels[x, pixels.height / 2])
            assertEquals(palette.line, pixels[x, pixels.height - 1])
        }
        val primary = compose.onNodeWithTag("confirm").captureToImage().toPixelMap()
        val x = primary.width - 8
        assertEquals(palette.solid, primary[x, primary.height / 2])
        assertTrue(primary[x, primary.height - 1] != palette.solid)
    }

    @Test fun dialogActionsStackWhenNarrowOrTextIsLarge() {
        val width = mutableStateOf(280.dp)
        val fontScale = mutableStateOf(1f)
        val label = mutableStateOf("Add item")
        var confirmations = 0
        var cancellations = 0
        compose.runOnIdle {
            compose.activity.setContent {
                val density = LocalDensity.current.density
                CompositionLocalProvider(LocalDensity provides Density(density, fontScale.value), LocalHibiDialogStyle provides true) {
                    Box(Modifier.windowInsetsPadding(WindowInsets.safeContent).width(width.value)) {
                        HibiDialogActions(hibiColors(), "Cancel", true, { cancellations++ },
                            HibiDialogAction(label.value, "confirm") { confirmations++ })
                    }
                }
            }
        }
        val confirm = compose.onNodeWithTag("confirm").assertIsDisplayed()
        val cancel = compose.onNodeWithTag("hibi-dialog-dismiss").assertIsDisplayed()
        assertEquals(cancel.fetchSemanticsNode().boundsInRoot.center.y, confirm.fetchSemanticsNode().boundsInRoot.center.y, 1f)
        assertTrue(cancel.fetchSemanticsNode().boundsInRoot.right < confirm.fetchSemanticsNode().boundsInRoot.left)
        confirm.performClick()
        cancel.performClick()
        fun assertStacked() {
            val min = with(compose.density) { 48.dp.roundToPx() }.toFloat()
            val submitBounds = confirm.fetchSemanticsNode().boundsInRoot
            val cancelBounds = cancel.fetchSemanticsNode().boundsInRoot
            assertTrue(submitBounds.bottom < cancelBounds.top)
            assertTrue(submitBounds.height >= min && cancelBounds.height >= min)
        }
        compose.runOnIdle { width.value = 216.dp }
        assertStacked()
        compose.runOnIdle { width.value = 280.dp; fontScale.value = 1.6f }
        assertStacked()
        compose.runOnIdle {
            fontScale.value = 1f
            label.value = "Confirm and remove this cart and all its items"
        }
        assertStacked()
        compose.runOnIdle {
            assertEquals(1, confirmations)
            assertEquals(1, cancellations)
        }
    }

    @Test fun captureDialogLayoutAlternatives() {
        val mock = mutableStateOf(ModalMock.AddStacked)
        val screen = compose.activity.windowManager.maximumWindowMetrics.bounds
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        compose.runOnIdle { compose.activity.setContent { MockDialog(mock.value) } }
        ModalMock.entries.forEach { example ->
            compose.runOnIdle { mock.value = example }
            compose.onNode(hasText(example.title) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
                .assertIsDisplayed()
            val confirm = compose.onNodeWithTag("mock-confirm").performScrollTo().assertIsDisplayed()
            val cancel = compose.onNodeWithTag("mock-cancel").assertIsDisplayed()
            val confirmBounds = confirm.fetchSemanticsNode().boundsInRoot
            val cancelBounds = cancel.fetchSemanticsNode().boundsInRoot
            if (example.inline) assertEquals(cancelBounds.center.y, confirmBounds.center.y, 1f)
            else assertTrue(confirmBounds.bottom <= cancelBounds.top)
            device.waitForIdle(2_000)
            captureVerificationImage("mock-${example.name}", screen)
        }
    }
}

private enum class ModalMock(val addItem: Boolean, val inline: Boolean) {
    AddStacked(true, false), AddInline(true, true), LeaveStacked(false, false), LeaveInline(false, true);

    val title get() = if (addItem) "Add item" else "Leave space"
}

/** Synthetic preview only; neither layout writes data and the selected product layout is unchanged. */
@Composable
private fun MockDialog(example: ModalMock) {
    val colors = hibiColors()
    Column(Modifier.fillMaxSize().background(colors.canvas).windowInsetsPadding(WindowInsets.safeContent)
        .padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        BodyText("Coppia", colors)
        BasicText(if (example.addItem) "Shopping" else "Notes", style = hibiTitleStyle(colors))
    }
    Dialog(onDismissRequest = {}) {
        HibiDialogSurface(example.title, colors, context = if (example.addItem) null else "Space: Coppia") {
            if (example.addItem) {
                HibiButton("Cart: Esselunga", colors, expanded = false) { }
                HibiField("Item name", "mock-name", "Coffee", {}, colors)
                HibiField("Quantity (optional)", "mock-quantity", "2", {}, colors)
                HibiField("Note (optional)", "mock-note", "", {}, colors, multiline = true)
            } else {
                BodyText("You’ll lose access. If you’re the last member, outstanding invitations will stop working.", colors)
            }
            val variant = if (example.addItem) HibiButtonVariant.Primary else HibiButtonVariant.DangerPrimary
            val action = if (example.addItem) "Add item" else "Confirm leave"
            if (example.inline) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    HibiButton("Cancel", colors, Modifier.weight(2f).testTag("mock-cancel"), variant = HibiButtonVariant.Quiet) { }
                    HibiButton(action, colors, Modifier.weight(3f).testTag("mock-confirm"), variant = variant) { }
                }
            } else {
                HibiButton(action, colors, Modifier.testTag("mock-confirm"), variant = variant) { }
                HibiButton("Cancel", colors, Modifier.testTag("mock-cancel"), variant = HibiButtonVariant.Quiet) { }
            }
        }
    }
}
