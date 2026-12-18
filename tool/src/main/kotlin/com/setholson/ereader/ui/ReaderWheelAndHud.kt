package com.setholson.ereader.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.setholson.ereader.db.BookBookmarkEntity
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.designVerticalPxToSp
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlin.math.abs
import kotlin.math.exp

// Light Phone III hardware rotary wheel key codes (matching LightDeviceKeys in LightOS)
internal const val LIGHT_KEYCODE_ROTARY_TURN_UP = 317
internal const val LIGHT_KEYCODE_ROTARY_TURN_DOWN = 318
internal const val LIGHT_KEYCODE_ROTARY_BUTTON_PRESS = 319
internal const val WHEEL_DOUBLE_CLICK_WINDOW_MS = 320L

internal enum class EReaderWheelAction {
    NONE,
    NEXT_PAGE,
    BUTTON_UP,
    SCROLL_UP,
    SCROLL_DOWN,
}

internal enum class EReaderWheelClickDecision {
    SCHEDULE_NEXT_PAGE,
    TRIGGER_PREV_PAGE,
}

/**
 * Classifies rapid Light Phone III wheel button clicks in Page-like modes:
 * - First click schedules a forward page turn after [WHEEL_DOUBLE_CLICK_WINDOW_MS].
 * - A second click within [WHEEL_DOUBLE_CLICK_WINDOW_MS] cancels the pending forward turn
 *   and immediately turns back to the previous page.
 */
internal class EReaderWheelClickTracker(
    private val doubleClickWindowMs: Long = WHEEL_DOUBLE_CLICK_WINDOW_MS,
) {
    private var pendingFirstClickAtMs: Long? = null

    fun onPress(nowMs: Long): EReaderWheelClickDecision {
        val first = pendingFirstClickAtMs
        return if (first != null && (nowMs - first) in 0L..doubleClickWindowMs) {
            pendingFirstClickAtMs = null
            EReaderWheelClickDecision.TRIGGER_PREV_PAGE
        } else {
            pendingFirstClickAtMs = nowMs
            EReaderWheelClickDecision.SCHEDULE_NEXT_PAGE
        }
    }

    fun onSingleClickCommitted(scheduledAtMs: Long): Boolean {
        if (pendingFirstClickAtMs == scheduledAtMs) {
            pendingFirstClickAtMs = null
            return true
        }
        return false
    }

    fun reset() {
        pendingFirstClickAtMs = null
    }
}

/**
 * Mutable callback holder updated directly during each composition so hardware wheel clicks
 * always invoke the latest paginated state (avoiding Kotlin local function-reference equality
 * pitfalls with `rememberUpdatedState(::localFun)`).
 */
internal class EReaderWheelPageCallbacks {
    var goNext: () -> Unit = {}
    var goPrev: () -> Unit = {}
}

/**
 * Critically-damped 2nd-order spring scroll engine for the Light Phone III brightness wheel.
 *
 * Unlike a 1st-order exponential filter (which spikes velocity instantaneously on every rotary
 * tick and feels "bumpy"), a closed-form critically-damped spring (zeta = 1.0) guarantees C1
 * continuous velocity with zero overshoot:
 * - Slow, deliberate clicks advance a fine sub-line step (~14dp) for pinpoint alignment right
 *   above any line of text.
 * - Continuous spinning smoothly accelerates via a quadratic cadence ramp with zero bumping.
 * - Reversing direction cancels residual momentum immediately.
 */
