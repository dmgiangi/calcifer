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
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HibiPullRefreshTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private var refreshes = 0
    private val surface get() = compose.onNodeWithTag("pull-surface")

    @Test fun longPullRefreshesOnceOnReleaseWithShortContent() {
        setScrollableSurface()
        surface.performTouchInput { pull(0.5f) }
        assertRefreshes(0)
        surface.performTouchInput { up() }
        assertRefreshes(1)
    }

    @Test fun shortPullDoesNotRefresh() {
        setScrollableSurface()
        surface.performTouchInput { pull(0.12f); up() }
        assertRefreshes(0)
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

    @Test fun cancelledLongPullDoesNotRefresh() {
        setScrollableSurface()
        surface.performTouchInput { pull(0.5f); cancel() }
        assertRefreshes(0)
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

    @Test fun refreshingIndicatorAnnouncesIndeterminateProgressPolitely() {
        compose.runOnIdle {
            compose.activity.setContent {
                Box(Modifier.windowInsetsPadding(WindowInsets.safeContent)) {
                    HibiRefreshIndicator(hibiColors())
                }
            }
        }
        compose.onNodeWithTag("hibi-refresh-indicator").assertIsDisplayed()
            .assertTextEquals("Refreshing…")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate))
    }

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
