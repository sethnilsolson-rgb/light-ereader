package com.setholson.ereader.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.TextUnit
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.textentry.LightTextEditResult
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.designVerticalPxToSp

@Composable
internal fun noteScaledTextStyle(base: TextStyle, color: Color): TextStyle = base.copy(
    color = color,
    fontSize = base.fontSize.value.designVerticalPxToSp(),
    lineHeight = if (base.lineHeight == TextUnit.Unspecified) {
        TextUnit.Unspecified
    } else {
        base.lineHeight.value.designVerticalPxToSp()
    },
    letterSpacing = if (base.letterSpacing == TextUnit.Unspecified) {
        TextUnit.Unspecified
    } else {
        base.letterSpacing.value.designVerticalPxToSp()
    },
)

internal fun SimpleLightScreen<*>.editReaderNote(
    title: String,
    quotedExcerpt: String,
    initialText: String,
    onSave: (String) -> Unit,
    onBack: () -> Unit,
    onDelete: (() -> Unit)? = null,
) {
    val cleanQuote = quotedExcerpt.trim().replace(Regex("\\s+"), " ")
    val headerTitle = if (cleanQuote.isNotBlank()) {
        val shortQuote = if (cleanQuote.length > 26) "${cleanQuote.take(25)}…" else cleanQuote
        "$title · \"$shortQuote\""
    } else {
        title
    }
    val deleteButton = if (onDelete != null) {
        LightBarButton.Text(text = "Delete", onClick = {})
    } else {
        null
    }
    editText(
        title = headerTitle,
        text = initialText,
        singleLine = false,
        autoCapitalize = true,
        submitLabel = "Save",
        leftBottomBarItem = deleteButton,
    ) { result ->
        when (result) {
            is LightTextEditResult.Submitted -> onSave(result.text)
            is LightTextEditResult.BottomBarItem -> onDelete?.invoke()
            is LightTextEditResult.Cancelled -> onBack()
        }
    }
}