internal class SmoothWheelScrollEngine(
    private val springFrequency: Float = 24f,
    private val settleEpsilonPx: Float = 0.4f,
    private val settleVelocityPxPerSec: Float = 8f,
) {
    var currentPx: Float = 0f
        private set
    var targetPx: Float = 0f
        private set
    var velocityPxPerSec: Float = 0f
        private set
    private var lastPulseAtMs: Long = 0L
    private var lastDirection: Int = 0
    private var spinStreak: Int = 0

    val isSettled: Boolean
        get() = abs(targetPx - currentPx) < settleEpsilonPx &&
            abs(velocityPxPerSec) < settleVelocityPxPerSec

    fun onPulse(
        direction: Int,
        nowMs: Long,
        actualScrollPx: Float,
        maxScrollPx: Float,
        baseStepPx: Float,
        isGliding: Boolean,
        maxLookaheadPx: Float = baseStepPx * 28f,
        accelerationEnabled: Boolean = true,
    ): Boolean {
        if (direction == 0 || maxScrollPx <= 0f || baseStepPx <= 0f) return false
        val clampedActual = actualScrollPx.coerceIn(0f, maxScrollPx)
        if (!isGliding) {
            currentPx = clampedActual
            targetPx = clampedActual
            velocityPxPerSec = 0f
        } else {
            targetPx = targetPx.coerceIn(0f, maxScrollPx)
            currentPx = currentPx.coerceIn(0f, maxScrollPx)
        }

        val pendingDelta = targetPx - currentPx
        val reversed = (direction > 0 && (pendingDelta < -settleEpsilonPx || velocityPxPerSec < -settleVelocityPxPerSec)) ||
            (direction < 0 && (pendingDelta > settleEpsilonPx || velocityPxPerSec > settleVelocityPxPerSec))
        if (reversed) {
            targetPx = currentPx
            velocityPxPerSec = 0f
            spinStreak = 0
        }

        val dtMs = if (lastPulseAtMs > 0L && lastDirection == direction && !reversed) {
            (nowMs - lastPulseAtMs).coerceAtLeast(0L)
        } else {
            Long.MAX_VALUE
        }

        if (dtMs < 240L && !reversed) {
            spinStreak = (spinStreak + 1).coerceAtMost(32)
        } else {
            spinStreak = 0
        }

        val speedMultiplier = if (!accelerationEnabled) {
            1.0f
        } else {
            val cadenceBoost = if (dtMs >= 160L) {
                1.0f
            } else {
                val t = ((160f - dtMs.toFloat()) / 140f).coerceIn(0f, 1f)
                1.0f + (t * t) * 2.0f
            }
            val cruiseBoost = if (spinStreak <= 3) {
                1.0f
            } else {
                val s = ((spinStreak - 3).toFloat() / 14f).coerceIn(0f, 1f)
                1.0f + (s * s) * 4.5f
            }
            (cadenceBoost * cruiseBoost).coerceAtMost(10.0f)
        }

        val effectiveLookahead = if (accelerationEnabled && spinStreak > 3) {
            val s = ((spinStreak - 3).toFloat() / 14f).coerceIn(0f, 1f)
            maxOf(maxLookaheadPx, baseStepPx * (28f + s * 96f))
        } else {
            maxLookaheadPx
        }

        val step = baseStepPx * speedMultiplier
        val rawTarget = targetPx + if (direction > 0) step else -step
        val lookaheadMin = (currentPx - effectiveLookahead).coerceAtLeast(0f)
        val lookaheadMax = (currentPx + effectiveLookahead).coerceAtMost(maxScrollPx)
        targetPx = rawTarget.coerceIn(lookaheadMin, lookaheadMax)

        lastPulseAtMs = nowMs
        lastDirection = direction
        return !isSettled
    }

    fun stepFrame(dtSec: Float, maxScrollPx: Float): Float {
        val clampedMax = maxScrollPx.coerceAtLeast(0f)
        targetPx = targetPx.coerceIn(0f, clampedMax)
        currentPx = currentPx.coerceIn(0f, clampedMax)
        val remaining = targetPx - currentPx
        if (abs(remaining) < settleEpsilonPx && abs(velocityPxPerSec) < settleVelocityPxPerSec) {
            currentPx = targetPx
            velocityPxPerSec = 0f
            return remaining
        }
        val safeDt = dtSec.coerceIn(0.001f, 0.05f)
        val displacement = currentPx - targetPx
        val decay = exp(-springFrequency * safeDt)
        val coeff = velocityPxPerSec + springFrequency * displacement
        val nextDisplacement = (displacement + coeff * safeDt) * decay
        val nextVelocity = (velocityPxPerSec - coeff * springFrequency * safeDt) * decay
        val next = (targetPx + nextDisplacement).coerceIn(0f, clampedMax)
        val delta = next - currentPx
        currentPx = next
        velocityPxPerSec = if (next <= 0f || next >= clampedMax) 0f else nextVelocity
        return delta
    }

    fun syncTo(actualScrollPx: Float) {
        currentPx = actualScrollPx
        targetPx = actualScrollPx
        velocityPxPerSec = 0f
        lastDirection = 0
        spinStreak = 0
    }

    fun reset() {
        currentPx = 0f
        targetPx = 0f
        velocityPxPerSec = 0f
        lastPulseAtMs = 0L
        lastDirection = 0
        spinStreak = 0
    }
}

