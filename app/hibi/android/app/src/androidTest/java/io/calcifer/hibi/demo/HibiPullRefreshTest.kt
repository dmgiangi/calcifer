package io.calcifer.hibi.demo

import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeContent
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HibiPullRefreshTest {
    private var motionScale = 1f
    @get:Rule val compose = createAndroidComposeRule<MainActivity>(effectContext = object : MotionDurationScale {
        override val scaleFactor get() = motionScale
    })

    private var refreshes = 0
    private val surface get() = compose.onNodeWithTag("pull-surface")

    @Test fun longPullRefreshesOnceOnReleaseWithShortContent() {
        setScrollableSurface()
        surface.performTouchInput { pull(0.5f) }
        assertRefreshes(0)
        surface.performTouchInput { up() }
        assertRefreshes(1)
    }

    @Test fun shortPullClosesTheGapWithoutRefreshing() {
        setRevealSurface()
        val resting = topOf("pull-body")
        surface.performTouchInput { pull(0.12f) }
        assertTrue(topOf("pull-body") > resting)
        surface.performTouchInput { up() }
        assertRefreshes(0)
        assertEquals(resting, topOf("pull-body"), 0.5f)
    }

    @Test fun pullStartingAwayFromTopScrollsBackWithoutRefreshing() {
        val scroll = setScrollableSurface(initialOffset = 40.dp, contentHeight = 480.dp)
        surface.performTouchInput { pull(0.5f); up() }
        compose.runOnIdle { assertEquals(0, scroll.value) }
        assertRefreshes(0)
    }

    @Test fun disabledPullDoesNotRefresh() {
        setScrollableSurface(enabled = false)
        surface.performTouchInput { pull(0.5f); up() }
        assertRefreshes(0)
    }

    @Test fun cancelledLongPullClosesTheGapWithoutRefreshing() {
        setRevealSurface()
        val resting = topOf("pull-body")
        surface.performTouchInput { pull(0.5f) }
        compose.onNodeWithText("Release to refresh").assertIsDisplayed()
        surface.performTouchInput { cancel() }
        assertRefreshes(0)
        assertEquals(resting, topOf("pull-body"), 0.5f)
    }

    @Test fun emptyLazyListCanRefreshThroughParentModifier() {
        compose.runOnIdle {
            compose.activity.setContent {
                val scroll = rememberLazyListState()
                Box(viewport().hibiPullRefresh(true, { !scroll.canScrollBackward }) { refreshes++ }) {
                    LazyColumn(state = scroll, modifier = Modifier.fillMaxWidth().height(240.dp)) { }
                }
            }
        }
        surface.performTouchInput { pull(0.5f); up() }
        assertRefreshes(1)
    }

    @Test fun tapsAndLongPressesStillReachContent() {
        var taps = 0
        var longPresses = 0
        setScrollableSurface(onClick = { taps++ }, onLongClick = { longPresses++ })
        val target = compose.onNodeWithTag("pull-content")
        target.performTouchInput { click(center) }
        target.performTouchInput { longClick(center) }
        compose.runOnIdle {
            assertEquals(1, taps)
            assertEquals(1, longPresses)
            assertEquals(0, refreshes)
        }
    }

    @Test fun revealFollowsThePullAndThenReturnsTheBodyWithoutMovingTheHeader() {
        val (_, refreshing) = setRevealSurface()
        val resting = topOf("pull-body")
        val header = topOf("pull-header")
        val progress = compose.onNodeWithTag("hibi-refresh-indicator")
        val cue = compose.onNodeWithText("Release to refresh")

        surface.performTouchInput { pull(0.18f) }
        val partial = topOf("pull-body")
        assertTrue(partial > resting)
        assertEquals(header, topOf("pull-header"), 0.5f)
        cue.assertDoesNotExist()
        progress.assertDoesNotExist()

        surface.performTouchInput { repeat(4) { moveBy(Offset(0f, height * 0.09f)) } }
        val open = topOf("pull-body")
        assertTrue(open > partial)
        cue.assertIsDisplayed()
        assertRefreshes(0)
        surface.performTouchInput { up() }
        assertRefreshes(1)
        progress.assertIsDisplayed().assertTextEquals("Refreshing…")
        assertEquals(open, topOf("pull-body"), 1f)

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { refreshing.value = false }
            compose.mainClock.advanceTimeBy(112)
            val closing = topOf("pull-body")
            assertTrue("The gap should be closing: $resting < $closing < $open", closing > resting && closing < open)
            assertEquals(header, topOf("pull-header"), 0.5f)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        assertEquals(resting, topOf("pull-body"), 0.5f)
        progress.assertDoesNotExist()
    }

    @Test fun closingTheRevealRespectsDisabledAnimations() {
        compose.runOnIdle { motionScale = 0f }
        val (_, refreshing) = setRevealSurface()
        val resting = topOf("pull-body")
        surface.performTouchInput { pull(0.5f); up() }
        assertRefreshes(1)
        assertTrue(topOf("pull-body") > resting)

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { refreshing.value = false }
            compose.mainClock.advanceTimeBy(64)
            assertEquals(resting, topOf("pull-body"), 0.5f)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag("hibi-refresh-indicator").assertDoesNotExist()
    }

    @Test fun closingTheRevealDoesNotResetScrollingDuringRefresh() {
        val (scroll, refreshing) = setRevealSurface()
        surface.performTouchInput { pull(0.5f); up() }
        assertRefreshes(1)
        surface.performTouchInput {
            swipe(start = Offset(center.x, height * 0.8f), end = Offset(center.x, height * 0.4f))
        }
        val scrolled = compose.runOnIdle { scroll.value }
        assertTrue(scrolled > 0)
        compose.runOnIdle { refreshing.value = false }
        compose.onNodeWithTag("hibi-refresh-indicator").assertDoesNotExist()
        compose.runOnIdle { assertEquals(scrolled, scroll.value) }
    }

    @Test fun refreshingIndicatorAnnouncesIndeterminateProgressPolitely() {
        compose.runOnIdle {
            compose.activity.setContent {
                Box(Modifier.windowInsetsPadding(WindowInsets.safeContent)) {
                    HibiProgressIndicator(hibiColors(), "Refreshing…")
                }
            }
        }
        compose.onNodeWithTag("hibi-refresh-indicator").assertIsDisplayed()
            .assertTextEquals("Refreshing…")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate))
    }

    private fun setRevealSurface(): Pair<ScrollState, MutableState<Boolean>> {
        val scroll = ScrollState(0)
        val refreshing = mutableStateOf(false)
        compose.runOnIdle {
            compose.activity.setContent {
                val pull = remember { HibiPullState() }
                Column(viewport().hibiPullRefresh(!refreshing.value, { !scroll.canScrollBackward }, pull = pull) {
                    refreshes++
                    refreshing.value = true
                }) {
                    Spacer(Modifier.fillMaxWidth().height(20.dp).testTag("pull-header"))
                    HibiProgressReveal(pull, if (refreshing.value) HibiMessage("common.refreshing") else null,
                        hibiColors(), topGap = 4.dp)
                    Column(Modifier.weight(1f).fillMaxWidth().testTag("pull-body").verticalScroll(scroll)) {
                        Spacer(Modifier.fillMaxWidth().height(560.dp))
                    }
                }
            }
        }
        return scroll to refreshing
    }

    private fun topOf(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.top

    private fun setScrollableSurface(
        enabled: Boolean = true,
        initialOffset: Dp = 0.dp,
        contentHeight: Dp = 40.dp,
        onClick: () -> Unit = {},
        onLongClick: () -> Unit = {},
    ): ScrollState {
        val scroll = ScrollState(with(compose.density) { initialOffset.roundToPx() })
        compose.runOnIdle {
            compose.activity.setContent {
                Column(viewport().hibiPullRefresh(enabled, { !scroll.canScrollBackward }) { refreshes++ }
                    .verticalScroll(scroll)) {
                    Spacer(Modifier.fillMaxWidth().height(contentHeight).testTag("pull-content")
                        .combinedClickable(onLongClick = onLongClick, onClick = onClick))
                }
            }
        }
        return scroll
    }

    @Composable
    private fun viewport() = Modifier.windowInsetsPadding(WindowInsets.safeContent)
        .fillMaxWidth().height(240.dp).testTag("pull-surface")

    private fun TouchInjectionScope.pull(fraction: Float) {
        down(Offset(center.x, height * 0.2f))
        repeat(6) { moveBy(Offset(0f, height * fraction / 6)) }
    }

    private fun assertRefreshes(expected: Int) = compose.runOnIdle { assertEquals(expected, refreshes) }
}
