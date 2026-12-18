package com.setholson.ereader.ui

import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.designVerticalPxToSp
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs

internal const val WHEEL_CLICK_WINDOW_MS = 360L
internal const val WHEEL_TRIPLE_CLICK_WINDOW_MS = 300L

internal fun isWheelButtonKey(keyCode: Int): Boolean =
    keyCode == LIGHT_KEYCODE_ROTARY_BUTTON_PRESS

internal object WheelModeSession {
    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()

    val isActive: Boolean
        get() = _active.value

    @Volatile
    var inverted: Boolean = false

    fun set(enabled: Boolean) {
        _active.value = enabled
    }

    fun toggle(): Boolean {
        val next = !_active.value
        _active.value = next
        return next
    }
}

enum class WheelSensitivity(
    val stepDp: Float,
    val label: String,
    val shortLabel: String,
) {
    ULTRA_FINE(8f, "Ultra-Fine", "1 · Fine+"),
    FINE(12f, "Fine", "2 · Fine"),
    BALANCED(16f, "Balanced", "3 · Med"),
    FAST(24f, "Fast", "4 · Fast"),
    TURBO(36f, "Turbo", "5 · Turbo");

    fun next(): WheelSensitivity = entries[(ordinal + 1) % entries.size]

    companion object {
        fun fromName(raw: String?): WheelSensitivity =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: BALANCED
    }
}

sealed interface WheelPressDecision {
    data class ScheduleSingle(val pressedAtMs: Long) : WheelPressDecision
    data class ScheduleDouble(val pressedAtMs: Long) : WheelPressDecision
    data object TriggerDoubleNow : WheelPressDecision
    data object TriggerTripleNow : WheelPressDecision
}

/**
 * Deterministic multi-click classifier for the Light Phone III hardware wheel button.
 * By default ([enableTripleClick] = false), a 2nd press fires [WheelPressDecision.TriggerDoubleNow] immediately.
 */
internal class WheelMultiClickClassifier(
    private val clickWindowMs: Long = WHEEL_CLICK_WINDOW_MS,
    private val tripleWindowMs: Long = WHEEL_TRIPLE_CLICK_WINDOW_MS,
    private val enableTripleClick: Boolean = false,
) {
    private var pendingCount: Int = 0
    private var lastPressAtMs: Long = 0L

    fun onPress(nowMs: Long): WheelPressDecision {
        val elapsed = nowMs - lastPressAtMs
        return when {
            pendingCount == 1 && elapsed in 0L..clickWindowMs -> {
                if (enableTripleClick) {
                    pendingCount = 2
                    lastPressAtMs = nowMs
                    WheelPressDecision.ScheduleDouble(nowMs)
                } else {
                    pendingCount = 0
                    lastPressAtMs = 0L
                    WheelPressDecision.TriggerDoubleNow
                }
            }
            enableTripleClick && pendingCount == 2 && elapsed in 0L..tripleWindowMs -> {
                pendingCount = 0
                lastPressAtMs = 0L
                WheelPressDecision.TriggerTripleNow
            }
            else -> {
                pendingCount = 1
                lastPressAtMs = nowMs
                WheelPressDecision.ScheduleSingle(nowMs)
            }
        }
    }

    fun commitPending(scheduledAtMs: Long, expectedCount: Int): Boolean {
        if (pendingCount == expectedCount && lastPressAtMs == scheduledAtMs) {
            pendingCount = 0
            lastPressAtMs = 0L
            return true
        }
        return false
    }

    fun reset() {
        pendingCount = 0
        lastPressAtMs = 0L
    }
}

/**
 * Reusable hardware key bridge for Light Phone III screens.
 * Leaves wheel turns (317/318) completely free for LightOS brightness whenever [captureTurns] is false,
 * while always consuming wheel button press (319) so LightOS never toggles the flashlight in-app.
 */
internal class WheelHardwareBridge {
    val keyEvents = MutableSharedFlow<Int>(extraBufferCapacity = 64)