/**
 * Matches a saved bookmark against the live E-Reader viewport so Normal and Full-Screen
 * bookmark indicators stay 100% synced even when chrome height changes `scrollState.maxValue`
 * or repaginates Paged mode.
 */
internal fun findMatchingEReaderBookmark(
    bookmarks: List<BookBookmarkEntity>,
    isPagedMode: Boolean,
    pagePermilleStart: Int,
    pagePermilleEnd: Int,
    isLastPage: Boolean,
    scrollPx: Int,
    maxScrollPx: Int,
    isFullScreen: Boolean,
    chromeDeltaPx: Int,
    proximityPermille: Int = BOOKMARK_PROXIMITY_PERMILLE,
): BookBookmarkEntity? {
    if (bookmarks.isEmpty()) return null
    if (isPagedMode) {
        val byRange = bookmarks.firstOrNull { bm ->
            if (isLastPage) {
                bm.scrollPermille in pagePermilleStart..1000
            } else {
                bm.scrollPermille in pagePermilleStart until pagePermilleEnd.coerceAtLeast(pagePermilleStart + 1)
            }
        }
        if (byRange != null) return byRange
        return bookmarks
            .filter { abs(it.scrollPermille - pagePermilleStart) <= proximityPermille }
            .minByOrNull { abs(it.scrollPermille - pagePermilleStart) }
    }

    if (maxScrollPx <= 0) {
        return bookmarks.firstOrNull()
    }
    val currentPermille = ((scrollPx.toLong() * 1000L) / maxScrollPx.toLong()).toInt().coerceIn(0, 1000)
    val direct = bookmarks
        .filter { abs(it.scrollPermille - currentPermille) <= proximityPermille }
        .minByOrNull { abs(it.scrollPermille - currentPermille) }
    if (direct != null) return direct

    val safeDelta = chromeDeltaPx.coerceAtLeast(0)
    if (safeDelta > 0) {
        if (isFullScreen) {
            val normalMax = maxScrollPx + safeDelta
            val normalEquiv = ((scrollPx.toLong() * 1000L) / normalMax.toLong()).toInt().coerceIn(0, 1000)
            val byNormal = bookmarks
                .filter { abs(it.scrollPermille - normalEquiv) <= proximityPermille }
                .minByOrNull { abs(it.scrollPermille - normalEquiv) }
            if (byNormal != null) return byNormal
            if (scrollPx >= maxScrollPx - 4) {
                val byBottomClamp = bookmarks
                    .filter { it.scrollPermille >= (normalEquiv - proximityPermille).coerceAtLeast(0) }
                    .minByOrNull { abs(it.scrollPermille - currentPermille) }
                if (byBottomClamp != null) return byBottomClamp
            }
        } else {
            val fullMax = maxScrollPx - safeDelta
            if (fullMax <= 0) {
                val bySingleScreen = bookmarks.firstOrNull { it.scrollPermille <= proximityPermille }
                if (bySingleScreen != null) return bySingleScreen
            } else {
                val fullEquiv = ((scrollPx.toLong() * 1000L) / fullMax.toLong()).toInt().coerceIn(0, 1000)
                val byFull = bookmarks
                    .filter { abs(it.scrollPermille - fullEquiv) <= proximityPermille }
                    .minByOrNull { abs(it.scrollPermille - fullEquiv) }
                if (byFull != null) return byFull
            }
        }
    }
    return null
}

/**
 * Resolves Light Phone III brightness-wheel key events into reader actions:
 * - Single-clicking the wheel (319) advances to the next page/chapter and double-clicking goes
 *   back to the previous page/chapter in BOTH paged and scroll modes (with no haptic feedback).
 * - Continuous scroll modes (EPUB/TXT Scroll, PDF Text Scroll): turning the wheel (317/318)
 *   scrolls smoothly up/down.
 * - Page-like modes (EPUB/TXT Pages, PDF Page view, PDF Text Pages): turning the wheel leaves
 *   LightOS screen brightness untouched.
 */
