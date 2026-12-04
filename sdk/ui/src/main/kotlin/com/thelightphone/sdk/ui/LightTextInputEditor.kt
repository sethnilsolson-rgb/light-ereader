package com.thelightphone.sdk.ui

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.thelightphone.lp3Keyboard.textentry.TextEntryAction
import com.thelightphone.lp3Keyboard.textentry.TextEntryMode
import com.thelightphone.lp3Keyboard.textentry.TextEntryPosition
import com.thelightphone.lp3Keyboard.textentry.TextEntryProtocol
import com.thelightphone.lp3Keyboard.textentry.TextEntryRequest
import com.thelightphone.lp3Keyboard.ui.*
import com.thelightphone.lp3Keyboard.ui.viewmodel.EnQwertyLp3KeyboardViewModel
import com.thelightphone.lp3Keyboard.ui.viewmodel.Lp3KeyboardViewModel
import com.thelightphone.lp3Keyboard.ui.viewmodel.Lp3RepeatableKeyboardCallback
import com.thelightphone.lp3Keyboard.ui.viewmodel.TextFieldKeyboardCallback
import com.thelightphone.lp3Keyboard.ui.viewmodel.defaultEmojis
import com.thelightphone.sdk.ContextLightVibrator
import com.thelightphone.sdk.ui.keyboard.LightEmbeddedLp3Keyboard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

private const val INPUT_UNDERLINE_THICKNESS_PX = 2f
private const val INPUT_UNDERLINE_GAP_GRID_UNITS = 0.35f
private const val PASSWORD_MASK_CHAR = '\u2022'

/**
 * Full-screen text entry. Opens the external keyboard app when there is one (see
 * [LocalExternalTextEntry]), showing the same title and buttons: its submit and bottom bar items
 * act as they would here, and back (or cancelling) goes back unless [showBackButton] is false.
 * Otherwise, or if a bottom bar item is a [LightBarButton.Icon] the keyboard app can't show, uses
 * the embedded LP3 keyboard.
 *
 * [autoCapitalize] capitalizes the start of each sentence, including the first character. A
 * [password] is never capitalized, is single line, shown as dots, and can't be selected or copied.
 */
@Composable
fun LightTextInputEditor(
    title: String,
    state: TextFieldState,
    onSubmit: (CharSequence) -> Unit,
    onBack: () -> Unit,
    keyboardOptionsFlow: StateFlow<KeyboardOptions>,
    modifier: Modifier = Modifier,
    submitLabel: String = "SUBMIT",
    submitIcon: LightIconConfiguration? = null,
    leftBottomBarItem: LightBottomBarItem? = null,
    rightBottomBarItem: LightBottomBarItem? = null,
    showBackButton: Boolean = true,
    singleLine: Boolean = false,
    autoCapitalize: Boolean = true,
    password: Boolean = false,
    editorKey: Any = remember { Any() },
) {
    val isSingleLine = singleLine || password
    val currentOnSubmit by rememberUpdatedState(onSubmit)
    val currentOnBack by rememberUpdatedState(onBack)
    val currentShowBackButton by rememberUpdatedState(showBackButton)
    val currentLeftItem by rememberUpdatedState(leftBottomBarItem)
    val currentRightItem by rememberUpdatedState(rightBottomBarItem)

    val externalTextEntry = LocalExternalTextEntry.current
    val context = LocalContext.current
    val externalRequest = lightTextEntryRequest(
        context, title, isSingleLine, showBackButton, submitLabel,
        submitIcon, leftBottomBarItem, rightBottomBarItem,
        autoCapitalize, password,
    )
    val currentExternalRequest by rememberUpdatedState(externalRequest)
    // go straight to the keyboard app unless we already know it isn't there (or can't show this
    // editor): building the embedded keyboard first would only delay it
    var mode by remember(editorKey, externalTextEntry) {
        mutableStateOf(
            if (externalTextEntry != null && externalTextEntry.isAvailable != false && externalRequest != null) {
                EditorMode.External
            } else {
                EditorMode.Embedded
            }
        )
    }
    LaunchedEffect(editorKey, externalTextEntry, mode) {
        if (mode != EditorMode.External || externalTextEntry == null) return@LaunchedEffect
        val request = currentExternalRequest ?: run {
            mode = EditorMode.Embedded
            return@LaunchedEffect
        }
        when (val result = externalTextEntry.enterText(state.text.toString(), request)) {
            is LightExternalTextEntry.Result.Saved -> {
                val text = if (isSingleLine) result.text.lines().joinToString(" ") else result.text
                state.setTextAndPlaceCursorAtEnd(text)
                mode = EditorMode.ExternalDone
                when (result.actionId) {
                    LightTextEntryActionIds.SUBMIT -> currentOnSubmit(state.text)
                    LightTextEntryActionIds.LEFT -> currentLeftItem?.onClick?.invoke()
                    LightTextEntryActionIds.RIGHT -> currentRightItem?.onClick?.invoke()
                }
            }
            LightExternalTextEntry.Result.Cancelled -> {
                mode = EditorMode.ExternalDone
                if (currentShowBackButton) currentOnBack()
            }
            LightExternalTextEntry.Result.Unavailable -> mode = EditorMode.Embedded
        }
    }

    when (mode) {
        // the keyboard app is opening or open over us
        EditorMode.External -> Surface { Box(modifier = modifier.fillMaxSize()) }

        // the caller stayed here after a keyboard app session (e.g. its submit is still loading,
        // or it rejected the text): show the text without a keyboard, and tap it to go back
        EditorMode.ExternalDone -> TextInputEditorLayout(
            title = title,
            state = state,
            onSubmit = onSubmit,
            onBack = onBack,
            input = EditorInput.ReopenExternal(onTap = { mode = EditorMode.External }),
            modifier = modifier,
            submitLabel = submitLabel,
            submitIcon = submitIcon,
            leftBottomBarItem = leftBottomBarItem,
            rightBottomBarItem = rightBottomBarItem,
            showBackButton = showBackButton,
            singleLine = isSingleLine,
            password = password,
        )

        EditorMode.Embedded -> EmbeddedTextInputEditor(
            title = title,
            state = state,
            onSubmit = onSubmit,
            onBack = onBack,
            keyboardOptionsFlow = keyboardOptionsFlow,
            modifier = modifier,
            submitLabel = submitLabel,
            submitIcon = submitIcon,
            leftBottomBarItem = leftBottomBarItem,
            rightBottomBarItem = rightBottomBarItem,
            showBackButton = showBackButton,
            singleLine = isSingleLine,
            autoCapitalize = autoCapitalize && !password,
            password = password,
            editorKey = editorKey,
        )
    }
}