    @Volatile
    var captureTurns: Boolean = false

    @Volatile
    var captureClicks: Boolean = true

    fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        return when (keyCode) {
            LIGHT_KEYCODE_ROTARY_TURN_UP,
            LIGHT_KEYCODE_ROTARY_TURN_DOWN -> {
                if (!captureTurns) return false
                keyEvents.tryEmit(keyCode)
                true
            }
            LIGHT_KEYCODE_ROTARY_BUTTON_PRESS -> {
                if (captureClicks && event.repeatCount == 0) {
                    keyEvents.tryEmit(keyCode)
                }
                true
            }
            else -> false
        }
    }

    fun onKeyMultiple(keyCode: Int, repeatCount: Int): Boolean {
        return when (keyCode) {
            LIGHT_KEYCODE_ROTARY_TURN_UP,
            LIGHT_KEYCODE_ROTARY_TURN_DOWN -> {
                if (!captureTurns) return false
                repeat(repeatCount.coerceIn(1, 4)) { keyEvents.tryEmit(keyCode) }
                true
            }
            LIGHT_KEYCODE_ROTARY_BUTTON_PRESS -> true
            else -> false
        }
    }

    fun onKeyUp(keyCode: Int): Boolean {
        return when (keyCode) {
            LIGHT_KEYCODE_ROTARY_TURN_UP,
            LIGHT_KEYCODE_ROTARY_TURN_DOWN -> captureTurns
            LIGHT_KEYCODE_ROTARY_BUTTON_PRESS -> true
            else -> false
        }
    }
}

@Composable
internal fun WheelGestureEffect(
    bridge: WheelHardwareBridge,
    onTurnUp: () -> Unit,
    onTurnDown: () -> Unit,
    onSingleClick: () -> Unit,
    onDoubleClick: () -> Unit,
    onTripleClick: () -> Unit = {},
    enableTripleClick: Boolean = false,
) {
    val latestUp by rememberUpdatedState(onTurnUp)
    val latestDown by rememberUpdatedState(onTurnDown)
    val latestSingle by rememberUpdatedState(onSingleClick)
    val latestDouble by rememberUpdatedState(onDoubleClick)
    val latestTriple by rememberUpdatedState(onTripleClick)
    val classifier = remember(enableTripleClick) {
        WheelMultiClickClassifier(enableTripleClick = enableTripleClick)
    }

    LaunchedEffect(bridge, classifier) {
        var pendingJob: Job? = null
        bridge.keyEvents.collect { code ->
            when (code) {
                LIGHT_KEYCODE_ROTARY_TURN_UP -> if (WheelModeSession.inverted) latestDown() else latestUp()
                LIGHT_KEYCODE_ROTARY_TURN_DOWN -> if (WheelModeSession.inverted) latestUp() else latestDown()
                LIGHT_KEYCODE_ROTARY_BUTTON_PRESS -> {
                    val nowMs = SystemClock.uptimeMillis()
                    when (val decision = classifier.onPress(nowMs)) {
                        is WheelPressDecision.ScheduleSingle -> {
                            pendingJob?.cancel()
                            pendingJob = launch {
                                delay(WHEEL_CLICK_WINDOW_MS)
                                if (classifier.commitPending(decision.pressedAtMs, 1)) {
                                    latestSingle()
                                }
                            }
                        }
                        is WheelPressDecision.ScheduleDouble -> {
                            pendingJob?.cancel()
                            pendingJob = launch {
                                delay(WHEEL_TRIPLE_CLICK_WINDOW_MS)
                                if (classifier.commitPending(decision.pressedAtMs, 2)) {
                                    latestDouble()
                                }
                            }
                        }
                        WheelPressDecision.TriggerDoubleNow -> {
                            pendingJob?.cancel()
                            pendingJob = null
                            latestDouble()
                        }
                        WheelPressDecision.TriggerTripleNow -> {
                            pendingJob?.cancel()
                            pendingJob = null
                            latestTriple()
                        }
                    }
                }
            }
        }
    }
}