internal fun resolveEReaderWheelAction(
    keyCode: Int,
    wheelEnabled: Boolean,
    isPagedLikeMode: Boolean,
    overlayBlocked: Boolean,
    wheelInverted: Boolean = false,
): EReaderWheelAction {
    if (!wheelEnabled || overlayBlocked) return EReaderWheelAction.NONE
    if (keyCode == LIGHT_KEYCODE_ROTARY_BUTTON_PRESS) {
        return EReaderWheelAction.NEXT_PAGE
    }
    return if (!isPagedLikeMode) {
        when (keyCode) {
            LIGHT_KEYCODE_ROTARY_TURN_UP ->
                if (wheelInverted) EReaderWheelAction.SCROLL_DOWN else EReaderWheelAction.SCROLL_UP
            LIGHT_KEYCODE_ROTARY_TURN_DOWN ->
                if (wheelInverted) EReaderWheelAction.SCROLL_UP else EReaderWheelAction.SCROLL_DOWN
            else -> EReaderWheelAction.NONE
        }
    } else {
        EReaderWheelAction.NONE
    }
}

internal data class FullScreenHudChipAction(
    val label: String,
    val highlighted: Boolean = false,
    val onClick: () -> Unit,
)

/**
 * Non-overlapping reader top bar with left-ergonomic controls:
 * - Left: Back icon (or `"Exit"` text in Full-Screen HUD) + Bookmark ribbon icon
 * - Center (`Modifier.weight(1f)`): Single-line or two-line ellipsized title that can NEVER
 *   overlap the left controls or right battery badge regardless of title length
 * - Right: Compact battery percentage badge (when available)
 */