private enum class EditorMode { External, ExternalDone, Embedded }

/** ids of the actions in a [lightTextEntryRequest], which the keyboard app reports the user finished with */
object LightTextEntryActionIds {
    const val SUBMIT = "submit"
    const val LEFT = "left"
    const val RIGHT = "right"
}

/**
 * the keyboard app's version of [LightTextInputEditor] with these options, or null if it can't
 * show it: a [LightBarButton.Icon] is a painter, which can't be handed to another app
 */
fun lightTextEntryRequest(
    context: Context,
    title: String,
    singleLine: Boolean,
    showBackButton: Boolean,
    submitLabel: String,
    submitIcon: LightIconConfiguration?,
    leftBottomBarItem: LightBottomBarItem?,
    rightBottomBarItem: LightBottomBarItem?,
    autoCapitalize: Boolean,
    password: Boolean,
): TextEntryRequest? {
    // the keyboard app reads the icon straight from this app's resources
    fun icon(icon: LightIconConfiguration) = TextEntryAction.Content.CustomIcon(
        Uri.Builder()
            .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
            .authority(context.packageName)
            .appendPath(icon.drawableResource.toString())
            .build()
    )

    fun action(id: String, position: TextEntryPosition, item: LightBottomBarItem): TextEntryAction? {
        val content = when (item) {
            is LightBarButton.Text -> TextEntryAction.Content.Text(item.text)
            is LightBarButton.LightIcon -> icon(item.icon)
            is LightBarButton.Icon -> return null
        }
        return TextEntryAction(id, position, content, item.contentDescription)
    }

    val actions = buildList {
        if (showBackButton) {
            add(
                TextEntryAction(
                    TextEntryProtocol.ACTION_ID_CANCEL,
                    TextEntryPosition.TopLeft,
                    icon(LightIcons.BACK),
                    LightIcons.BACK.name,
                )
            )
        }
        add(
            TextEntryAction(
                LightTextEntryActionIds.SUBMIT,
                TextEntryPosition.BottomCenter,
                submitIcon?.let(::icon) ?: TextEntryAction.Content.Text(submitLabel),
                submitLabel,
            )
        )
        leftBottomBarItem?.let { add(action(LightTextEntryActionIds.LEFT, TextEntryPosition.BottomLeft, it) ?: return null) }
        rightBottomBarItem?.let { add(action(LightTextEntryActionIds.RIGHT, TextEntryPosition.BottomRight, it) ?: return null) }
    }
    return TextEntryRequest(
        title = title,
        mode = if (singleLine || password) TextEntryMode.Simple else TextEntryMode.Multi,
        actions = actions,
        returnActionId = LightTextEntryActionIds.SUBMIT,
        options = buildMap {
            if (password) putAll(TextEntryRequest.PASSWORD_OPTIONS)
            put(TextEntryProtocol.OPTION_AUTO_CAPITALIZE, (autoCapitalize && !password).toString())
        },
    )
}