internal data class WheelDialItem(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val trailing: String? = null,
)

@Composable
internal fun WheelModeScaffold(
    title: String,
    stepHint: String? = null,
    items: List<WheelDialItem>,
    selectedIndex: Int,
    onSelectIndex: (Int) -> Unit,
    onActivate: (WheelDialItem) -> Unit,
    onBack: () -> Unit,
    onExit: () -> Unit,
    emptyText: String = "No items available.",
    footerHint: String = "Turn: Move · Click: Open · 2×: Exit",
) {
    val colors = LightThemeTokens.colors
    val typography = LightThemeTokens.typography
    val pad = 1.25f.gridUnitsAsDp()
    val listState = rememberLazyListState()
    val safeIndex = if (items.isEmpty()) 0 else selectedIndex.coerceIn(0, items.lastIndex)

    LaunchedEffect(safeIndex, items.size) {
        if (items.isNotEmpty()) {
            val target = (safeIndex - 2).coerceAtLeast(0)
            listState.animateScrollToItem(target)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = pad, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stepHint ?: "WHEEL MODE",
                    style = typography.detail.copy(
                        fontSize = 14.5f.designVerticalPxToSp(),
                        color = colors.content.copy(alpha = 0.60f),
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = title,
                    style = typography.heading.copy(
                        fontSize = 26f.designVerticalPxToSp(),
                        lineHeight = 31f.designVerticalPxToSp(),
                        fontWeight = FontWeight.Medium,
                        color = colors.content,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .border(1.dp, colors.content.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                    .lightClickable(onClick = onExit)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(
                    text = "Exit",
                    style = typography.detail.copy(
                        fontSize = 16f.designVerticalPxToSp(),
                        color = colors.content,
                    ),
                )
            }
        }

        HorizontalDivider(color = colors.content.copy(alpha = 0.18f), thickness = 1.dp)

        if (items.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = pad),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = emptyText,
                    style = typography.detail.copy(
                        fontSize = 21f.designVerticalPxToSp(),
                        color = colors.content.copy(alpha = 0.65f),
                    ),
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = pad, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(items, key = { idx, item -> "${item.id}_$idx" }) { idx, item ->
                    val isSelected = idx == safeIndex
                    val dist = abs(idx - safeIndex)
                    val rowAlpha = when {
                        isSelected -> 1f
                        dist == 1 -> 0.86f
                        dist == 2 -> 0.64f
                        else -> 0.46f
                    }
                    val bg = if (isSelected) colors.content else colors.background
                    val fg = if (isSelected) colors.background else colors.content.copy(alpha = rowAlpha)
                    val subFg = if (isSelected) {
                        colors.background.copy(alpha = 0.78f)
                    } else {
                        colors.content.copy(alpha = rowAlpha * 0.72f)
                    }
                    val borderAlpha = if (isSelected) 1f else 0.22f * rowAlpha

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(bg, RoundedCornerShape(10.dp))
                            .border(
                                width = if (isSelected) 2.dp else 1.dp,
                                color = colors.content.copy(alpha = borderAlpha),
                                shape = RoundedCornerShape(10.dp),
                            )
                            .lightClickable {
                                onSelectIndex(idx)
                                onActivate(item)
                            }
                            .padding(horizontal = 16.dp, vertical = if (isSelected) 16.dp else 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.title,
                                style = typography.detail.copy(
                                    fontSize = (if (isSelected) 24.5f else 21.5f).designVerticalPxToSp(),
                                    lineHeight = (if (isSelected) 30f else 26.5f).designVerticalPxToSp(),
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = fg,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!item.subtitle.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = item.subtitle,
                                    style = typography.detail.copy(
                                        fontSize = 16.5f.designVerticalPxToSp(),
                                        lineHeight = 21f.designVerticalPxToSp(),
                                        color = subFg,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (!item.trailing.isNullOrBlank()) {
                            Text(
                                text = item.trailing,
                                style = typography.detail.copy(
                                    fontSize = (if (isSelected) 19f else 17f).designVerticalPxToSp(),
                                    fontWeight = if (isSelected) FontWeight.Medium else FontWeight.Normal,
                                    color = subFg,
                                ),
                                maxLines = 1,
                                modifier = Modifier.padding(start = 12.dp),
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = colors.content.copy(alpha = 0.16f), thickness = 1.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = pad, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = footerHint,
                style = typography.detail.copy(
                    fontSize = 14.5f.designVerticalPxToSp(),
                    color = colors.content.copy(alpha = 0.60f),
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "‹ Back",
                style = typography.detail.copy(
                    fontSize = 15.5f.designVerticalPxToSp(),
                    color = colors.content.copy(alpha = 0.78f),
                ),
                modifier = Modifier
                    .padding(start = 10.dp)
                    .lightClickable(onClick = onBack),
            )
        }
    }
}

@Composable
internal fun WheelValueDial(
    title: String,
    stepHint: String,
    valueText: String,
    subtitle: String? = null,
    prevLabel: String? = null,
    nextLabel: String? = null,
    onConfirm: () -> Unit,
    onBack: () -> Unit,
    onExit: () -> Unit,
) {
    val colors = LightThemeTokens.colors
    val typography = LightThemeTokens.typography
    val pad = 1.25f.gridUnitsAsDp()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = pad, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stepHint,
                    style = typography.detail.copy(
                        fontSize = 14.5f.designVerticalPxToSp(),
                        color = colors.content.copy(alpha = 0.60f),
                    ),
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = title,
                    style = typography.heading.copy(
                        fontSize = 26f.designVerticalPxToSp(),
                        fontWeight = FontWeight.Medium,
                        color = colors.content,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .border(1.dp, colors.content.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                    .lightClickable(onClick = onExit)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(
                    text = "Exit",
                    style = typography.detail.copy(
                        fontSize = 16f.designVerticalPxToSp(),
                        color = colors.content,
                    ),
                )
            }
        }

        HorizontalDivider(color = colors.content.copy(alpha = 0.18f), thickness = 1.dp)

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = pad),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = prevLabel.orEmpty(),
                style = typography.detail.copy(
                    fontSize = 22f.designVerticalPxToSp(),
                    color = colors.content.copy(alpha = 0.35f),
                ),
                modifier = Modifier.padding(bottom = 18.dp),
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.content, RoundedCornerShape(14.dp))
                    .lightClickable(onClick = onConfirm)
                    .padding(horizontal = 20.dp, vertical = 22.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = valueText,
                        style = typography.heading.copy(
                            fontSize = 36f.designVerticalPxToSp(),
                            lineHeight = 42f.designVerticalPxToSp(),
                            fontWeight = FontWeight.SemiBold,
                            color = colors.background,
                        ),
                        textAlign = TextAlign.Center,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = subtitle,
                            style = typography.detail.copy(
                                fontSize = 17.5f.designVerticalPxToSp(),
                                color = colors.background.copy(alpha = 0.78f),
                            ),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }

            Text(
                text = nextLabel.orEmpty(),
                style = typography.detail.copy(
                    fontSize = 22f.designVerticalPxToSp(),
                    color = colors.content.copy(alpha = 0.35f),
                ),
                modifier = Modifier.padding(top = 18.dp),
            )
        }

        HorizontalDivider(color = colors.content.copy(alpha = 0.16f), thickness = 1.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = pad, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Turn: Adjust · Click: Confirm · 2×: Exit",
                style = typography.detail.copy(
                    fontSize = 14.5f.designVerticalPxToSp(),
                    color = colors.content.copy(alpha = 0.60f),
                ),
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "‹ Back",
                style = typography.detail.copy(
                    fontSize = 15.5f.designVerticalPxToSp(),
                    color = colors.content.copy(alpha = 0.78f),
                ),
                modifier = Modifier
                    .padding(start = 10.dp)
                    .lightClickable(onClick = onBack),
            )
        }
    }
}
