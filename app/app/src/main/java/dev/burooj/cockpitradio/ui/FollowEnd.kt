package dev.burooj.cockpitradio.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.burooj.cockpitradio.R
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Whether a list follows its end: true until Burooj drags it, and again whenever a scroll ends at the end. The
 * conversation, Bot Chat (T-290) and the call's transcript (T-289) share it, so all three follow new lines only
 * while he is at the end, and leave what he is reading where it is.
 */
@Stable
internal class FollowEnd {
    var following by mutableStateOf(true)

    companion object {
        /** Kept through a configuration change, so a rotated screen still waits where Burooj was reading (T-294). */
        val Saver = Saver<FollowEnd, Boolean>({ it.following }, { FollowEnd().apply { following = it } })
    }
}

/**
 * Follows the end of [listState] whose last item is [lastIndex]: a drag stops following, a scroll that ends at the
 * end starts it again, and anything shrinking the list (the keyboard) lifts it only while following. Moving the
 * list when new items arrive stays with the caller, which knows what "new" means for it; it reads [FollowEnd.following].
 */
@Composable
internal fun rememberFollowEnd(listState: LazyListState, lastIndex: Int): FollowEnd {
    val follow = rememberSaveable(listState, saver = FollowEnd.Saver) { FollowEnd() }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { if (it is DragInteraction.Start) follow.following = false }
    }
    LaunchedEffect(listState) {
        // Each time a scroll ends (Burooj's or this list's own), follow again only if it ended at the end.
        snapshotFlow { listState.isScrollInProgress }.drop(1).collect { scrolling ->
            if (!scrolling) follow.following = !listState.canScrollForward
        }
    }
    // The keyboard (or anything else) shrinking the list lifts it only when Burooj is at the end; scrolled
    // up, what he is reading stays where it is.
    val last by rememberUpdatedState(lastIndex)
    LaunchedEffect(listState) {
        snapshotFlow { listState.layoutInfo.viewportSize.height }.drop(1).collect {
            if (follow.following && last >= 0) listState.scrollToEnd(last)
        }
    }
    return follow
}

/**
 * Jump to latest (gap slice 4, T3 Code's floating control): a 44 dp button that slides in while Burooj is away
 * from the end of [listState], and takes him back to [lastIndex] with a selection tick.
 */
@Composable
internal fun BoxScope.JumpToLatest(listState: LazyListState, follow: FollowEnd, lastIndex: Int, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val away by remember(listState, follow) { derivedStateOf { !follow.following && listState.canScrollForward } }
    AnimatedVisibility(
        visible = away,
        enter = slideInVertically(tween(JUMP_MS)) { it } + fadeIn(tween(JUMP_MS)),
        exit = slideOutVertically(tween(JUMP_MS)) { it } + fadeOut(tween(JUMP_MS)),
        modifier = modifier.align(Alignment.BottomCenter),
    ) {
        // A 48 dp target around the 44 dp button (review of #64).
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button) {
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    follow.following = true
                    scope.launch { if (lastIndex >= 0) listState.animateToEnd(lastIndex) }
                }
                .semantics { contentDescription = "Jump to latest" },
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = MaterialTheme.colorScheme.onSurface,
                shadowElevation = 3.dp,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.size(44.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_arrow_downward), contentDescription = null, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

/** T3 Code's jump-to-latest slides in over 240 ms. */
private const val JUMP_MS = 240

/** To the very end of the last item, which may be taller than the screen (a long reply streaming in). */
internal suspend fun LazyListState.scrollToEnd(lastIndex: Int) {
    scrollToItem(lastIndex)
    val info = layoutInfo
    val lastItem = info.visibleItemsInfo.lastOrNull() ?: return
    val overflow = lastItem.offset + lastItem.size - (info.viewportEndOffset - info.afterContentPadding)
    if (overflow > 0) scrollBy(overflow.toFloat())
}

/** Like [scrollToEnd], animated: the jump button's way back. */
internal suspend fun LazyListState.animateToEnd(lastIndex: Int) {
    // From far up, a short hop first, so the animation isn't a long blur of history.
    if (lastIndex - firstVisibleItemIndex > 12) scrollToItem(lastIndex - 6)
    animateScrollToItem(lastIndex)
    scrollToEnd(lastIndex)
}
