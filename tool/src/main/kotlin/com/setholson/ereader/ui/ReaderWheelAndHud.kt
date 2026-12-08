package com.setholson.ereader.ui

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.lightClickable

// Light Phone III hardware rotary wheel key codes (matching LightDeviceKeys in LightOS)
internal const val LIGHT_KEYCODE_ROTARY_TURN_UP = 317
internal const val LIGHT_KEYCODE_ROTARY_TURN_DOWN = 318
internal const val LIGHT_KEYCODE_ROTARY_BUTTON_PRESS = 319
internal const val WHEEL_DOUBLE_CLICK_WINDOW_MS = 320L

internal enum class EReaderWheelAction {
    NONE,
    NEXT_PAGE,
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
 * Resolves Light Phone III brightness-wheel key events into reader actions:
 * - Page-like modes (EPUB/TXT Pages, PDF Page view, PDF Text Pages): single-clicking the wheel
 *   (319) turns to the next page and double-clicking goes back to the previous page, while turning
 *   the wheel leaves LightOS screen brightness untouched.
 * - Continuous scroll modes (EPUB/TXT Scroll, PDF Text Scroll): turning the wheel (317/318)
 *   scrolls smoothly up/down, while pressing the wheel leaves LightOS flashlight/default untouched.
 */
internal fun resolveEReaderWheelAction(
    keyCode: Int,
    wheelEnabled: Boolean,
    isPagedLikeMode: Boolean,
    overlayBlocked: Boolean,
): EReaderWheelAction {
    if (!wheelEnabled || overlayBlocked) return EReaderWheelAction.NONE
    return if (isPagedLikeMode) {
        when (keyCode) {
            LIGHT_KEYCODE_ROTARY_BUTTON_PRESS -> EReaderWheelAction.NEXT_PAGE
            else -> EReaderWheelAction.NONE
        }
    } else {
        when (keyCode) {
            LIGHT_KEYCODE_ROTARY_TURN_UP -> EReaderWheelAction.SCROLL_UP
            LIGHT_KEYCODE_ROTARY_TURN_DOWN -> EReaderWheelAction.SCROLL_DOWN
            else -> EReaderWheelAction.NONE
        }
    }
}

internal data class FullScreenHudChipAction(
    val label: String,
    val highlighted: Boolean = false,
    val onClick: () -> Unit,
)

/**
 * Floating 1-tap Full-Screen Quick HUD that overlays top progress + battery and bottom
 * quick controls without reflowing underlying text or pages.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BoxScope.FullScreenQuickHud(
    title: String,
    progressSummary: String,
    isForeground: Boolean,
    actions: List<FullScreenHudChipAction>,
    onExitFullScreen: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LightThemeTokens.colors
    val battery = rememberBatteryStatus(isForeground = isForeground)
    val batteryLabel = battery?.let { if (it.isCharging) "${it.percent}%+" else "${it.percent}%" }

    // Top floating status bar
    Column(
        modifier = Modifier
            .align(Alignment.TopCenter)
            .fillMaxWidth()
            .background(colors.background.copy(alpha = 0.96f))
            .pointerInput(Unit) { detectTapGestures {} },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                LightText(
                    text = title,
                    variant = LightTextVariant.Detail,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val meta = if (batteryLabel != null) {
                    "$progressSummary • $batteryLabel"
                } else {
                    progressSummary
                }
                LightText(
                    text = meta,
                    variant = LightTextVariant.Detail,
                    lighten = true,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            HudPill(
                label = "Exit Full",
                highlighted = true,
                onClick = onExitFullScreen,
            )
        }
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