@Composable
private fun EmbeddedTextInputEditor(
    title: String,
    state: TextFieldState,
    onSubmit: (CharSequence) -> Unit,
    onBack: () -> Unit,
    keyboardOptionsFlow: StateFlow<KeyboardOptions>,
    modifier: Modifier,
    submitLabel: String,
    submitIcon: LightIconConfiguration?,
    leftBottomBarItem: LightBottomBarItem?,
    rightBottomBarItem: LightBottomBarItem?,
    showBackButton: Boolean,
    singleLine: Boolean,
    autoCapitalize: Boolean,
    password: Boolean,
    editorKey: Any,
) {
    val currentOnSubmit by rememberUpdatedState(onSubmit)
    val hapticsEnabled = LocalHapticsEnabled.current
    val context = LocalContext.current
    val currentOnHaptic by rememberUpdatedState {
        if (hapticsEnabled) ContextLightVibrator(context).click()
    }
    // the keyboard view model takes the callback, so the callback reaches it through this
    val capsTarget = remember { mutableStateOf<Lp3KeyboardViewModel<*>?>(null) }
    val keyboardCallback = remember(state, singleLine, autoCapitalize) {
        TextFieldKeyboardCallback(
            state = state,
            singleLine = singleLine,
            onReturn = { currentOnSubmit(state.text) },
            onHaptic = { currentOnHaptic() },
            onCapsModeChange = if (autoCapitalize) { caps -> capsTarget.value?.setCapsMode(caps) } else null,
        )
    }

    val keyboardViewModel: Lp3KeyboardViewModel<*> = viewModel<EnQwertyLp3KeyboardViewModel<*>>(
        key = "LightTextInputEditor-$editorKey",
        factory = factory(keyboardCallback, keyboardOptionsFlow),
    )
    capsTarget.value = keyboardViewModel
    // the callback updates caps as the user types; this covers the initial text and the user
    // moving the cursor by touching the text, which doesn't go through the callback
    LaunchedEffect(keyboardCallback) {
        snapshotFlow { state.selection to state.text.toString() }.collect { keyboardCallback.updateCapsMode() }
    }

    LightTextInputEditor(
        title,
        state,
        onSubmit,
        onBack,
        keyboardViewModel,
        modifier,
        submitLabel,
        submitIcon,
        leftBottomBarItem,
        rightBottomBarItem,
        showBackButton,
        singleLine,
        password,
    )
}

/**
 * Full-screen text entry matching LightOS `DisplayWithKeyboardPortrait`
 *
 * - Top bar with back button + title
 * - Remaining space shows a bottom-anchored scrollable body-sized editor (multi-line,
 *   growing upward from right above the keyboard like native LightOS tools) or bottom-anchored
 *   horizontally scrollable field (single-line)
 * - Embedded LP3 keyboard, and [LightBottomBar] below it
 *
 * A [password] is single line, shown as dots, and can't be selected or copied.
 */
@Composable
fun LightTextInputEditor(
    title: String,
    state: TextFieldState,
    onSubmit: (CharSequence) -> Unit,
    onBack: () -> Unit,
    viewModel: Lp3KeyboardViewModel<*>,
    modifier: Modifier = Modifier,
    submitLabel: String = "SUBMIT",
    submitIcon: LightIconConfiguration? = null,
    leftBottomBarItem: LightBottomBarItem? = null,
    rightBottomBarItem: LightBottomBarItem? = null,
    showBackButton: Boolean = true,
    singleLine: Boolean = false,
    password: Boolean = false,
) {
    TextInputEditorLayout(
        title = title,
        state = state,
        onSubmit = onSubmit,
        onBack = onBack,
        input = EditorInput.Embedded(viewModel),
        modifier = modifier,
        submitLabel = submitLabel,
        submitIcon = submitIcon,
        leftBottomBarItem = leftBottomBarItem,
        rightBottomBarItem = rightBottomBarItem,
        showBackButton = showBackButton,
        singleLine = singleLine || password,
        password = password,
    )
}