@Composable
internal fun ReaderTopBar(
    title: String,
    bookmarkPainter: Painter,
    isBookmarked: Boolean,
    onToggleBookmark: () -> Unit,
    onLeftAction: () -> Unit,
    modifier: Modifier = Modifier,
    leftActionText: String? = null,
    subtitle: String? = null,
    isForeground: Boolean = true,
    bookmarkOnLeft: Boolean = true,
) {
    val barHeight = 3f.gridUnitsAsDp()
    val horizontalPadding = 1f.gridUnitsAsDp()
    val colors = LightThemeTokens.colors
    val typography = LightThemeTokens.typography
    val battery = rememberBatteryStatus(isForeground = isForeground)
    val badgeStyle = typography.detail.copy(
        fontSize = (typography.detail.fontSize.value * 0.88f).designVerticalPxToSp(),
        fontWeight = if ((battery?.percent ?: 100) <= 15) FontWeight.Medium else FontWeight.Normal,
        color = colors.content.copy(alpha = if ((battery?.percent ?: 100) <= 15) 1f else 0.72f),
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(barHeight)
            .padding(horizontal = horizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Left cluster: Back / Exit (+ optional Bookmark icon when bookmarkOnLeft = true)
        if (leftActionText != null) {
            Box(
                modifier = Modifier
                    .height(barHeight)
                    .lightClickable(onClick = onLeftAction)
                    .padding(end = 6.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                LightText(
                    text = leftActionText,
                    variant = LightTextVariant.Fine,
                    maxLines = 1,
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .height(barHeight)
                    .lightClickable(onClick = onLeftAction)
                    .padding(end = 4.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                LightIcon(
                    icon = LightIcons.BACK,
                    size = 2f,
                    contentDescription = "Back",
                )
            }
        }

        if (bookmarkOnLeft) {
            Box(
                modifier = Modifier
                    .height(barHeight)
                    .lightClickable(onClick = onToggleBookmark)
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = bookmarkPainter,
                    contentDescription = if (isBookmarked) "Bookmarked here" else "Bookmark this spot",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.size(2f.gridUnitsAsDp()),
                )
            }
        }

        // Center: Strictly bounded by weight(1f) so long titles ellipsize cleanly without overlap
        Box(
            modifier = Modifier
                .weight(1f)
                .height(barHeight)
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (subtitle != null) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    LightText(
                        text = title,
                        variant = LightTextVariant.Detail,
                        align = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    LightText(
                        text = subtitle,
                        variant = LightTextVariant.Detail,
                        lighten = true,
                        align = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                LightText(
                    text = title,
                    variant = LightTextVariant.Fine,
                    align = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // Right cluster: Battery badge + optional Bookmark icon when bookmarkOnLeft = false
        if (battery != null) {
            val badgeText = if (battery.isCharging) "${battery.percent}%+" else "${battery.percent}%"
            Box(
                modifier = Modifier
                    .height(barHeight)
                    .padding(start = 2.dp, end = if (!bookmarkOnLeft) 4.dp else 0.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Text(
                    text = badgeText,
                    style = badgeStyle,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        } else if (bookmarkOnLeft) {
            Spacer(modifier = Modifier.width(6.dp))
        }

        if (!bookmarkOnLeft) {
            Box(
                modifier = Modifier
                    .height(barHeight)
                    .lightClickable(onClick = onToggleBookmark)
                    .padding(start = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = bookmarkPainter,
                    contentDescription = if (isBookmarked) "Bookmarked here" else "Bookmark this spot",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.size(2f.gridUnitsAsDp()),
                )
            }
        }
    }
}

/**
 * Floating 1-tap Full-Screen Quick HUD that overlays the non-overlapping top bar
 * (Exit + Bookmark on left or right per user preference, bounded Title + Progress in center,
 * Battery on right) and quick controls on bottom without reflowing text.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BoxScope.FullScreenQuickHud(
    title: String,
    progressSummary: String,
    isForeground: Boolean,
    bookmarkPainter: Painter,
    isBookmarked: Boolean,
    onToggleBookmark: () -> Unit,
    actions: List<FullScreenHudChipAction>,
    onExitFullScreen: () -> Unit,
    onDismiss: () -> Unit,
    bookmarkOnLeft: Boolean = true,
) {
    val colors = LightThemeTokens.colors

    // Top floating bar — Exit + Bookmark (left or right), bounded title/progress in center, battery on right
    Column(
        modifier = Modifier
            .align(Alignment.TopCenter)
            .fillMaxWidth()
            .background(colors.background.copy(alpha = 0.97f))
            .pointerInput(Unit) { detectTapGestures {} },
    ) {
        ReaderTopBar(
            title = title,
            subtitle = progressSummary,
            leftActionText = "Exit",
            onLeftAction = onExitFullScreen,
            bookmarkPainter = bookmarkPainter,
            isBookmarked = isBookmarked,
            onToggleBookmark = onToggleBookmark,
            isForeground = isForeground,
            bookmarkOnLeft = bookmarkOnLeft,
        )
        HorizontalDivider(
            color = colors.content.copy(alpha = 0.28f),
            thickness = 1.dp,
        )
    }

    // Bottom floating controls bar
    Column(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .background(colors.background.copy(alpha = 0.96f))
            .pointerInput(Unit) { detectTapGestures {} },
    ) {
        HorizontalDivider(
            color = colors.content.copy(alpha = 0.28f),
            thickness = 1.dp,
        )
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            actions.forEach { action ->
                HudPill(
                    label = action.label,
                    highlighted = action.highlighted,
                    onClick = action.onClick,
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            LightText(
                text = "Tap text to hide • 2× tap exits full",
                variant = LightTextVariant.Detail,
                lighten = true,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(8.dp))
            LightText(
                text = "Hide",
                variant = LightTextVariant.Detail,
                modifier = Modifier
                    .lightClickable(onClick = onDismiss)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun HudPill(
    label: String,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    val content = LightThemeTokens.colors.content
    val bg = if (highlighted) content else LightThemeTokens.colors.background
    val fg = if (highlighted) LightThemeTokens.colors.background else content
    Box(
        modifier = Modifier
            .background(bg, RoundedCornerShape(4.dp))
            .border(
                width = 1.dp,
                color = content.copy(alpha = 0.65f),
                shape = RoundedCornerShape(4.dp),
            )
            .lightClickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        LightText(
            text = label,
            variant = LightTextVariant.Detail,
            color = fg,
        )
    }
}