/** how [TextInputEditorLayout] takes input */
private sealed interface EditorInput {
    /** typing on the embedded LP3 keyboard, with a cursor the user can move by touching the text */
    class Embedded(val viewModel: Lp3KeyboardViewModel<*>) : EditorInput

    /** no keyboard: tapping the text calls [onTap], to reopen the keyboard app */
    class ReopenExternal(val onTap: () -> Unit) : EditorInput
}

@Composable
private fun TextInputEditorLayout(
    title: String,
    state: TextFieldState,
    onSubmit: (CharSequence) -> Unit,
    onBack: () -> Unit,
    input: EditorInput,
    modifier: Modifier,
    submitLabel: String,
    submitIcon: LightIconConfiguration?,
    leftBottomBarItem: LightBottomBarItem?,
    rightBottomBarItem: LightBottomBarItem?,
    showBackButton: Boolean,
    singleLine: Boolean,
    password: Boolean,
) {
    val colors = LightThemeTokens.colors
    val density = LocalDensity.current
    val inputStyle = lightInputTextStyle(singleLine = singleLine)
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val displayText = if (password) PASSWORD_MASK_CHAR.toString().repeat(state.text.length) else state.text.toString()

    Surface {
        Column(modifier = modifier.fillMaxSize()) {
            LightTopBar(
                leftButton = if (showBackButton) {
                    LightBarButton.LightIcon(
                        icon = LightIcons.BACK,
                        onClick = onBack,
                    )
                } else {
                    null
                },
                center = LightTopBarCenter.Text(title),
                modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
            )

            if (singleLine) {
                val hScrollState = rememberScrollState()
                var viewportWidthPx by remember { mutableIntStateOf(0) }

                LaunchedEffect(state.selection, displayText.length, textLayout, viewportWidthPx) {
                    val layout = textLayout ?: return@LaunchedEffect
                    if (viewportWidthPx <= 0) return@LaunchedEffect
                    val cursorPos = state.selection.min.coerceIn(0, layout.layoutInput.text.length)
                    val cursorX = layout.getCursorRect(cursorPos).left
                    val marginPx = with(density) { 24.dp.toPx() }
                    val visibleStart = hScrollState.value.toFloat()
                    val visibleEnd = visibleStart + viewportWidthPx
                    when {
                        cursorX + marginPx > visibleEnd -> {
                            val target = (cursorX + marginPx - viewportWidthPx).roundToInt()
                                .coerceIn(0, hScrollState.maxValue)
                            hScrollState.scrollTo(target)
                        }
                        cursorX - marginPx < visibleStart -> {
                            val target = (cursorX - marginPx).roundToInt()
                                .coerceIn(0, hScrollState.maxValue)
                            hScrollState.scrollTo(target)
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(
                            start = 1.5f.gridUnitsAsDp(),
                            end = 1.5f.gridUnitsAsDp(),
                            bottom = 18.dp,
                        ),
                    contentAlignment = Alignment.BottomStart,
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clipToBounds()
                                .onSizeChanged { viewportWidthPx = it.width },
                        ) {
                            val minWidthDp = with(density) { viewportWidthPx.toDp() }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(hScrollState)
                                    .then(
                                        when (input) {
                                            is EditorInput.ReopenExternal -> Modifier.lightClickable(onClick = input.onTap)
                                            is EditorInput.Embedded -> Modifier.pointerInput(Unit) {
                                                detectTapGestures { offset ->
                                                    textLayout?.let { layout ->
                                                        state.edit {
                                                            selection = TextRange(layout.getOffsetForPosition(offset))
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    )
                                    .padding(end = 6.dp),
                            ) {
                                BasicText(
                                    text = displayText,
                                    style = inputStyle,
                                    onTextLayout = { textLayout = it },
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Visible,
                                    modifier = Modifier
                                        .widthIn(min = minWidthDp)
                                        .then(if (password) Modifier.semantics { password() } else Modifier),
                                )
                                if (input is EditorInput.Embedded) textLayout?.let { layout ->
                                    val cursorPos = state.selection.min.coerceIn(0, layout.layoutInput.text.length)
                                    val rect = layout.getCursorRect(cursorPos)
                                    Box(
                                        modifier = Modifier
                                            .offset { IntOffset(rect.left.roundToInt(), rect.top.roundToInt()) }
                                            .width(2.dp)
                                            .height(with(density) { rect.height.toDp() })
                                            .background(colors.content),
                                    )
                                }
                            }
                        }
                        Spacer(
                            modifier = Modifier.height(
                                INPUT_UNDERLINE_GAP_GRID_UNITS.gridUnitsAsDp(),
                            ),
                        )
                        Spacer(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(INPUT_UNDERLINE_THICKNESS_PX.designVerticalPxToDp())
                                .background(colors.content.copy(alpha = 0.72f)),
                        )
                    }
                }
            } else {
                // Multi-line full-height scrollable writing area, bottom-anchored right above
                // the keyboard so text grows upward like native LightOS tools, then scrolls
                val vScrollState = rememberScrollState()
                var viewportHeightPx by remember { mutableIntStateOf(0) }
                var innerContainerHeightPx by remember { mutableIntStateOf(0) }
                val topPaddingPx = with(density) { 8.dp.toPx() }
                val bottomPaddingPx = with(density) { 14.dp.toPx() }

                LaunchedEffect(
                    state.selection,
                    displayText.length,
                    textLayout,
                    viewportHeightPx,
                    innerContainerHeightPx,
                    vScrollState.maxValue,
                ) {
                    val layout = textLayout ?: return@LaunchedEffect
                    if (viewportHeightPx <= 0) return@LaunchedEffect
                    val cursorPos = state.selection.min.coerceIn(0, layout.layoutInput.text.length)
                    val rect = layout.getCursorRect(cursorPos)
                    val topOffsetPx = (innerContainerHeightPx - layout.size.height).coerceAtLeast(0).toFloat()
                    val cursorTop = topPaddingPx + topOffsetPx + rect.top
                    val cursorBottom = topPaddingPx + topOffsetPx + rect.bottom
                    val visibleTop = vScrollState.value.toFloat()
                    val visibleBottom = visibleTop + viewportHeightPx
                    when {
                        cursorBottom + bottomPaddingPx > visibleBottom -> {
                            val target = (cursorBottom + bottomPaddingPx - viewportHeightPx).roundToInt()
                                .coerceIn(0, vScrollState.maxValue)
                            vScrollState.scrollTo(target)
                        }
                        cursorTop - topPaddingPx < visibleTop -> {
                            val target = (cursorTop - topPaddingPx).roundToInt()
                                .coerceIn(0, vScrollState.maxValue)
                            vScrollState.scrollTo(target)
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clipToBounds()
                        .onSizeChanged { viewportHeightPx = it.height },
                ) {
                    val minHeightDp = with(density) { viewportHeightPx.toDp() }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(vScrollState)
                            .padding(
                                start = 1.5f.gridUnitsAsDp(),
                                end = 1.5f.gridUnitsAsDp(),
                                top = 8.dp,
                                bottom = 14.dp,
                            ),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = (minHeightDp - 22.dp).coerceAtLeast(48.dp))
                                .onSizeChanged { innerContainerHeightPx = it.height }
                                .then(
                                    when (input) {
                                        is EditorInput.ReopenExternal -> Modifier.lightClickable(onClick = input.onTap)
                                        is EditorInput.Embedded -> Modifier.pointerInput(Unit) {
                                            detectTapGestures { offset ->
                                                textLayout?.let { layout ->
                                                    val topOffsetPx = (innerContainerHeightPx - layout.size.height)
                                                        .coerceAtLeast(0)
                                                        .toFloat()
                                                    val adjusted = Offset(
                                                        x = offset.x,
                                                        y = (offset.y - topOffsetPx).coerceAtLeast(0f),
                                                    )
                                                    state.edit {
                                                        selection = TextRange(layout.getOffsetForPosition(adjusted))
                                                    }
                                                }
                                            }
                                        }
                                    }
                                ),
                            contentAlignment = Alignment.BottomStart,
                        ) {
                            Box(modifier = Modifier.fillMaxWidth()) {
                                BasicText(
                                    text = displayText,
                                    style = inputStyle,
                                    onTextLayout = { textLayout = it },
                                    maxLines = Int.MAX_VALUE,
                                    softWrap = true,
                                    overflow = TextOverflow.Clip,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                if (input is EditorInput.Embedded) textLayout?.let { layout ->
                                    val cursorPos = state.selection.min.coerceIn(0, layout.layoutInput.text.length)
                                    val rect = layout.getCursorRect(cursorPos)
                                    Box(
                                        modifier = Modifier
                                            .offset { IntOffset(rect.left.roundToInt(), rect.top.roundToInt()) }
                                            .width(2.dp)
                                            .height(with(density) { rect.height.toDp() })
                                            .background(colors.content),
                                    )
                                }
                            }
                        }
                    }

                    // Subtle scrollbar thumb when multi-line text overflows the viewport
                    if (vScrollState.maxValue > 0 && viewportHeightPx > 0) {
                        val maxScroll = vScrollState.maxValue
                        val totalContentPx = viewportHeightPx + maxScroll
                        val trackInsetPx = with(density) { 8.dp.toPx() }
                        val trackHeightPx = (viewportHeightPx - trackInsetPx * 2f).coerceAtLeast(1f)
                        val thumbFraction = (viewportHeightPx.toFloat() / totalContentPx.toFloat()).coerceIn(0.15f, 0.85f)
                        val thumbHeightPx = (trackHeightPx * thumbFraction).coerceAtLeast(with(density) { 20.dp.toPx() })
                        val travelPx = (trackHeightPx - thumbHeightPx).coerceAtLeast(0f)
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(end = 4.dp)
                                .offset {
                                    val progress = if (maxScroll > 0) {
                                        vScrollState.value.toFloat() / maxScroll.toFloat()
                                    } else {
                                        0f
                                    }
                                    IntOffset(0, (trackInsetPx + travelPx * progress).roundToInt())
                                }
                                .width(2.5.dp)
                                .height(with(density) { thumbHeightPx.toDp() })
                                .background(colors.content.copy(alpha = 0.35f), RoundedCornerShape(2.dp)),
                        )
                    }
                }

                Spacer(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(0.5.dp)
                        .background(colors.content.copy(alpha = 0.16f)),
                )
            }

            val bottomBar = @Composable {
                val submitItem: LightBottomBarItem = when (submitIcon) {
                    null -> LightBarButton.Text(
                        text = submitLabel,
                        onClick = { onSubmit(state.text) },
                    )
                    else -> LightBarButton.LightIcon(
                        icon = submitIcon,
                        onClick = { onSubmit(state.text) },
                        contentDescription = submitLabel,
                    )
                }
                LightBottomBar(
                    items = if (leftBottomBarItem == null && rightBottomBarItem == null) {
                        listOf(submitItem)
                    } else {
                        listOf(leftBottomBarItem, submitItem, rightBottomBarItem)
                    },
                )
            }
            when (input) {
                is EditorInput.Embedded -> LightEmbeddedLp3Keyboard(
                    viewModel = input.viewModel,
                    additionalBottomHeight = 5f.gridUnitsAsDp(),
                    bottomBar = bottomBar,
                )
                is EditorInput.ReopenExternal -> bottomBar()
            }
        }
    }
}

private fun factory(
    callback: Lp3RepeatableKeyboardCallback,
    keyboardOptionsFlow: StateFlow<KeyboardOptions>,
): ViewModelProvider.Factory =
    object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return EnQwertyLp3KeyboardViewModel<Unit>(
                callback,
                keyboardOptionsFlow = keyboardOptionsFlow,
                optionsForLayout = {
                    val showCloseButton = !it.isRootLayout
                    LayoutOptions(showCloseButton)
                },
            ) as T
        }

    }

@Composable
private fun lightInputTextStyle(singleLine: Boolean): TextStyle {
    val colors = LightThemeTokens.colors
    val t = LightThemeTokens.typography
    val base = if (singleLine) t.subheading else t.paragraph
    return base
        .copy(
            color = colors.content,
        )
        .scaledForScreenHeight()
}

@Preview(widthDp = 1080 / 3, heightDp = 1240 / 3, showBackground = true)
@Composable
private fun PreviewLightTextInputEditorDark() {
    val state = rememberTextFieldState("hi")
    LightTheme(colors = LightThemeColors.Dark) {
        LightTextInputEditor(
            title = "Name",
            state = state,
            password = true,
            keyboardOptionsFlow = MutableStateFlow(defaultKeyboardOptions()),
            onSubmit = {},
            onBack = {},
        )
    }
}

fun defaultKeyboardOptions() = KeyboardOptions(
    defaultEmojis,
    displayReturn = true,
    displayVoice = false, // dictation not available in LP3 keyboard as of 0.0.19
    enableKeyAnimation = true,
    swipeEnabled = false
)
