package com.setholson.ereader.ui

import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.setholson.ereader.data.CachedPdfTextBook
import com.setholson.ereader.data.PdfExtractionMode
import com.setholson.ereader.data.PdfTextExtractionResult
import com.setholson.ereader.data.ReaderRepository
import com.setholson.ereader.data.RenderedPdfPage
import com.setholson.ereader.db.BookBookmarkEntity
import com.setholson.ereader.db.BookNoteEntity
import com.setholson.ereader.db.ReaderDatabase
import com.setholson.ereader.model.BookFormat
import com.setholson.ereader.model.ReaderFontSize
import com.setholson.ereader.model.ReaderPageMode
import com.setholson.ereader.model.NarrativeBounds
import com.setholson.ereader.model.NarrativeProgressAnalyzer
import com.setholson.ereader.model.ReaderProgressMode
import com.setholson.ereader.model.TextBlock
import com.setholson.ereader.model.WordAnchor
import com.setholson.ereader.model.WordLookupResult
import com.setholson.ereader.model.WordNoteUtils
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.buildDatabase
import com.thelightphone.sdk.rememberKeyboardOptions
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val MIN_PDF_SCALE = 1.0f
private const val MAX_PDF_SCALE = 8.0f
private const val PDF_BRIEF_SCROLL_MEMORY_MS = 180_000L

private val INVERT_COLOR_FILTER = ColorFilter.colorMatrix(
    ColorMatrix(
        floatArrayOf(
            -1f, 0f, 0f, 0f, 255f,
            0f, -1f, 0f, 0f, 255f,
            0f, 0f, -1f, 0f, 255f,
            0f, 0f, 0f, 1f, 0f,
        )
    )
)

data class CrispPdfTile(
    val bitmap: Bitmap,
    val pageIndex: Int,
    val rotationDegrees: Int,
    val scale: Float,
    val offsetX: Float,
    val offsetY: Float,
)

class PdfReaderViewModel(
    private val bookId: String,
    private val bookTitle: String,
    private val explicitStartPage: Int?,
    private val explicitStartScrollPermille: Int?,
    private val preferTextMode: Boolean,
    private val repository: ReaderRepository,
) : LightViewModel<Unit>() {

    private val _pageIndex = MutableStateFlow(0)
    val pageIndex: StateFlow<Int> = _pageIndex.asStateFlow()

    private val _pageCount = MutableStateFlow(0)
    val pageCount: StateFlow<Int> = _pageCount.asStateFlow()

    private val _targetScrollPermille = MutableStateFlow(0)
    val targetScrollPermille: StateFlow<Int> = _targetScrollPermille.asStateFlow()

    private val _targetScrollPx = MutableStateFlow<Int?>(null)
    val targetScrollPx: StateFlow<Int?> = _targetScrollPx.asStateFlow()

    private val _scrollRequestToken = MutableStateFlow(0L)
    val scrollRequestToken: StateFlow<Long> = _scrollRequestToken.asStateFlow()

    private val _renderedPage = MutableStateFlow<RenderedPdfPage?>(null)
    val renderedPage: StateFlow<RenderedPdfPage?> = _renderedPage.asStateFlow()

    private val _crispTile = MutableStateFlow<CrispPdfTile?>(null)
    val crispTile: StateFlow<CrispPdfTile?> = _crispTile.asStateFlow()

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _errorText = MutableStateFlow<String?>(null)
    val errorText: StateFlow<String?> = _errorText.asStateFlow()

    private val _pageBookmarks = MutableStateFlow<List<BookBookmarkEntity>>(emptyList())
    val pageBookmarks: StateFlow<List<BookBookmarkEntity>> = _pageBookmarks.asStateFlow()

    private val _invertColors = MutableStateFlow(false)
    val invertColors: StateFlow<Boolean> = _invertColors.asStateFlow()

    private val _rotationDegrees = MutableStateFlow(0)
    val rotationDegrees: StateFlow<Int> = _rotationDegrees.asStateFlow()

    private val _progressMode = MutableStateFlow(ReaderProgressMode.BOOK)
    val progressMode: StateFlow<ReaderProgressMode> = _progressMode.asStateFlow()

    private val _excludeBackMatter = MutableStateFlow(true)
    val excludeBackMatter: StateFlow<Boolean> = _excludeBackMatter.asStateFlow()

    private val _bookPrimaryDictId = MutableStateFlow<String?>(null)
    val bookPrimaryDictId: StateFlow<String?> = _bookPrimaryDictId.asStateFlow()

    // Book / Text reading mode state
    private val _isTextMode = MutableStateFlow(false)
    val isTextMode: StateFlow<Boolean> = _isTextMode.asStateFlow()

    private val _isExtractingText = MutableStateFlow(false)
    val isExtractingText: StateFlow<Boolean> = _isExtractingText.asStateFlow()

    private val _extractionProgressText = MutableStateFlow<String?>(null)
    val extractionProgressText: StateFlow<String?> = _extractionProgressText.asStateFlow()

    private val _textNotice = MutableStateFlow<String?>(null)
    val textNotice: StateFlow<String?> = _textNotice.asStateFlow()

    private val _extractedBook = MutableStateFlow<CachedPdfTextBook?>(null)
    val extractedBook: StateFlow<CachedPdfTextBook?> = _extractedBook.asStateFlow()

    private val _inlinePageBitmap = MutableStateFlow<Bitmap?>(null)
    val inlinePageBitmap: StateFlow<Bitmap?> = _inlinePageBitmap.asStateFlow()

    private val _inlinePageIndex = MutableStateFlow(-1)
    val inlinePageIndex: StateFlow<Int> = _inlinePageIndex.asStateFlow()

    private val _inlinePageLoading = MutableStateFlow(false)
    val inlinePageLoading: StateFlow<Boolean> = _inlinePageLoading.asStateFlow()

    private val _extractionMode = MutableStateFlow(PdfExtractionMode.SMART_LAYOUT)
    val extractionMode: StateFlow<PdfExtractionMode> = _extractionMode.asStateFlow()

    private val _fontSize = MutableStateFlow(ReaderFontSize.REGULAR)
    val fontSize: StateFlow<ReaderFontSize> = _fontSize.asStateFlow()

    private val _pageMode = MutableStateFlow(ReaderPageMode.SCROLL)
    val pageMode: StateFlow<ReaderPageMode> = _pageMode.asStateFlow()

    private val _isFullScreen = MutableStateFlow(false)
    val isFullScreen: StateFlow<Boolean> = _isFullScreen.asStateFlow()

    private val _wheelControlsEnabled = MutableStateFlow(true)
    val wheelControlsEnabled: StateFlow<Boolean> = _wheelControlsEnabled.asStateFlow()

    private val _wheelSensitivity = MutableStateFlow(WheelSensitivity.BALANCED)
    val wheelSensitivity: StateFlow<WheelSensitivity> = _wheelSensitivity.asStateFlow()

    private val _wheelSpinAcceleration = MutableStateFlow(true)
    val wheelSpinAcceleration: StateFlow<Boolean> = _wheelSpinAcceleration.asStateFlow()

    private val _wheelInverted = MutableStateFlow(false)
    val wheelInverted: StateFlow<Boolean> = _wheelInverted.asStateFlow()

    private val _bookmarkOnLeft = MutableStateFlow(true)
    val bookmarkOnLeft: StateFlow<Boolean> = _bookmarkOnLeft.asStateFlow()

    private val _pageNotes = MutableStateFlow<List<BookNoteEntity>>(emptyList())
    val pageNotes: StateFlow<List<BookNoteEntity>> = _pageNotes.asStateFlow()

    private val _heldWord = MutableStateFlow<HeldWordContext?>(null)
    val heldWord: StateFlow<HeldWordContext?> = _heldWord.asStateFlow()

    private val _isSelectingNoteWords = MutableStateFlow(false)
    val isSelectingNoteWords: StateFlow<Boolean> = _isSelectingNoteWords.asStateFlow()

    private val _selectedWordAnchors = MutableStateFlow<List<WordAnchor>>(emptyList())
    val selectedWordAnchors: StateFlow<List<WordAnchor>> = _selectedWordAnchors.asStateFlow()

    private var noteSelectionScrollPermille: Int = 0

    private val _composingNote = MutableStateFlow<ComposingNoteState?>(null)
    val composingNote: StateFlow<ComposingNoteState?> = _composingNote.asStateFlow()

    private val _lookupEnabled = MutableStateFlow(false)
    val lookupEnabled: StateFlow<Boolean> = _lookupEnabled.asStateFlow()

    private val _isLookingUp = MutableStateFlow(false)
    val isLookingUp: StateFlow<Boolean> = _isLookingUp.asStateFlow()

    private val _lookupResult = MutableStateFlow<WordLookupResult?>(null)
    val lookupResult: StateFlow<WordLookupResult?> = _lookupResult.asStateFlow()

    private val recentScrollPositions = mutableMapOf<Int, Pair<Int, Long>>()
    private var liveScrollPermille: Int = 0
    private var liveScrollPx: Int? = null
    private var hasInitialized = false
    private var lastRenderedPageIndex = -1
    private var lastRenderedRotation = -1
    private var renderJob: Job? = null
    private var tileJob: Job? = null
    private var inlinePageJob: Job? = null
    private var bookmarkJob: Job? = null
    private var notesJob: Job? = null
    private var extractionJob: Job? = null
    private var extractionCancelled = AtomicBoolean(false)
    private var lookupJob: Job? = null
    private var scrollSaveJob: Job? = null

    private fun armReturnScrollRestore() {
        if (!_isTextMode.value) return
        val exactPx = liveScrollPx
        if (liveScrollPermille > 0 || (exactPx != null && exactPx > 0)) {
            _targetScrollPermille.value = liveScrollPermille
            _targetScrollPx.value = exactPx
            _scrollRequestToken.value = _scrollRequestToken.value + 1L
        }
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        viewModelScope.launch {
            _progressMode.value = repository.getProgressModeSync()
            _excludeBackMatter.value = repository.getExcludeBackMatterSync()
            _bookPrimaryDictId.value = repository.getBookPrimaryDictIdSync(bookId)
            _fontSize.value = repository.getFontSizeSync()
            _pageMode.value = repository.getPageModeSync()
            _lookupEnabled.value = repository.isAnyDictionaryReadySync()
            _wheelControlsEnabled.value = repository.getWheelControlsEnabledSync()
            _wheelSensitivity.value = repository.getWheelSensitivitySync()
            _wheelSpinAcceleration.value = repository.getWheelSpinAccelerationSync()
            _wheelInverted.value = repository.getWheelInvertedSync()
            _bookmarkOnLeft.value = repository.getBookmarkOnLeftSync()
        }
        if (!hasInitialized) {
            hasInitialized = true
            viewModelScope.launch {
                val autoInvert = repository.getPdfDarkInvertSync()
                _invertColors.value = autoInvert && LightThemeController.isDarkTheme
                _rotationDegrees.value = repository.getPdfRotationSync(bookId)
                val savedProg = repository.getProgressSync(bookId)
                val savedPage = savedProg?.currentPosition ?: 0
                val startPage = explicitStartPage ?: savedPage
                val startPermille = when {
                    explicitStartScrollPermille != null -> explicitStartScrollPermille.coerceIn(0, 1000)
                    explicitStartPage == null && savedProg != null -> savedProg.scrollIndex.coerceIn(0, 1000)
                    else -> 0
                }

                val savedMode = repository.getPdfExtractionModeSync(bookId)
                _extractionMode.value = savedMode
                val wantTextMode = preferTextMode ||
                    repository.getPdfTextModeSync(bookId) ||
                    (explicitStartScrollPermille != null && explicitStartScrollPermille > 0)
                if (wantTextMode) {
                    val cached = repository.getCachedPdfTextSync(bookId, savedMode)
                    if (cached != null) {
                        _extractedBook.value = cached
                        _isTextMode.value = true
                        _isLoading.value = false
                        openTextPage(
                            index = startPage,
                            book = cached,
                            explicitScrollPermille = startPermille,
                            rememberOutgoing = false,
                        )
                        return@launch
                    } else {
                        _pageIndex.value = startPage
                        liveScrollPermille = startPermille
                        liveScrollPx = null
                        _targetScrollPermille.value = startPermille
                        _targetScrollPx.value = null
                        _isLoading.value = false
                        enterTextMode(
                            forceReextract = true,
                            mode = savedMode,
                            targetScrollPermilleOverride = startPermille,
                        )
                        return@launch
                    }
                }
                openPage(startPage)
            }
        } else {
            armReturnScrollRestore()
        }
    }

    fun onTextScrollChanged(scrollPermille: Int, scrollPx: Int? = null) {
        val clamped = scrollPermille.coerceIn(0, 1000)
        liveScrollPermille = clamped
        liveScrollPx = scrollPx?.coerceAtLeast(0)
        scrollSaveJob?.cancel()
        scrollSaveJob = viewModelScope.launch {
            delay(900L)
            repository.updateScrollProgress(bookId, clamped)
        }
    }

    private fun observeBookmarksAndSaveProgress(safeIndex: Int, totalPages: Int, scrollPermille: Int) {
        viewModelScope.launch {
            repository.saveProgress(
                bookId = bookId,
                title = bookTitle,
                author = "$totalPages pages",
                format = BookFormat.PDF,
                positionIndex = safeIndex,
                totalPositions = totalPages,
                scrollIndex = scrollPermille.coerceIn(0, 1000),
            )
        }
        bookmarkJob?.cancel()
        bookmarkJob = viewModelScope.launch {
            repository.getBookmarksForPosition(bookId, safeIndex).collect { saved ->
                _pageBookmarks.value = saved
            }
        }
        notesJob?.cancel()
        notesJob = viewModelScope.launch {
            repository.getNotesForPosition(bookId, safeIndex).collect { saved ->
                _pageNotes.value = saved
            }
        }
    }

    private fun openTextPage(
        index: Int,
        book: CachedPdfTextBook,
        explicitScrollPermille: Int? = null,
        rememberOutgoing: Boolean = true,
    ) {
        val total = book.pageCount.coerceAtLeast(1)
        val safeIndex = index.coerceIn(0, total - 1)
        val now = System.currentTimeMillis()
        if (rememberOutgoing) {
            val prevIdx = _pageIndex.value
            if (prevIdx != safeIndex) {
                recentScrollPositions[prevIdx] = liveScrollPermille to now
            }
        }

        val resolvedPermille = when {
            explicitScrollPermille != null -> explicitScrollPermille.coerceIn(0, 1000)
            else -> {
                val recent = recentScrollPositions[safeIndex]
                if (recent != null && (now - recent.second) <= PDF_BRIEF_SCROLL_MEMORY_MS) {
                    recent.first.coerceIn(0, 1000)
                } else {
                    0
                }
            }
        }

        _pageIndex.value = safeIndex
        _pageCount.value = total
        liveScrollPermille = resolvedPermille
        liveScrollPx = null
        _targetScrollPermille.value = resolvedPermille
        _targetScrollPx.value = null
        _scrollRequestToken.value = _scrollRequestToken.value + 1L
        _errorText.value = null
        dismissLookup()
        cancelNoteWordSelection()
        loadInlineImageIfNeeded(safeIndex, book.pages.getOrNull(safeIndex))
        observeBookmarksAndSaveProgress(safeIndex, total, resolvedPermille)
    }

    private fun loadInlineImageIfNeeded(
        safeIndex: Int,
        page: com.setholson.ereader.data.CachedPdfTextPage?,
    ) {
        val needsInlineImage = page == null || page.blocks.isEmpty() || page.preferImageView
        inlinePageJob?.cancel()
        if (!needsInlineImage) {
            _inlinePageBitmap.value = null
            _inlinePageIndex.value = -1
            _inlinePageLoading.value = false
            return
        }
        if (_inlinePageIndex.value == safeIndex && _inlinePageBitmap.value != null) {
            _inlinePageLoading.value = false
            return
        }
        _inlinePageBitmap.value = null
        _inlinePageIndex.value = safeIndex
        _inlinePageLoading.value = true
        inlinePageJob = viewModelScope.launch {
            val res = repository.renderPdfPage(
                bookId = bookId,
                pageIndex = safeIndex,
                targetWidthPx = 1080,
                rotationDegrees = _rotationDegrees.value,
            )
            if (_pageIndex.value == safeIndex && _isTextMode.value) {
                _inlinePageLoading.value = false
                res.onSuccess { rendered ->
                    _inlinePageBitmap.value = rendered.bitmap
                    _inlinePageIndex.value = safeIndex
                }
            }
        }
    }

    fun openPage(
        index: Int,
        rotation: Int = _rotationDegrees.value,
        explicitScrollPermille: Int? = null,
    ) {
        val cached = _extractedBook.value
        if (_isTextMode.value && cached != null) {
            openTextPage(index, cached, explicitScrollPermille = explicitScrollPermille)
            return
        }

        renderJob?.cancel()
        tileJob?.cancel()
        _crispTile.value = null

        renderJob = viewModelScope.launch {
            _isLoading.value = true
            _errorText.value = null

            val result = repository.renderPdfPage(
                bookId = bookId,
                pageIndex = index,
                targetWidthPx = 1440,
                rotationDegrees = rotation,
            )
            _isLoading.value = false

            result.onSuccess { page ->
                val safeIndex = index.coerceIn(0, (page.pageCount - 1).coerceAtLeast(0))
                lastRenderedPageIndex = safeIndex
                lastRenderedRotation = page.rotationDegrees
                _renderedPage.value = page
                _pageIndex.value = safeIndex
                _pageCount.value = page.pageCount
                liveScrollPermille = 0
                liveScrollPx = null
                _targetScrollPermille.value = 0
                _targetScrollPx.value = null
                observeBookmarksAndSaveProgress(safeIndex, page.pageCount, 0)
            }.onFailure { err ->
                _errorText.value = err.message ?: "Unable to render PDF page."
            }
        }
    }

    fun enterTextMode(
        forceReextract: Boolean = false,
        mode: PdfExtractionMode = _extractionMode.value,
        targetScrollPermilleOverride: Int? = null,
    ) {
        _textNotice.value = null
        _extractionMode.value = mode
        val alreadyExtracted = _extractedBook.value
        val desiredPermille = targetScrollPermilleOverride ?: liveScrollPermille
        if (!forceReextract && alreadyExtracted != null && alreadyExtracted.modeName == mode.name) {
            _isTextMode.value = true
            viewModelScope.launch { repository.setPdfTextMode(bookId, true) }
            openTextPage(
                index = _pageIndex.value,
                book = alreadyExtracted,
                explicitScrollPermille = desiredPermille,
                rememberOutgoing = false,
            )
            return
        }

        if (_isExtractingText.value) return
        extractionJob?.cancel()
        val cancelFlag = AtomicBoolean(false)
        extractionCancelled = cancelFlag

        extractionJob = viewModelScope.launch {
            repository.setPdfExtractionMode(bookId, mode)
            _isExtractingText.value = true
            _extractionProgressText.value = "Reading PDF (${mode.shortLabel})..."

            val result = repository.extractOrLoadPdfText(
                bookId = bookId,
                mode = mode,
                forceReextract = forceReextract,
                onProgress = { cur, total ->
                    _extractionProgressText.value = "Page $cur / $total (${mode.shortLabel})"
                },
                isCancelled = { cancelFlag.get() },
            )

            _isExtractingText.value = false
            _extractionProgressText.value = null

            if (cancelFlag.get()) return@launch

            when (result) {
                is PdfTextExtractionResult.Success -> {
                    _extractedBook.value = result.book
                    _isTextMode.value = true
                    repository.setPdfTextMode(bookId, true)
                    openTextPage(
                        index = _pageIndex.value,
                        book = result.book,
                        explicitScrollPermille = desiredPermille,
                        rememberOutgoing = false,
                    )
                }
                PdfTextExtractionResult.Encrypted -> {
                    _textNotice.value =
                        "This PDF is encrypted, so its text cannot be extracted. You can still read it in Page view."
                    if (_renderedPage.value == null) openPage(_pageIndex.value)
                }
                PdfTextExtractionResult.NoTextFound -> {
                    _textNotice.value =
                        "No embedded text found (this looks like a scanned image PDF). You can still read it in Page view."
                    if (_renderedPage.value == null) openPage(_pageIndex.value)
                }
                is PdfTextExtractionResult.Error -> {
                    _textNotice.value = result.message
                    if (_renderedPage.value == null) openPage(_pageIndex.value)
                }
            }
        }
    }

    fun reextractWithMode(mode: PdfExtractionMode) {
        dismissLookup()
        enterTextMode(forceReextract = true, mode = mode, targetScrollPermilleOverride = 0)
    }

    fun cancelTextExtraction() {
        extractionCancelled.set(true)
        extractionJob?.cancel()
        _isExtractingText.value = false
        _extractionProgressText.value = null
        if (_renderedPage.value == null && !_isTextMode.value) {
            openPage(_pageIndex.value)
        }
    }

    fun exitTextMode() {
        dismissLookup()
        inlinePageJob?.cancel()
        _inlinePageBitmap.value = null
        _inlinePageIndex.value = -1
        _inlinePageLoading.value = false
        _isFullScreen.value = false
        _isTextMode.value = false
        viewModelScope.launch { repository.setPdfTextMode(bookId, false) }
        val targetPage = _pageIndex.value
        val needsRender = _renderedPage.value == null ||
            lastRenderedPageIndex != targetPage ||
            lastRenderedRotation != _rotationDegrees.value
        if (needsRender) {
            openPage(targetPage)
        }
    }

    fun dismissTextNotice() {
        _textNotice.value = null
    }

    fun rotateClockwise() {
        val next = (_rotationDegrees.value + 90) % 360
        _rotationDegrees.value = next
        viewModelScope.launch {
            repository.setPdfRotation(bookId, next)
        }
        if (!_isTextMode.value && _pageCount.value > 0) {
            openPage(_pageIndex.value, rotation = next)
        }
    }

    fun requestCrispTile(
        pageIndex: Int,
        rotationDegrees: Int,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        totalScale: Float,
        translateX: Float,
        translateY: Float,
        scaleKey: Float,
        offsetXKey: Float,
        offsetYKey: Float,
    ) {
        tileJob?.cancel()
        tileJob = viewModelScope.launch {
            delay(140L)
            val result = repository.renderPdfViewportTile(
                bookId = bookId,
                pageIndex = pageIndex,
                viewportWidthPx = viewportWidthPx,
                viewportHeightPx = viewportHeightPx,
                totalScale = totalScale,
                translateX = translateX,
                translateY = translateY,
                rotationDegrees = rotationDegrees,
            )
            result.onSuccess { bmp ->
                if (_pageIndex.value == pageIndex && _rotationDegrees.value == rotationDegrees && !_isTextMode.value) {
                    _crispTile.value = CrispPdfTile(
                        bitmap = bmp,
                        pageIndex = pageIndex,
                        rotationDegrees = rotationDegrees,
                        scale = scaleKey,
                        offsetX = offsetXKey,
                        offsetY = offsetYKey,
                    )
                }
            }
        }
    }

    fun clearCrispTile() {
        tileJob?.cancel()
        _crispTile.value = null
    }

    fun nextPage(landOnStart: Boolean = false) {
        val total = _pageCount.value
        if (total > 0 && _pageIndex.value < total - 1) {
            openPage(
                index = _pageIndex.value + 1,
                explicitScrollPermille = if (landOnStart) 0 else null,
            )
        }
    }

    fun previousPage(landOnEnd: Boolean = false) {
        if (_pageIndex.value > 0) {
            openPage(
                index = _pageIndex.value - 1,
                explicitScrollPermille = if (landOnEnd) 1000 else null,
            )
        }
    }

    fun jumpRelative(delta: Int) {
        val total = _pageCount.value
        if (total <= 0) return
        val target = (_pageIndex.value + delta).coerceIn(0, total - 1)
        openPage(target, explicitScrollPermille = 0)
    }

    fun toggleInvert() {
        _invertColors.value = !_invertColors.value
    }

    fun cycleFontSize(preservePermille: Int = liveScrollPermille) {
        val clamped = preservePermille.coerceIn(0, 1000)
        val next = _fontSize.value.next()
        _fontSize.value = next
        if (_pageMode.value == ReaderPageMode.SCROLL) {
            liveScrollPermille = clamped
            liveScrollPx = null
            _targetScrollPermille.value = clamped
            _targetScrollPx.value = null
            _scrollRequestToken.value = _scrollRequestToken.value + 1L
        }
        viewModelScope.launch {
            repository.setFontSize(next)
        }
    }

    fun togglePageMode(preservePermille: Int = liveScrollPermille) {
        val clamped = preservePermille.coerceIn(0, 1000)
        val next = _pageMode.value.toggle()
        _pageMode.value = next
        liveScrollPermille = clamped
        liveScrollPx = null
        _targetScrollPermille.value = clamped
        _targetScrollPx.value = null
        _scrollRequestToken.value = _scrollRequestToken.value + 1L
        viewModelScope.launch {
            repository.setPageMode(next)
        }
    }

    fun toggleFullScreen() {
        _isFullScreen.value = !_isFullScreen.value
    }

    fun toggleWheelControls() {
        val next = !_wheelControlsEnabled.value
        _wheelControlsEnabled.value = next
        viewModelScope.launch {
            repository.setWheelControlsEnabled(next)
        }
    }

    fun cycleWheelSensitivity() {
        val next = _wheelSensitivity.value.next()
        _wheelSensitivity.value = next
        viewModelScope.launch {
            repository.setWheelSensitivity(next)
        }
    }

    fun toggleWheelSpinAcceleration() {
        val next = !_wheelSpinAcceleration.value
        _wheelSpinAcceleration.value = next
        viewModelScope.launch {
            repository.setWheelSpinAcceleration(next)
        }
    }

    fun toggleWheelInverted() {
        val next = !_wheelInverted.value
        _wheelInverted.value = next
        viewModelScope.launch {
            repository.setWheelInverted(next)
        }
    }

    fun toggleProgressVisibility() {
        val next = when (_progressMode.value) {
            ReaderProgressMode.BOOK -> ReaderProgressMode.TIME_LEFT
            ReaderProgressMode.TIME_LEFT -> ReaderProgressMode.PAGES_LEFT
            ReaderProgressMode.PAGES_LEFT -> ReaderProgressMode.HIDDEN
            ReaderProgressMode.CHAPTER -> ReaderProgressMode.BOOK
            ReaderProgressMode.HIDDEN -> ReaderProgressMode.BOOK
        }
        _progressMode.value = next
        viewModelScope.launch {
            repository.setProgressMode(next)
        }
    }

    fun setBookPrimaryDictionary(dictId: String?) {
        _bookPrimaryDictId.value = dictId
        viewModelScope.launch {
            repository.setBookPrimaryDictId(bookId, dictId)
        }
    }

    fun findBookmarkNear(scrollPermille: Int): BookBookmarkEntity? =
        _pageBookmarks.value.minByOrNull { abs(it.scrollPermille - scrollPermille) }
            ?.takeIf { abs(it.scrollPermille - scrollPermille) <= BOOKMARK_PROXIMITY_PERMILLE }

    fun toggleBookmarkAt(
        scrollPermille: Int,
        visibleSnippet: String,
        existingMatch: BookBookmarkEntity? = null,
    ) {
        val total = _pageCount.value
        if (total <= 0) return
        val page = _pageIndex.value
        val effectivePermille = if (_isTextMode.value) scrollPermille.coerceIn(0, 1000) else 0
        val fallbackSnippet = if (_isTextMode.value) {
            _extractedBook.value?.pages?.getOrNull(page)?.blocks?.firstOrNull { !it.isHeading }?.text
                ?: _extractedBook.value?.pages?.getOrNull(page)?.blocks?.firstOrNull()?.text
                ?: "PDF Page ${page + 1}"
        } else {
            "PDF Page ${page + 1}"
        }
        val snippet = visibleSnippet.ifBlank { fallbackSnippet }
        val matching = existingMatch ?: findBookmarkNear(effectivePermille)

        viewModelScope.launch {
            repository.toggleScrollBookmark(
                bookId = bookId,
                bookTitle = bookTitle,
                format = BookFormat.PDF,
                positionIndex = page,
                chapterTitle = "Page ${page + 1} of $total",
                scrollPermille = effectivePermille,
                snippet = snippet,
                matchingBookmark = matching,
            )
        }
    }

    fun onWordLongPressed(
        paragraphIndex: Int,
        fullParagraphText: String,
        charIndexInParagraph: Int,
        scrollPermille: Int,
    ) {
        val anchor = WordNoteUtils.extractWordAnchor(fullParagraphText, paragraphIndex, charIndexInParagraph)
            ?: return
        val wordText = WordNoteUtils.extractWordText(fullParagraphText, anchor)
        if (wordText.isBlank()) return

        val existing = WordNoteUtils.findNotesForAnchor(_pageNotes.value, anchor)
        _heldWord.value = HeldWordContext(
            anchor = anchor,
            wordText = wordText,
            scrollPermille = scrollPermille.coerceIn(0, 1000),
            existingNotes = existing,
        )

        lookupJob?.cancel()
        if (_lookupEnabled.value) {
            lookupJob = viewModelScope.launch {
                _isLookingUp.value = true
                _lookupResult.value = null
                val res = repository.lookupWord(fullParagraphText, charIndexInParagraph, bookId = bookId)
                _isLookingUp.value = false
                _lookupResult.value = res
            }
        } else {
            _isLookingUp.value = false
            _lookupResult.value = null
        }
    }

    fun dismissLookup() {
        lookupJob?.cancel()
        _isLookingUp.value = false
        _lookupResult.value = null
        _heldWord.value = null
    }

    fun startNoteWordSelection() {
        val held = _heldWord.value ?: return
        dismissLookup()
        noteSelectionScrollPermille = held.scrollPermille
        _selectedWordAnchors.value = listOf(held.anchor)
        _isSelectingNoteWords.value = true
    }

    fun toggleNoteWordAt(paragraphIndex: Int, fullParagraphText: String, charIndexInParagraph: Int): Boolean {
        val anchor = WordNoteUtils.extractWordAnchor(fullParagraphText, paragraphIndex, charIndexInParagraph)
            ?: return false
        _selectedWordAnchors.value = WordNoteUtils.toggleWordAnchor(_selectedWordAnchors.value, anchor)
        return true
    }

    fun cancelNoteWordSelection() {
        _isSelectingNoteWords.value = false
        _selectedWordAnchors.value = emptyList()
    }

    fun finishNoteWordSelection() {
        val anchors = _selectedWordAnchors.value
        val textPage = _extractedBook.value?.pages?.getOrNull(_pageIndex.value) ?: return
        if (anchors.isEmpty()) return
        val quoted = WordNoteUtils.buildQuotedExcerpt(
            anchors = anchors,
            paragraphLookup = { idx -> textPage.blocks.getOrNull(idx)?.text },
        )
        _isSelectingNoteWords.value = false
        _selectedWordAnchors.value = emptyList()
        _composingNote.value = ComposingNoteState(
            existingNote = null,
            anchors = anchors,
            quotedExcerpt = quoted,
            scrollPermille = noteSelectionScrollPermille,
        )
    }

    fun openExistingNoteEditor(note: BookNoteEntity) {
        dismissLookup()
        _composingNote.value = ComposingNoteState(
            existingNote = note,
            anchors = WordNoteUtils.decodeAnchors(note.anchorsEncoded),
            quotedExcerpt = note.quotedText,
            scrollPermille = note.scrollPermille,
        )
    }

    fun saveComposingNote(rawText: String) {
        val composing = _composingNote.value ?: return
        val idx = _pageIndex.value
        val trimmed = rawText.trim()
        val now = System.currentTimeMillis()
        _composingNote.value = null
        armReturnScrollRestore()

        viewModelScope.launch {
            val existing = composing.existingNote
            if (existing != null) {
                repository.saveNote(
                    existing.copy(
                        noteText = trimmed,
                        updatedAt = now,
                    )
                )
            } else {
                repository.saveNote(
                    BookNoteEntity(
                        bookId = bookId,
                        bookTitle = bookTitle,
                        format = BookFormat.PDF.name,
                        positionIndex = idx,
                        chapterTitle = "Page ${idx + 1}",
                        anchorsEncoded = WordNoteUtils.encodeAnchors(composing.anchors),
                        quotedText = composing.quotedExcerpt,
                        noteText = trimmed,
                        scrollPermille = composing.scrollPermille.coerceIn(0, 1000),
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }
        }
    }

    fun deleteComposingNote() {
        val existing = _composingNote.value?.existingNote
        _composingNote.value = null
        armReturnScrollRestore()
        if (existing != null) {
            viewModelScope.launch { repository.deleteNote(existing) }
        }
    }

    fun dismissNoteComposer() {
        _composingNote.value = null
        armReturnScrollRestore()
    }
}

class PdfReaderScreen(
    sealedActivity: SealedLightActivity,
    private val bookId: String,
    private val bookTitle: String,
    private val initialPage: Int? = null,
    private val initialScrollPermille: Int? = null,
    private val preferTextMode: Boolean = false,
) : LightScreen<Unit, PdfReaderViewModel>(sealedActivity) {

    private val vibrator = sealedActivity.vibrator
    private val isForegroundFlow = MutableStateFlow(true)
    private val wheelActions = MutableSharedFlow<EReaderWheelAction>(extraBufferCapacity = 64)

    @Volatile
    private var wheelEnabledSnapshot = true

    @Volatile
    private var isPagedLikeModeSnapshot = true

    @Volatile
    private var wheelOverlayBlockedSnapshot = false

    @Volatile
    private var readerWheelMenuOpenSnapshot = false

    @Volatile
    private var wheelInvertedSnapshot = false

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (readerWheelMenuOpenSnapshot) {
            when (keyCode) {
                LIGHT_KEYCODE_ROTARY_TURN_UP -> {
                    wheelActions.tryEmit(
                        if (wheelInvertedSnapshot) EReaderWheelAction.SCROLL_DOWN else EReaderWheelAction.SCROLL_UP
                    )
                    return true
                }
                LIGHT_KEYCODE_ROTARY_TURN_DOWN -> {
                    wheelActions.tryEmit(
                        if (wheelInvertedSnapshot) EReaderWheelAction.SCROLL_UP else EReaderWheelAction.SCROLL_DOWN
                    )
                    return true
                }
                LIGHT_KEYCODE_ROTARY_BUTTON_PRESS -> {
                    if (event.repeatCount == 0) wheelActions.tryEmit(EReaderWheelAction.NEXT_PAGE)
                    return true
                }
            }
        }
        if (keyCode == LIGHT_KEYCODE_ROTARY_BUTTON_PRESS) {
            if (!wheelOverlayBlockedSnapshot && event.repeatCount == 0) {
                wheelActions.tryEmit(EReaderWheelAction.NEXT_PAGE)
            }
            return true
        }
        val action = resolveEReaderWheelAction(
            keyCode = keyCode,
            wheelEnabled = wheelEnabledSnapshot,
            isPagedLikeMode = isPagedLikeModeSnapshot,
            overlayBlocked = wheelOverlayBlockedSnapshot,
            wheelInverted = wheelInvertedSnapshot,
        )
        if (action != EReaderWheelAction.NONE) {
            if (action != EReaderWheelAction.NEXT_PAGE || event.repeatCount == 0) {
                wheelActions.tryEmit(action)
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean {
        if (keyCode == LIGHT_KEYCODE_ROTARY_BUTTON_PRESS) return true
        if (readerWheelMenuOpenSnapshot) {
            when (keyCode) {
                LIGHT_KEYCODE_ROTARY_TURN_UP -> {
                    val mapped = if (wheelInvertedSnapshot) EReaderWheelAction.SCROLL_DOWN else EReaderWheelAction.SCROLL_UP
                    repeat(repeatCount.coerceIn(1, 4)) { wheelActions.tryEmit(mapped) }
                    return true
                }
                LIGHT_KEYCODE_ROTARY_TURN_DOWN -> {
                    val mapped = if (wheelInvertedSnapshot) EReaderWheelAction.SCROLL_UP else EReaderWheelAction.SCROLL_DOWN
                    repeat(repeatCount.coerceIn(1, 4)) { wheelActions.tryEmit(mapped) }
                    return true
                }
            }
        }
        val action = resolveEReaderWheelAction(
            keyCode = keyCode,
            wheelEnabled = wheelEnabledSnapshot,
            isPagedLikeMode = isPagedLikeModeSnapshot,
            overlayBlocked = wheelOverlayBlockedSnapshot,
            wheelInverted = wheelInvertedSnapshot,
        )
        if (action != EReaderWheelAction.NONE) {
            if (action == EReaderWheelAction.SCROLL_UP || action == EReaderWheelAction.SCROLL_DOWN) {
                repeat(repeatCount.coerceIn(1, 4)) {
                    wheelActions.tryEmit(action)
                }
            }
            return true
        }
        return super.onKeyMultiple(keyCode, repeatCount, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == LIGHT_KEYCODE_ROTARY_BUTTON_PRESS) {
            if (!wheelOverlayBlockedSnapshot || readerWheelMenuOpenSnapshot) {
                wheelActions.tryEmit(EReaderWheelAction.BUTTON_UP)
            }
            return true
        }
        if (readerWheelMenuOpenSnapshot &&
            (keyCode == LIGHT_KEYCODE_ROTARY_TURN_UP ||
                keyCode == LIGHT_KEYCODE_ROTARY_TURN_DOWN)
        ) {
            return true
        }
        val action = resolveEReaderWheelAction(
            keyCode = keyCode,
            wheelEnabled = wheelEnabledSnapshot,
            isPagedLikeMode = isPagedLikeModeSnapshot,
            overlayBlocked = wheelOverlayBlockedSnapshot,
            wheelInverted = wheelInvertedSnapshot,
        )
        if (action != EReaderWheelAction.NONE) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun willShow() {
        super.willShow()
        isForegroundFlow.value = true
    }

    override fun willHide() {
        isForegroundFlow.value = false
        super.willHide()
    }

    override fun onAppPause() {
        isForegroundFlow.value = false
        super.onAppPause()
    }

    private val repository = ReaderRepository.getInstance(
        dbProvider = {
            lightContext.buildDatabase(
                ReaderDatabase::class.java,
                ReaderRepository.DATABASE_NAME,
            ) {
                addMigrations(
                    ReaderDatabase.MIGRATION_2_3,
                    ReaderDatabase.MIGRATION_3_4,
                )
                fallbackToDestructiveMigration(true)
            }
        },
        filesDir = lightContext.filesDir,
    )

    override val viewModelClass: Class<PdfReaderViewModel>
        get() = PdfReaderViewModel::class.java

    override fun createViewModel() = PdfReaderViewModel(
        bookId = bookId,
        bookTitle = bookTitle,
        explicitStartPage = initialPage,
        explicitStartScrollPermille = initialScrollPermille,
        preferTextMode = preferTextMode,
        repository = repository,
    )

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val isForeground by isForegroundFlow.collectAsState()
        val pageIndex by viewModel.pageIndex.collectAsState()
        val pageCount by viewModel.pageCount.collectAsState()
        val targetScrollPermille by viewModel.targetScrollPermille.collectAsState()
        val targetScrollPx by viewModel.targetScrollPx.collectAsState()
        val scrollRequestToken by viewModel.scrollRequestToken.collectAsState()
        val renderedPage by viewModel.renderedPage.collectAsState()
        val crispTile by viewModel.crispTile.collectAsState()
        val isLoading by viewModel.isLoading.collectAsState()
        val errorText by viewModel.errorText.collectAsState()
        val pageBookmarks by viewModel.pageBookmarks.collectAsState()
        val pageNotes by viewModel.pageNotes.collectAsState()
        val heldWord by viewModel.heldWord.collectAsState()
        val isSelectingNoteWords by viewModel.isSelectingNoteWords.collectAsState()
        val selectedWordAnchors by viewModel.selectedWordAnchors.collectAsState()
        val composingNote by viewModel.composingNote.collectAsState()
        val invertColors by viewModel.invertColors.collectAsState()
        val rotationDegrees by viewModel.rotationDegrees.collectAsState()
        val progressMode by viewModel.progressMode.collectAsState()
        val excludeBackMatter by viewModel.excludeBackMatter.collectAsState()
        val bookPrimaryDictId by viewModel.bookPrimaryDictId.collectAsState()

        val isTextMode by viewModel.isTextMode.collectAsState()
        val isExtractingText by viewModel.isExtractingText.collectAsState()
        val extractionProgressText by viewModel.extractionProgressText.collectAsState()
        val textNotice by viewModel.textNotice.collectAsState()
        val extractedBook by viewModel.extractedBook.collectAsState()
        val inlinePageBitmap by viewModel.inlinePageBitmap.collectAsState()
        val inlinePageIndex by viewModel.inlinePageIndex.collectAsState()
        val inlinePageLoading by viewModel.inlinePageLoading.collectAsState()
        val extractionMode by viewModel.extractionMode.collectAsState()
        val fontSize by viewModel.fontSize.collectAsState()
        val pageMode by viewModel.pageMode.collectAsState()
        val isFullScreen by viewModel.isFullScreen.collectAsState()
        val wheelControlsEnabled by viewModel.wheelControlsEnabled.collectAsState()
        val wheelSensitivity by viewModel.wheelSensitivity.collectAsState()
        val wheelSpinAcceleration by viewModel.wheelSpinAcceleration.collectAsState()
        val wheelInverted by viewModel.wheelInverted.collectAsState()
        val bookmarkOnLeft by viewModel.bookmarkOnLeft.collectAsState()
        val lookupEnabled by viewModel.lookupEnabled.collectAsState()
        val isLookingUp by viewModel.isLookingUp.collectAsState()
        val lookupResult by viewModel.lookupResult.collectAsState()
        val keyboardOptionsFlow = rememberKeyboardOptions()

        val savedNoteAnchors = remember(pageNotes) {
            pageNotes.flatMap { WordNoteUtils.decodeAnchors(it.anchorsEncoded) }
        }

        val density = LocalDensity.current
        val haptics = LocalHapticFeedback.current
        val edgeBackThresholdPx = with(density) { 44.dp.toPx() }
        var showJumpBar by remember { mutableStateOf(false) }
        var showExtractPanel by remember { mutableStateOf(false) }
        var boxSize by remember { mutableStateOf(IntSize.Zero) }

        val textPage = extractedBook?.pages?.getOrNull(pageIndex)
        var forceShowTextOnImagePage by remember(pageIndex, isTextMode) { mutableStateOf(false) }
        val showInlineImageInTextMode = isTextMode && (
            textPage == null ||
                textPage.blocks.isEmpty() ||
                (textPage.preferImageView && !forceShowTextOnImagePage)
            )
        val textScrollState = rememberScrollState()
        val blockOffsets = remember(pageIndex, fontSize, isTextMode) { mutableStateMapOf<Int, Int>() }

        val textVariant = when (fontSize) {
            ReaderFontSize.COMPACT -> LightTextVariant.Detail
            ReaderFontSize.REGULAR -> LightTextVariant.Paragraph
            ReaderFontSize.LARGE -> LightTextVariant.Copy
        }

        val textMeasurer = rememberTextMeasurer()
        val bodyStyle = scaledReaderStyle(textVariant)
        val headingStyle = scaledReaderStyle(LightTextVariant.Subheading)
        val horizontalPadDp = 1.5f.gridUnitsAsDp()
        val horizontalPadPx = with(density) { horizontalPadDp.roundToPx() }
        val verticalPagePadPx = with(density) { (if (isFullScreen) 28.dp else 18.dp).roundToPx() }
        var textViewportSize by remember { mutableStateOf(IntSize.Zero) }

        val narrativeBounds = remember(pageCount, extractedBook) {
            NarrativeProgressAnalyzer.analyzePdfBook(pageCount, extractedBook)
        }

        val textBlocks = remember(textPage) {
            textPage?.blocks?.map {
                TextBlock(
                    text = it.text,
                    isHeading = it.isHeading,
                    isQuote = false,
                    boldRanges = it.boldRanges,
                )
            }.orEmpty()
        }

        val pagedPages = remember(
            textBlocks,
            isTextMode,
            pageMode,
            bodyStyle,
            headingStyle,
            textViewportSize,
            horizontalPadPx,
            verticalPagePadPx,
        ) {
            if (!isTextMode || pageMode != ReaderPageMode.PAGED || textBlocks.isEmpty() ||
                textViewportSize.width <= 0 || textViewportSize.height <= 0
            ) {
                emptyList()
            } else {
                EReaderPaginator.paginateBlocks(
                    blocks = textBlocks,
                    textMeasurer = textMeasurer,
                    bodyStyle = bodyStyle,
                    headingStyle = headingStyle,
                    viewportWidthPx = (textViewportSize.width - horizontalPadPx * 2).coerceAtLeast(100),
                    viewportHeightPx = (textViewportSize.height - verticalPagePadPx).coerceAtLeast(100),
                    density = density,
                )
            }
        }

        var currentSubPageIndex by remember(pageIndex) { mutableIntStateOf(0) }
        var pinnedAnchor by remember(pageIndex) { mutableStateOf<EReaderTextAnchor?>(null) }
        var appliedPagedRequestToken by remember(pageIndex) { mutableLongStateOf(-1L) }
        val safeSubPageIndex = if (pagedPages.isEmpty()) 0 else currentSubPageIndex.coerceIn(0, pagedPages.lastIndex)

        // Read scroll permille lazily so scrolling long PDF text pages never recomposes the full screen
        fun readScrollModePermille(): Int {
            val max = textScrollState.maxValue
            return if (max <= 0) 0 else ((textScrollState.value.toFloat() / max.toFloat()) * 1000f).roundToInt().coerceIn(0, 1000)
        }

        fun readActiveTextPermille(): Int = when {
            !isTextMode -> 0
            pageMode == ReaderPageMode.PAGED -> pagedPages.getOrNull(safeSubPageIndex)?.permilleStart ?: targetScrollPermille
            else -> readScrollModePermille()
        }

        var normalViewportHeightPx by remember { mutableIntStateOf(0) }
        var fullViewportHeightPx by remember { mutableIntStateOf(0) }
        LaunchedEffect(textViewportSize.height, isFullScreen) {
            if (textViewportSize.height > 0) {
                if (isFullScreen) fullViewportHeightPx = textViewportSize.height
                else normalViewportHeightPx = textViewportSize.height
            }
        }
        val defaultChromeDeltaPx = with(density) { 128.dp.roundToPx() }
        val chromeDeltaPx = if (fullViewportHeightPx > normalViewportHeightPx && normalViewportHeightPx > 0) {
            fullViewportHeightPx - normalViewportHeightPx
        } else {
            defaultChromeDeltaPx
        }

        val matchedBookmark by remember(
            textScrollState,
            pageBookmarks,
            isTextMode,
            pageMode,
            safeSubPageIndex,
            pagedPages,
            targetScrollPermille,
            isFullScreen,
            chromeDeltaPx,
        ) {
            derivedStateOf {
                if (!isTextMode) {
                    pageBookmarks.minByOrNull { abs(it.scrollPermille) }
                        ?.takeIf { abs(it.scrollPermille) <= BOOKMARK_PROXIMITY_PERMILLE }
                        ?: pageBookmarks.firstOrNull()
                } else {
                    val pageStart = pagedPages.getOrNull(safeSubPageIndex)?.permilleStart ?: targetScrollPermille
                    val pageEnd = pagedPages.getOrNull(safeSubPageIndex + 1)?.permilleStart ?: 1000
                    val isLastPage = pagedPages.isEmpty() || safeSubPageIndex >= pagedPages.lastIndex
                    findMatchingEReaderBookmark(
                        bookmarks = pageBookmarks,
                        isPagedMode = pageMode == ReaderPageMode.PAGED,
                        pagePermilleStart = pageStart,
                        pagePermilleEnd = pageEnd,
                        isLastPage = isLastPage,
                        scrollPx = textScrollState.value,
                        maxScrollPx = textScrollState.maxValue,
                        isFullScreen = isFullScreen,
                        chromeDeltaPx = chromeDeltaPx,
                    )
                }
            }
        }
        val isNearSavedBookmark = matchedBookmark != null

        var appliedScrollRequestToken by remember(pageIndex, isTextMode) { mutableLongStateOf(-1L) }

        // Restore exact scroll target in PDF Text SCROLL mode (only on explicit navigation / font change / mode switch / return from editText, never Full-Screen toggle)
        LaunchedEffect(pageIndex, scrollRequestToken, isTextMode, pageMode, textPage != null) {
            if (!isTextMode || pageMode != ReaderPageMode.SCROLL || textPage == null) return@LaunchedEffect
            val target = targetScrollPermille
            val exactPx = targetScrollPx
            if ((exactPx == null || exactPx <= 0) && target <= 0) {
                textScrollState.scrollTo(0)
                appliedScrollRequestToken = scrollRequestToken
            } else {
                withFrameNanos { }
                val desiredMinMax = exactPx ?: 1
                val maxVal = if (textScrollState.maxValue >= desiredMinMax && textScrollState.maxValue > 0) {
                    textScrollState.maxValue
                } else {
                    withTimeoutOrNull(1200L) {
                        snapshotFlow { textScrollState.maxValue }.first { it >= desiredMinMax && it > 0 }
                    } ?: withTimeoutOrNull(800L) {
                        snapshotFlow { textScrollState.maxValue }.first { it > 0 }
                    } ?: textScrollState.maxValue
                }
                if (maxVal > 0) {
                    val targetPx = exactPx?.coerceIn(0, maxVal)
                        ?: ((target / 1000f) * maxVal).roundToInt().coerceIn(0, maxVal)
                    textScrollState.scrollTo(targetPx)
                    withFrameNanos { }
                    val settledMax = textScrollState.maxValue
                    if (settledMax > maxVal) {
                        val settledTargetPx = exactPx?.coerceIn(0, settledMax)
                            ?: ((target / 1000f) * settledMax).roundToInt().coerceIn(0, settledMax)
                        textScrollState.scrollTo(settledTargetPx)
                    }
                }
                appliedScrollRequestToken = scrollRequestToken
            }
        }

        // Restore exact sub-page in PDF Text PAGED mode:
        // - Explicit restore requests resolve via targetScrollPermille and set pinnedAnchor.
        // - Relayouts (Full-Screen toggle, 2-frame viewport resize, font size change) resolve via exact pinnedAnchor WITHOUT overwriting it!
        LaunchedEffect(pageIndex, scrollRequestToken, isTextMode, pageMode, pagedPages) {
            if (!isTextMode || pageMode != ReaderPageMode.PAGED || pagedPages.isEmpty()) return@LaunchedEffect
            val isExplicitRequest = scrollRequestToken != appliedPagedRequestToken
            val resolved = if (isExplicitRequest || pinnedAnchor == null) {
                val mapped = EReaderPaginator.pageIndexForPermille(pagedPages, targetScrollPermille)
                pinnedAnchor = pagedPages[mapped].startAnchor()
                appliedPagedRequestToken = scrollRequestToken
                mapped
            } else {
                EReaderPaginator.pageIndexForAnchor(pagedPages, pinnedAnchor!!)
            }
            currentSubPageIndex = resolved
            viewModel.onTextScrollChanged(pagedPages[resolved].permilleStart)
        }

        // Persist scroll position in PDF Text SCROLL mode (only after content is measured and pending restore has applied)
        LaunchedEffect(pageIndex, isTextMode, pageMode, textScrollState) {
            if (!isTextMode || pageMode != ReaderPageMode.SCROLL) return@LaunchedEffect
            snapshotFlow {
                val max = textScrollState.maxValue
                if (max <= 0 || appliedScrollRequestToken != scrollRequestToken) {
                    null
                } else {
                    val px = textScrollState.value
                    val permille = ((px.toFloat() / max.toFloat()) * 1000f).roundToInt().coerceIn(0, 1000)
                    permille to px
                }
            }
                .filterNotNull()
                .distinctUntilChanged()
                .collect { (permille, px) ->
                    viewModel.onTextScrollChanged(permille, px)
                }
        }

        fun findVisibleTextSnippet(): String {
            if (!isTextMode) return "PDF Page ${pageIndex + 1}"
            if (pageMode == ReaderPageMode.PAGED) {
                return pagedPages.getOrNull(safeSubPageIndex)?.previewSnippet.orEmpty()
            }
            val blocks = textPage?.blocks.orEmpty()
            if (blocks.isEmpty()) return ""
            val scrollY = textScrollState.value
            val bestIdx = blockOffsets.entries
                .filter { it.value <= scrollY + 48 }
                .maxByOrNull { it.value }
                ?.key
                ?: blockOffsets.entries.minByOrNull { abs(it.value - scrollY) }?.key
                ?: ((readScrollModePermille() / 1000f) * blocks.lastIndex).roundToInt()
                    .coerceIn(0, blocks.lastIndex)
            return blocks.getOrNull(bestIdx)?.text.orEmpty()
        }

        val hasPrev = pageIndex > 0
        val hasNext = pageCount > 0 && pageIndex < pageCount - 1

        fun turnNextInTextMode() {
            if (!showInlineImageInTextMode && pageMode == ReaderPageMode.PAGED) {
                if (safeSubPageIndex < pagedPages.lastIndex) {
                    val nextIdx = safeSubPageIndex + 1
                    currentSubPageIndex = nextIdx
                    pinnedAnchor = pagedPages[nextIdx].startAnchor()
                    viewModel.onTextScrollChanged(pagedPages[nextIdx].permilleStart)
                } else if (hasNext) {
                    viewModel.nextPage(landOnStart = true)
                }
            } else if (hasNext) {
                viewModel.nextPage()
            }
        }

        fun turnNextSubPageOnly() {
            if (!showInlineImageInTextMode && pageMode == ReaderPageMode.PAGED && safeSubPageIndex < pagedPages.lastIndex) {
                val nextIdx = safeSubPageIndex + 1
                currentSubPageIndex = nextIdx
                pinnedAnchor = pagedPages[nextIdx].startAnchor()
                viewModel.onTextScrollChanged(pagedPages[nextIdx].permilleStart)
            }
        }

        fun turnPrevSubPageOnly() {
            if (!showInlineImageInTextMode && pageMode == ReaderPageMode.PAGED && safeSubPageIndex > 0) {
                val prevIdx = safeSubPageIndex - 1
                currentSubPageIndex = prevIdx
                pinnedAnchor = pagedPages[prevIdx].startAnchor()
                viewModel.onTextScrollChanged(pagedPages[prevIdx].permilleStart)
            }
        }

        fun turnPrevInTextMode() {
            if (!showInlineImageInTextMode && pageMode == ReaderPageMode.PAGED) {
                if (safeSubPageIndex > 0) {
                    val prevIdx = safeSubPageIndex - 1
                    currentSubPageIndex = prevIdx
                    pinnedAnchor = pagedPages[prevIdx].startAnchor()
                    viewModel.onTextScrollChanged(pagedPages[prevIdx].permilleStart)
                } else if (hasPrev) {
                    viewModel.previousPage(landOnEnd = true)
                } else {
                    goBack()
                }
            } else if (hasPrev) {
                viewModel.previousPage()
            } else {
                goBack()
            }
        }

        var scale by remember { mutableFloatStateOf(1f) }
        var offsetX by remember { mutableFloatStateOf(0f) }
        var offsetY by remember { mutableFloatStateOf(0f) }
        var isGesturing by remember { mutableStateOf(false) }
        var initializedKey by remember { mutableStateOf("") }

        val boxW = boxSize.width.toFloat()
        val boxH = boxSize.height.toFloat()
        val pageW = (renderedPage?.pageWidthPt ?: 1).toFloat().coerceAtLeast(1f)
        val pageH = (renderedPage?.pageHeightPt ?: 1).toFloat().coerceAtLeast(1f)

        val baseScale = if (boxW > 0f && boxH > 0f) min(boxW / pageW, boxH / pageH) else 1f
        val baseW = pageW * baseScale
        val baseH = pageH * baseScale

        val fitWidthScale = if (baseW > 0f && boxW > 0f) {
            (boxW / baseW).coerceIn(MIN_PDF_SCALE, 4.0f)
        } else {
            1.0f
        }

        fun maxPanXFor(s: Float): Float = (((baseW * s) - boxW) / 2f).coerceAtLeast(0f)
        fun maxPanYFor(s: Float): Float = (((baseH * s) - boxH) / 2f).coerceAtLeast(0f)
        fun clampX(x: Float, s: Float): Float = x.coerceIn(-maxPanXFor(s), maxPanXFor(s))
        fun clampY(y: Float, s: Float): Float = y.coerceIn(-maxPanYFor(s), maxPanYFor(s))

        fun applyCenteredZoom(targetScale: Float, focalPoint: Offset? = null) {
            val clampedScale = targetScale.coerceIn(MIN_PDF_SCALE, MAX_PDF_SCALE)
            val oldScale = scale.coerceAtLeast(0.01f)
            val ratio = clampedScale / oldScale
            val relX = if (focalPoint != null) focalPoint.x - boxW / 2f else 0f
            val relY = if (focalPoint != null) focalPoint.y - boxH / 2f else 0f
            val nextX = clampX((offsetX - relX) * ratio + relX, clampedScale)
            val nextY = clampY((offsetY - relY) * ratio + relY, clampedScale)
            scale = clampedScale
            offsetX = nextX
            offsetY = nextY
        }

        fun resetToFitWidthTop() {
            scale = fitWidthScale
            offsetX = 0f
            offsetY = maxPanYFor(fitWidthScale)
        }

        fun resetToFitPage() {
            scale = MIN_PDF_SCALE
            offsetX = 0f
            offsetY = 0f
        }

        val currentInitKey = renderedPage?.let { "$pageIndex|${it.rotationDegrees}|$isTextMode" }.orEmpty()
        LaunchedEffect(currentInitKey, boxSize, isTextMode) {
            if (!isTextMode && renderedPage != null && boxSize.width > 0 && boxSize.height > 0 && initializedKey != currentInitKey) {
                initializedKey = currentInitKey
                resetToFitWidthTop()
            }
        }

        LaunchedEffect(pageIndex, renderedPage, scale, offsetX, offsetY, isGesturing, boxSize, isTextMode) {
            val page = renderedPage
            if (isTextMode || isGesturing || page == null || boxSize.width <= 0 || boxSize.height <= 0 || scale <= 1.35f) {
                viewModel.clearCrispTile()
                return@LaunchedEffect
            }
            val totalScale = baseScale * scale
            val tx = (boxW - baseW * scale) / 2f + offsetX
            val ty = (boxH - baseH * scale) / 2f + offsetY
            viewModel.requestCrispTile(
                pageIndex = pageIndex,
                rotationDegrees = page.rotationDegrees,
                viewportWidthPx = boxSize.width,
                viewportHeightPx = boxSize.height,
                totalScale = totalScale,
                translateX = tx,
                translateY = ty,
                scaleKey = scale,
                offsetXKey = offsetX,
                offsetYKey = offsetY,
            )
        }

        val liveScale = rememberUpdatedState(scale)
        val liveOffsetX = rememberUpdatedState(offsetX)
        val liveOffsetY = rememberUpdatedState(offsetY)
        val liveBoxW = rememberUpdatedState(boxW)
        val liveBoxH = rememberUpdatedState(boxH)
        val liveBaseW = rememberUpdatedState(baseW)
        val liveBaseH = rememberUpdatedState(baseH)
        val liveFitWidthScale = rememberUpdatedState(fitWidthScale)
        val livePageIndex = rememberUpdatedState(pageIndex)
        val livePageCount = rememberUpdatedState(pageCount)

        val contentColor = LightThemeTokens.colors.content
        val bookmarkPainter = rememberVectorPainter(
            remember(isNearSavedBookmark, contentColor) {
                if (isNearSavedBookmark) createBookmarkFilledVector(contentColor)
                else createBookmarkOutlineVector(contentColor)
            }
        )

        val isAtFitPage = abs(scale - MIN_PDF_SCALE) < 0.06f
        val isAtFitWidth = fitWidthScale > 1.08f && abs(scale - fitWidthScale) < 0.08f
        val zoomBadgeLabel = when {
            isAtFitWidth -> "Fit W"
            isAtFitPage -> "Fit"
            else -> String.format(Locale.US, "%.1fx", scale)
        }

        val isOverlayOpen = heldWord != null || isLookingUp || lookupResult != null
        val hideChrome = isFullScreen && !isExtractingText && !isSelectingNoteWords
        var showFullScreenHud by remember { mutableStateOf(false) }
        val liveIsFullScreen = rememberUpdatedState(isFullScreen)

        LaunchedEffect(isFullScreen, isOverlayOpen, isSelectingNoteWords, isExtractingText, composingNote) {
            if (!isFullScreen || isOverlayOpen || isSelectingNoteWords || isExtractingText || composingNote != null) {
                showFullScreenHud = false
            }
        }

        val sessionWheelMode by WheelModeSession.active.collectAsState()
        val effectiveWheelControlsEnabled = wheelControlsEnabled || sessionWheelMode

        var readerWheelMenuOpen by remember { mutableStateOf(false) }
        var readerWheelStep by remember { mutableStateOf("MENU") } // MENU, JUMP_PAGE
        var readerWheelIdx by remember { mutableIntStateOf(0) }
        var readerWheelJumpPage by remember { mutableIntStateOf(0) }

        LaunchedEffect(
            effectiveWheelControlsEnabled,
            isTextMode,
            showInlineImageInTextMode,
            pageMode,
            isOverlayOpen,
            isExtractingText,
            composingNote,
            readerWheelMenuOpen,
            wheelInverted,
        ) {
            wheelEnabledSnapshot = effectiveWheelControlsEnabled
            isPagedLikeModeSnapshot = !isTextMode || showInlineImageInTextMode || pageMode == ReaderPageMode.PAGED
            wheelOverlayBlockedSnapshot = isOverlayOpen || isExtractingText || composingNote != null
            readerWheelMenuOpenSnapshot = readerWheelMenuOpen
            wheelInvertedSnapshot = wheelInverted
        }

        val currentIsTextMode by rememberUpdatedState(isTextMode)
        val currentPageMode by rememberUpdatedState(pageMode)
        val currentWheelControlsEnabled by rememberUpdatedState(effectiveWheelControlsEnabled)
        val currentWheelSensitivity by rememberUpdatedState(wheelSensitivity)
        val currentWheelSpinAccel by rememberUpdatedState(wheelSpinAcceleration)
        val currentDensity by rememberUpdatedState(density)
        val wheelPageCallbacks = remember { EReaderWheelPageCallbacks() }
        wheelPageCallbacks.goNext = {
            if (isSelectingNoteWords) turnNextSubPageOnly() else turnNextInTextMode()
        }
        wheelPageCallbacks.goPrev = {
            if (isSelectingNoteWords) turnPrevSubPageOnly() else turnPrevInTextMode()
        }
        val wheelClickClassifier = remember { WheelMultiClickClassifier() }
        val smoothWheelScroller = remember { SmoothWheelScrollEngine() }
        var pendingWheelClickJob by remember { mutableStateOf<Job?>(null) }
        var smoothScrollJob by remember { mutableStateOf<Job?>(null) }

        val pdfWheelItems = remember(
            pageIndex,
            pageCount,
            isTextMode,
            isNearSavedBookmark,
            pageMode,
            isFullScreen,
            invertColors,
            rotationDegrees,
            fontSize,
            wheelSensitivity,
            wheelSpinAcceleration,
            wheelInverted,
        ) {
            buildList {
                add(WheelDialItem("next", "Next Page", trailing = "→"))
                add(WheelDialItem("prev", "Previous Page", trailing = "←"))
                if (pageCount > 1) {
                    add(WheelDialItem("jump", "Jump to Page", subtitle = "Page ${pageIndex + 1} of $pageCount", trailing = "Dial"))
                }
                add(WheelDialItem("bookmark", if (isNearSavedBookmark) "Remove Bookmark" else "Add Bookmark", trailing = if (isNearSavedBookmark) "Saved" else "Save"))
                add(WheelDialItem("view_mode", if (isTextMode) "Switch to Page View" else "Switch to Text Mode", trailing = if (isTextMode) "Text" else "Page"))
                if (isTextMode) {
                    add(WheelDialItem("page_mode", "Reading Mode", trailing = pageMode.label))
                    add(WheelDialItem("font", "Font Size", trailing = fontSize.label))
                } else {
                    add(WheelDialItem("invert", "Invert Colors", trailing = if (invertColors) "On" else "Off"))
                    add(WheelDialItem("rotate", "Rotate Page 90°", trailing = "${rotationDegrees}°"))
                }
                add(WheelDialItem("fullscreen", "Full Screen", trailing = if (isFullScreen) "On" else "Off"))
                add(WheelDialItem("sensitivity", "Wheel Sensitivity", subtitle = "${wheelSensitivity.stepDp.toInt()}dp/tick", trailing = wheelSensitivity.shortLabel))
                add(WheelDialItem("accel", "Spin-to-Fly Acceleration", trailing = if (wheelSpinAcceleration) "On" else "Off"))
                add(WheelDialItem("invert_wheel", "Invert Wheel Direction", trailing = if (wheelInverted) "On" else "Off"))
                add(WheelDialItem("library", "Back to Library", trailing = "‹"))
            }
        }

        fun activatePdfWheelItem(item: WheelDialItem) {
            when (item.id) {
                "next" -> {
                    readerWheelMenuOpen = false
                    if (!isTextMode) viewModel.nextPage() else turnNextInTextMode()
                }
                "prev" -> {
                    readerWheelMenuOpen = false
                    if (!isTextMode) viewModel.previousPage() else turnPrevInTextMode()
                }
                "jump" -> {
                    readerWheelJumpPage = pageIndex.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
                    readerWheelStep = "JUMP_PAGE"
                }
                "bookmark" -> {
                    viewModel.toggleBookmarkAt(
                        scrollPermille = readActiveTextPermille(),
                        visibleSnippet = findVisibleTextSnippet(),
                        existingMatch = matchedBookmark,
                    )
                }
                "view_mode" -> {
                    readerWheelMenuOpen = false
                    if (isTextMode) viewModel.exitTextMode() else viewModel.enterTextMode()
                }
                "page_mode" -> viewModel.togglePageMode(readActiveTextPermille())
                "font" -> viewModel.cycleFontSize(readActiveTextPermille())
                "invert" -> viewModel.toggleInvert()
                "rotate" -> viewModel.rotateClockwise()
                "fullscreen" -> {
                    readerWheelMenuOpen = false
                    viewModel.toggleFullScreen()
                }
                "sensitivity" -> viewModel.cycleWheelSensitivity()
                "accel" -> viewModel.toggleWheelSpinAcceleration()
                "invert_wheel" -> viewModel.toggleWheelInverted()
                "library" -> {
                    readerWheelMenuOpen = false
                    goBack()
                }
            }
        }

        val latestActivatePdfWheel by rememberUpdatedState(::activatePdfWheelItem)
        val latestPdfWheelItems by rememberUpdatedState(pdfWheelItems)
        val latestPdfWheelOpen by rememberUpdatedState(readerWheelMenuOpen)
        val latestPdfWheelStep by rememberUpdatedState(readerWheelStep)
        val latestPageCount by rememberUpdatedState(pageCount)

        LaunchedEffect(isTextMode, pageMode, effectiveWheelControlsEnabled, pageIndex) {
            pendingWheelClickJob?.cancel()
            pendingWheelClickJob = null
            wheelClickClassifier.reset()
            smoothScrollJob?.cancel()
            smoothScrollJob = null
            smoothWheelScroller.reset()
        }

        LaunchedEffect(Unit) {
            val wheelScope = this
            var longPressJob: Job? = null
            var longPressConsumed = false
            wheelActions.collect { action ->
                when (action) {
                    EReaderWheelAction.NEXT_PAGE -> {
                        longPressConsumed = false
                        longPressJob?.cancel()
                        longPressJob = wheelScope.launch {
                            delay(550L)
                            longPressConsumed = true
                            pendingWheelClickJob?.cancel()
                            pendingWheelClickJob = null
                            wheelClickClassifier.reset()
                            smoothScrollJob?.cancel()
                            smoothScrollJob = null
                            smoothWheelScroller.reset()
                            if (latestPdfWheelOpen) {
                                readerWheelMenuOpen = false
                                readerWheelStep = "MENU"
                            } else {
                                readerWheelStep = "MENU"
                                readerWheelIdx = 0
                                readerWheelMenuOpen = true
                            }
                        }
                    }
                    EReaderWheelAction.BUTTON_UP -> {
                        longPressJob?.cancel()
                        longPressJob = null
                        if (longPressConsumed) {
                            longPressConsumed = false
                            return@collect
                        }
                        val nowMs = android.os.SystemClock.uptimeMillis()
                        when (val decision = wheelClickClassifier.onPress(nowMs)) {
                            is WheelPressDecision.ScheduleSingle -> {
                                pendingWheelClickJob?.cancel()
                                pendingWheelClickJob = wheelScope.launch {
                                    delay(WHEEL_CLICK_WINDOW_MS)
                                    if (wheelClickClassifier.commitPending(decision.pressedAtMs, 1)) {
                                        if (latestPdfWheelOpen) {
                                            if (latestPdfWheelStep == "JUMP_PAGE") {
                                                readerWheelMenuOpen = false
                                                readerWheelStep = "MENU"
                                                viewModel.openPage(readerWheelJumpPage)
                                            } else {
                                                val list = latestPdfWheelItems
                                                if (list.isNotEmpty()) {
                                                    latestActivatePdfWheel(list[readerWheelIdx.coerceIn(0, list.lastIndex)])
                                                }
                                            }
                                        } else if (currentWheelControlsEnabled) {
                                            smoothScrollJob?.cancel()
                                            smoothScrollJob = null
                                            smoothWheelScroller.reset()
                                            if (!currentIsTextMode) {
                                                viewModel.nextPage()
                                            } else {
                                                wheelPageCallbacks.goNext()
                                            }
                                        }
                                    }
                                }
                            }
                            is WheelPressDecision.ScheduleDouble -> {
                                pendingWheelClickJob?.cancel()
                                pendingWheelClickJob = wheelScope.launch {
                                    delay(WHEEL_TRIPLE_CLICK_WINDOW_MS)
                                    if (wheelClickClassifier.commitPending(decision.pressedAtMs, 2)) {
                                        if (latestPdfWheelOpen) {
                                            readerWheelMenuOpen = false
                                            readerWheelStep = "MENU"
                                        } else if (currentWheelControlsEnabled) {
                                            smoothScrollJob?.cancel()
                                            smoothScrollJob = null
                                            smoothWheelScroller.reset()
                                            if (!currentIsTextMode) {
                                                viewModel.previousPage()
                                            } else {
                                                wheelPageCallbacks.goPrev()
                                            }
                                        }
                                    }
                                }
                            }
                            WheelPressDecision.TriggerDoubleNow -> {
                                pendingWheelClickJob?.cancel()
                                pendingWheelClickJob = null
                                smoothScrollJob?.cancel()
                                smoothScrollJob = null
                                smoothWheelScroller.reset()
                                if (latestPdfWheelOpen) {
                                    readerWheelMenuOpen = false
                                    readerWheelStep = "MENU"
                                } else if (currentWheelControlsEnabled) {
                                    if (!currentIsTextMode) {
                                        viewModel.previousPage()
                                    } else {
                                        wheelPageCallbacks.goPrev()
                                    }
                                }
                            }
                            WheelPressDecision.TriggerTripleNow -> {
                                pendingWheelClickJob?.cancel()
                                pendingWheelClickJob = null
                                smoothScrollJob?.cancel()
                                smoothScrollJob = null
                                smoothWheelScroller.reset()
                                if (latestPdfWheelOpen) {
                                    readerWheelMenuOpen = false
                                    readerWheelStep = "MENU"
                                } else {
                                    readerWheelStep = "MENU"
                                    readerWheelIdx = 0
                                    readerWheelMenuOpen = true
                                }
                            }
                        }
                    }
                    EReaderWheelAction.SCROLL_UP,
                    EReaderWheelAction.SCROLL_DOWN -> {
                        if (latestPdfWheelOpen) {
                            if (latestPdfWheelStep == "JUMP_PAGE") {
                                val maxIdx = (latestPageCount - 1).coerceAtLeast(0)
                                readerWheelJumpPage = if (action == EReaderWheelAction.SCROLL_UP) {
                                    (readerWheelJumpPage - 1).coerceAtLeast(0)
                                } else {
                                    (readerWheelJumpPage + 1).coerceAtMost(maxIdx)
                                }
                            } else {
                                val list = latestPdfWheelItems
                                if (list.isNotEmpty()) {
                                    readerWheelIdx = if (action == EReaderWheelAction.SCROLL_UP) {
                                        (readerWheelIdx - 1).coerceAtLeast(0)
                                    } else {
                                        (readerWheelIdx + 1).coerceAtMost(list.lastIndex)
                                    }
                                }
                            }
                        } else if (currentIsTextMode && currentPageMode == ReaderPageMode.SCROLL) {
                            val direction = if (action == EReaderWheelAction.SCROLL_DOWN) 1 else -1
                            val stepPx = with(currentDensity) { currentWheelSensitivity.stepDp.dp.toPx() }
                            val needsGlide = smoothWheelScroller.onPulse(
                                direction = direction,
                                nowMs = android.os.SystemClock.uptimeMillis(),
                                actualScrollPx = textScrollState.value.toFloat(),
                                maxScrollPx = textScrollState.maxValue.toFloat(),
                                baseStepPx = stepPx,
                                isGliding = smoothScrollJob?.isActive == true,
                                accelerationEnabled = currentWheelSpinAccel,
                            )
                            if (needsGlide && smoothScrollJob?.isActive != true) {
                                smoothScrollJob = wheelScope.launch {
                                    textScrollState.scroll(MutatePriority.Default) {
                                        var lastFrameNanos = 0L
                                        while (true) {
                                            val frameNanos = withFrameNanos { it }
                                            val dtSec = if (lastFrameNanos == 0L) {
                                                1f / 60f
                                            } else {
                                                ((frameNanos - lastFrameNanos) / 1_000_000_000f)
                                                    .coerceIn(0.001f, 0.05f)
                                            }
                                            lastFrameNanos = frameNanos
                                            val step = smoothWheelScroller.stepFrame(
                                                dtSec = dtSec,
                                                maxScrollPx = textScrollState.maxValue.toFloat(),
                                            )
                                            val desiredInt = smoothWheelScroller.currentPx.roundToInt()
                                                .coerceIn(0, textScrollState.maxValue)
                                            val intDelta = desiredInt - textScrollState.value
                                            if (intDelta != 0) {
                                                val atTop = intDelta < 0 && textScrollState.value <= 0
                                                val atBottom = intDelta > 0 && textScrollState.value >= textScrollState.maxValue
                                                if (atTop || atBottom) {
                                                    smoothWheelScroller.syncTo(textScrollState.value.toFloat())
                                                    break
                                                }
                                                scrollBy(intDelta.toFloat())
                                            } else if (abs(step) > 0.01f &&
                                                ((step < 0f && textScrollState.value <= 0) || (step > 0f && textScrollState.value >= textScrollState.maxValue))
                                            ) {
                                                smoothWheelScroller.syncTo(textScrollState.value.toFloat())
                                                break
                                            }
                                            if (smoothWheelScroller.isSettled) break
                                        }
                                    }
                                }
                            }
                        }
                    }
                    EReaderWheelAction.NONE -> Unit
                }
            }
        }

        LaunchedEffect(composingNote) {
            val activeComposing = composingNote ?: return@LaunchedEffect
            editReaderNote(
                title = "Page ${pageIndex + 1}",
                quotedExcerpt = activeComposing.quotedExcerpt,
                initialText = activeComposing.existingNote?.noteText.orEmpty(),
                onSave = { viewModel.saveComposingNote(it) },
                onBack = { viewModel.dismissNoteComposer() },
                onDelete = if (activeComposing.existingNote != null) {
                    { viewModel.deleteComposingNote() }
                } else {
                    null
                },
            )
        }

        LightTheme(colors = themeColors) {

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    if (isSelectingNoteWords) {
                        val selectedCount = selectedWordAnchors.size
                        LightTopBar(
                            leftButton = LightBarButton.Text(
                                text = "Cancel",
                                onClick = { viewModel.cancelNoteWordSelection() },
                            ),
                            center = LightTopBarCenter.Text(
                                text = if (selectedCount > 0) "Where? ($selectedCount)" else "Where?",
                            ),
                            rightButton = LightBarButton.Text(
                                text = "Done",
                                onClick = {
                                    if (selectedWordAnchors.isNotEmpty()) {
                                        viewModel.finishNoteWordSelection()
                                    }
                                },
                            ),
                            modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = horizontalPadDp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            LightText(
                                text = if (selectedCount > 0) {
                                    "Tap words to underline or remove, then tap Done"
                                } else {
                                    "Tap at least one word to underline"
                                },
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        HorizontalDivider(
                            color = LightThemeTokens.colors.content.copy(alpha = 0.2f),
                            thickness = 1.dp,
                        )
                    } else if (!hideChrome) {
                        ReaderTopBar(
                            title = bookTitle,
                            bookmarkPainter = bookmarkPainter,
                            isBookmarked = isNearSavedBookmark,
                            onToggleBookmark = {
                                viewModel.toggleBookmarkAt(
                                    scrollPermille = readActiveTextPermille(),
                                    visibleSnippet = findVisibleTextSnippet(),
                                    existingMatch = matchedBookmark,
                                )
                            },
                            onLeftAction = { goBack() },
                            isForeground = isForeground,
                            bookmarkOnLeft = bookmarkOnLeft,
                            modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp()),
                        )

                        // Top PDF Control Strip
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 1.0f.gridUnitsAsDp(), vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val pageLabel = if (pageCount > 0) "P. ${pageIndex + 1}/$pageCount" else "Loading..."
                            Box(
                                modifier = Modifier
                                    .border(
                                        width = 1.dp,
                                        color = LightThemeTokens.colors.content.copy(alpha = 0.45f),
                                        shape = RoundedCornerShape(4.dp),
                                    )
                                    .lightClickable { showJumpBar = !showJumpBar }
                                    .padding(horizontal = 6.dp, vertical = 3.dp),
                            ) {
                                LightText(text = pageLabel, variant = LightTextVariant.Detail)
                            }

                            Spacer(modifier = Modifier.weight(1f))

                            if (isTextMode) {
                                PdfControlChip(
                                    label = "Page",
                                    highlighted = false,
                                    onClick = {
                                        showExtractPanel = false
                                        viewModel.exitTextMode()
                                    },
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                PdfControlChip(
                                    label = pageMode.chipLabel,
                                    highlighted = pageMode == ReaderPageMode.PAGED,
                                    onClick = { viewModel.togglePageMode(readActiveTextPermille()) },
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                PdfControlChip(
                                    label = "Fix",
                                    highlighted = showExtractPanel,
                                    onClick = {
                                        showExtractPanel = !showExtractPanel
                                        if (showExtractPanel) showJumpBar = false
                                    },
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                PdfControlChip(
                                    label = fontSize.displayLabel,
                                    highlighted = false,
                                    onClick = { viewModel.cycleFontSize(readActiveTextPermille()) },
                                )
                            } else {
                                PdfControlChip(
                                    label = "Text",
                                    highlighted = isExtractingText,
                                    onClick = { viewModel.enterTextMode() },
                                )
                                Spacer(modifier = Modifier.width(3.dp))
                                PdfControlChip(
                                    label = "−",
                                    highlighted = false,
                                    onClick = { applyCenteredZoom(scale / 1.35f) },
                                )
                                Spacer(modifier = Modifier.width(3.dp))
                                PdfControlChip(
                                    label = zoomBadgeLabel,
                                    highlighted = !isAtFitPage && !isAtFitWidth,
                                    onClick = {
                                        if (isAtFitWidth) resetToFitPage() else resetToFitWidthTop()
                                    },
                                )
                                Spacer(modifier = Modifier.width(3.dp))
                                PdfControlChip(
                                    label = "+",
                                    highlighted = false,
                                    onClick = { applyCenteredZoom(scale * 1.35f) },
                                )
                                Spacer(modifier = Modifier.width(3.dp))
                                PdfControlChip(
                                    label = if (rotationDegrees == 0) "↻" else "${rotationDegrees}°",
                                    highlighted = rotationDegrees != 0,
                                    onClick = { viewModel.rotateClockwise() },
                                )
                                Spacer(modifier = Modifier.width(3.dp))
                                PdfControlChip(
                                    label = "Inv",
                                    highlighted = invertColors,
                                    onClick = { viewModel.toggleInvert() },
                                )
                                Spacer(modifier = Modifier.width(3.dp))
                                PdfControlChip(
                                    label = "Full",
                                    highlighted = isFullScreen,
                                    onClick = { viewModel.toggleFullScreen() },
                                )
                            }
                        }

                        // Text Extraction Retry & Layout Mode Panel (for boxes, sidebars & proofreading)
                        if (isTextMode && showExtractPanel && !isExtractingText) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 1.0f.gridUnitsAsDp(), vertical = 4.dp)
                                    .border(
                                        width = 1.dp,
                                        color = LightThemeTokens.colors.content.copy(alpha = 0.45f),
                                        shape = RoundedCornerShape(6.dp),
                                    )
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    LightText(
                                        text = "Text Layout: ${extractionMode.displayName}",
                                        variant = LightTextVariant.Detail,
                                    )
                                    LightText(
                                        text = "✕",
                                        variant = LightTextVariant.Detail,
                                        modifier = Modifier
                                            .lightClickable { showExtractPanel = false }
                                            .padding(horizontal = 4.dp),
                                    )
                                }
                                LightText(
                                    text = extractionMode.description,
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    PdfExtractionMode.entries.forEach { mode ->
                                        PdfControlChip(
                                            label = mode.shortLabel,
                                            highlighted = mode == extractionMode,
                                            onClick = {
                                                showExtractPanel = false
                                                viewModel.reextractWithMode(mode)
                                            },
                                        )
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    PdfControlChip(
                                        label = "Retry Extract",
                                        highlighted = false,
                                        onClick = {
                                            showExtractPanel = false
                                            viewModel.reextractWithMode(extractionMode)
                                        },
                                    )
                                    PdfControlChip(
                                        label = "Compare PDF Page",
                                        highlighted = false,
                                        onClick = {
                                            showExtractPanel = false
                                            viewModel.exitTextMode()
                                        },
                                    )
                                }
                            }
                        }

                        // Optional Quick Page Jump Bar
                        if (showJumpBar && pageCount > 1) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 1.0f.gridUnitsAsDp(), vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                PdfControlChip("First", false) { viewModel.openPage(0, explicitScrollPermille = 0) }
                                PdfControlChip("-10", false) { viewModel.jumpRelative(-10) }
                                PdfControlChip("-1", false) { viewModel.jumpRelative(-1) }
                                PdfControlChip("+1", false) { viewModel.jumpRelative(1) }
                                PdfControlChip("+10", false) { viewModel.jumpRelative(10) }
                                PdfControlChip("Last", false) { viewModel.openPage(pageCount - 1, explicitScrollPermille = 0) }
                            }
                        }

                        // Friendly dismissible notice if PDF has no selectable text or is encrypted
                        if (textNotice != null) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 1.0f.gridUnitsAsDp(), vertical = 4.dp)
                                    .border(
                                        width = 1.dp,
                                        color = LightThemeTokens.colors.content.copy(alpha = 0.5f),
                                        shape = RoundedCornerShape(6.dp),
                                    )
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                LightText(
                                    text = textNotice.orEmpty(),
                                    variant = LightTextVariant.Detail,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                LightText(
                                    text = "OK",
                                    variant = LightTextVariant.Detail,
                                    modifier = Modifier
                                        .border(
                                            width = 1.dp,
                                            color = LightThemeTokens.colors.content.copy(alpha = 0.55f),
                                            shape = RoundedCornerShape(4.dp),
                                        )
                                        .lightClickable { viewModel.dismissTextNotice() }
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                    }

                    // Main Reading Surface: Extraction Loader OR Book Text Mode OR Interactive PDF Page Mode
                    when {
                        isExtractingText -> {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .padding(2f.gridUnitsAsDp()),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    LightText(
                                        text = "Extracting book text...",
                                        variant = LightTextVariant.Subheading,
                                    )
                                    extractionProgressText?.let { progress ->
                                        LightText(
                                            text = progress,
                                            variant = LightTextVariant.Detail,
                                            lighten = true,
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(6.dp))
                                    PdfControlChip(
                                        label = "Cancel",
                                        highlighted = false,
                                        onClick = { viewModel.cancelTextExtraction() },
                                    )
                                }
                            }
                        }

                        isTextMode -> {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .onSizeChanged { textViewportSize = it }
                                    .readerHorizontalSwipes(
                                        enabled = !isOverlayOpen,
                                        onEdgeSwipeBack = {
                                            if (isSelectingNoteWords) {
                                                if (!showInlineImageInTextMode && pageMode == ReaderPageMode.PAGED && safeSubPageIndex > 0) {
                                                    turnPrevSubPageOnly()
                                                } else {
                                                    viewModel.cancelNoteWordSelection()
                                                }
                                            } else {
                                                goBack()
                                            }
                                        },
                                        onSwipeRight = {
                                            if (isSelectingNoteWords) turnPrevSubPageOnly() else turnPrevInTextMode()
                                        },
                                        onSwipeLeft = {
                                            if (isSelectingNoteWords) turnNextSubPageOnly() else turnNextInTextMode()
                                        },
                                    )
                                    .pointerInput(isOverlayOpen, isSelectingNoteWords, isFullScreen) {
                                        if (isOverlayOpen || isSelectingNoteWords) return@pointerInput
                                        detectTapGestures(
                                            onTap = {
                                                if (isFullScreen) {
                                                    showFullScreenHud = !showFullScreenHud
                                                }
                                            },
                                            onDoubleTap = {
                                                viewModel.toggleFullScreen()
                                            },
                                        )
                                    },
                            ) {
                                if (showInlineImageInTextMode) {
                                    val activeInlineBmp = inlinePageBitmap?.takeIf { inlinePageIndex == pageIndex }
                                    Column(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .fillMaxWidth(),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            when {
                                                activeInlineBmp != null -> {
                                                    val inlineImageBitmap = remember(activeInlineBmp) {
                                                        activeInlineBmp.asImageBitmap()
                                                    }
                                                    Image(
                                                        bitmap = inlineImageBitmap,
                                                        contentDescription = "PDF Page ${pageIndex + 1} image",
                                                        contentScale = ContentScale.Fit,
                                                        colorFilter = if (invertColors) INVERT_COLOR_FILTER else null,
                                                        modifier = Modifier.fillMaxSize(),
                                                    )
                                                }
                                                inlinePageLoading -> {
                                                    LightText(
                                                        text = "Loading page image...",
                                                        variant = LightTextVariant.Detail,
                                                        lighten = true,
                                                    )
                                                }
                                                else -> {
                                                    Column(
                                                        horizontalAlignment = Alignment.CenterHorizontally,
                                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                                    ) {
                                                        LightText(
                                                            text = "Visual page ${pageIndex + 1}",
                                                            variant = LightTextVariant.Subheading,
                                                        )
                                                        PdfControlChip(
                                                            label = "Open Page View",
                                                            highlighted = false,
                                                            onClick = { viewModel.exitTextMode() },
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                        if (!hideChrome) {
                                            Row(
                                                modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                PdfControlChip(
                                                    label = "Inv",
                                                    highlighted = invertColors,
                                                    onClick = { viewModel.toggleInvert() },
                                                )
                                                PdfControlChip(
                                                    label = "Zoom Page",
                                                    highlighted = false,
                                                    onClick = { viewModel.exitTextMode() },
                                                )
                                                if (textPage != null && textPage.blocks.isNotEmpty()) {
                                                    PdfControlChip(
                                                        label = "Show Text",
                                                        highlighted = false,
                                                        onClick = { forceShowTextOnImagePage = true },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                } else if (pageMode == ReaderPageMode.PAGED) {
                                    val currentSubPage = pagedPages.getOrNull(safeSubPageIndex)
                                    Column(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(
                                                horizontal = horizontalPadDp,
                                                vertical = if (isFullScreen && !isSelectingNoteWords) 12.dp else 6.dp,
                                            ),
                                    ) {
                                        currentSubPage?.slices?.forEach { slice ->
                                            val fullBlockText = textPage?.blocks?.getOrNull(slice.sourceIndex)?.text ?: slice.text
                                            if (slice.isHeading) {
                                                LightText(
                                                    text = slice.text,
                                                    variant = LightTextVariant.Subheading,
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(
                                                            top = if (slice.isContinuation) 2.dp else 10.dp,
                                                            bottom = 6.dp,
                                                        ),
                                                )
                                            } else {
                                                LookupableReaderText(
                                                    text = slice.text,
                                                    paragraphIndex = slice.sourceIndex,
                                                    sliceOffsetInParagraph = slice.charOffsetInBlock,
                                                    boldRanges = slice.boldRanges,
                                                    savedAnchors = savedNoteAnchors,
                                                    selectedAnchors = selectedWordAnchors,
                                                    isSelectingWords = isSelectingNoteWords,
                                                    variant = textVariant,
                                                    lighten = false,
                                                    onTapChar = { offset ->
                                                        if (viewModel.toggleNoteWordAt(
                                                                paragraphIndex = slice.sourceIndex,
                                                                fullParagraphText = fullBlockText,
                                                                charIndexInParagraph = slice.charOffsetInBlock + offset,
                                                            )
                                                        ) {
                                                            runCatching { vibrator.click() }
                                                        }
                                                    },
                                                    onLongPressChar = { offset ->
                                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                        viewModel.onWordLongPressed(
                                                            paragraphIndex = slice.sourceIndex,
                                                            fullParagraphText = fullBlockText,
                                                            charIndexInParagraph = slice.charOffsetInBlock + offset,
                                                            scrollPermille = readActiveTextPermille(),
                                                        )
                                                    },
                                                    onDoubleTap = {
                                                        viewModel.toggleFullScreen()
                                                    },
                                                    onTap = {
                                                        if (isFullScreen) {
                                                            showFullScreenHud = !showFullScreenHud
                                                        }
                                                    },
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(
                                                            top = if (slice.isContinuation) 2.dp else 4.dp,
                                                            bottom = 10.dp,
                                                        ),
                                                )
                                            }
                                        }
                                    }
                                } else {
                                    LightScrollView(
                                        scrollState = textScrollState,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(
                                                start = horizontalPadDp,
                                                top = if (isFullScreen && !isSelectingNoteWords) 10.dp else 0.dp,
                                                bottom = if (isFullScreen && !isSelectingNoteWords) 10.dp else 0.dp,
                                            ),
                                    ) {
                                        Spacer(modifier = Modifier.height(10.dp))

                                        textPage?.blocks.orEmpty().forEachIndexed { idx, block ->
                                            val trackOffsetModifier = Modifier.onGloballyPositioned { coords ->
                                                blockOffsets[idx] = coords.positionInParent().y.roundToInt()
                                            }
                                            if (block.isHeading) {
                                                LightText(
                                                    text = block.text,
                                                    variant = LightTextVariant.Subheading,
                                                    modifier = trackOffsetModifier
                                                        .fillMaxWidth()
                                                        .padding(end = horizontalPadDp, top = 12.dp, bottom = 8.dp),
                                                )
                                            } else {
                                                LookupableReaderText(
                                                    text = block.text,
                                                    paragraphIndex = idx,
                                                    sliceOffsetInParagraph = 0,
                                                    boldRanges = block.boldRanges,
                                                    savedAnchors = savedNoteAnchors,
                                                    selectedAnchors = selectedWordAnchors,
                                                    isSelectingWords = isSelectingNoteWords,
                                                    variant = textVariant,
                                                    lighten = false,
                                                    onTapChar = { offset ->
                                                        if (viewModel.toggleNoteWordAt(
                                                                paragraphIndex = idx,
                                                                fullParagraphText = block.text,
                                                                charIndexInParagraph = offset,
                                                            )
                                                        ) {
                                                            runCatching { vibrator.click() }
                                                        }
                                                    },
                                                    onLongPressChar = { offset ->
                                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                        viewModel.onWordLongPressed(
                                                            paragraphIndex = idx,
                                                            fullParagraphText = block.text,
                                                            charIndexInParagraph = offset,
                                                            scrollPermille = readActiveTextPermille(),
                                                        )
                                                    },
                                                    onDoubleTap = {
                                                        viewModel.toggleFullScreen()
                                                    },
                                                    onTap = {
                                                        if (isFullScreen) {
                                                            showFullScreenHud = !showFullScreenHud
                                                        }
                                                    },
                                                    modifier = trackOffsetModifier
                                                        .fillMaxWidth()
                                                        .padding(end = horizontalPadDp, top = 4.dp, bottom = 10.dp),
                                                )
                                            }
                                        }

                                        Spacer(modifier = Modifier.height(44.dp))
                                    }
                                }
                            }
                        }

                        else -> {
                            // Interactive PDF Visual Page Canvas (Pinch 1x-8x, Double-Tap Zoom, Rotate, Crisp Vector Tile)
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .clipToBounds()
                                    .background(LightThemeTokens.colors.background)
                                    .onSizeChanged { boxSize = it }
                                    .pointerInput(pageIndex) {
                                        detectTapGestures(
                                            onTap = {
                                                if (liveIsFullScreen.value) {
                                                    showFullScreenHud = !showFullScreenHud
                                                }
                                            },
                                            onDoubleTap = { tapOffset ->
                                                val curScale = liveScale.value
                                                val fw = liveFitWidthScale.value
                                                val bw = liveBoxW.value
                                                val bh = liveBoxH.value
                                                val bW = liveBaseW.value
                                                val bH = liveBaseH.value
                                                if (bw <= 0f || bh <= 0f) return@detectTapGestures

                                                val zoomInThreshold = max(fw * 1.35f, 2.2f)
                                                val targetScale = if (curScale < zoomInThreshold) {
                                                    max(fw * 2.2f, 2.8f).coerceAtMost(4.5f)
                                                } else {
                                                    fw
                                                }

                                                val ratio = targetScale / curScale.coerceAtLeast(0.01f)
                                                val relX = tapOffset.x - bw / 2f
                                                val relY = tapOffset.y - bh / 2f
                                                val maxX = (((bW * targetScale) - bw) / 2f).coerceAtLeast(0f)
                                                val maxY = (((bH * targetScale) - bh) / 2f).coerceAtLeast(0f)
                                                val nextX = ((liveOffsetX.value - relX) * ratio + relX).coerceIn(-maxX, maxX)
                                                val nextY = ((liveOffsetY.value - relY) * ratio + relY).coerceIn(-maxY, maxY)
                                                scale = targetScale
                                                offsetX = nextX
                                                offsetY = nextY
                                            },
                                        )
                                    }
                                    .pointerInput(pageIndex) {
                                        awaitEachGesture {
                                            val firstDown = awaitFirstDown(requireUnconsumed = false)
                                            val startX = firstDown.position.x
                                            var isMultiTouch = false
                                            var pastSlop = false
                                            var totalDx = 0f
                                            var totalDy = 0f

                                            try {
                                                while (true) {
                                                    val event = awaitPointerEvent()
                                                    val pressed = event.changes.filter { it.pressed }
                                                    if (pressed.isEmpty()) break

                                                    val bw = liveBoxW.value
                                                    val bh = liveBoxH.value
                                                    val bW = liveBaseW.value
                                                    val bH = liveBaseH.value

                                                    if (pressed.size >= 2) {
                                                        isMultiTouch = true
                                                        isGesturing = true
                                                        val zoomChange = event.calculateZoom()
                                                        val panChange = event.calculatePan()
                                                        val centroid = event.calculateCentroid(useCurrent = true)

                                                        if (bw > 0f && bh > 0f && centroid != Offset.Unspecified) {
                                                            val curScale = liveScale.value
                                                            val nextScale = (curScale * zoomChange).coerceIn(MIN_PDF_SCALE, MAX_PDF_SCALE)
                                                            val ratio = nextScale / curScale.coerceAtLeast(0.01f)
                                                            val relX = centroid.x - bw / 2f
                                                            val relY = centroid.y - bh / 2f
                                                            val maxX = (((bW * nextScale) - bw) / 2f).coerceAtLeast(0f)
                                                            val maxY = (((bH * nextScale) - bh) / 2f).coerceAtLeast(0f)
                                                            val nextX = ((liveOffsetX.value - relX) * ratio + relX + panChange.x)
                                                                .coerceIn(-maxX, maxX)
                                                            val nextY = ((liveOffsetY.value - relY) * ratio + relY + panChange.y)
                                                                .coerceIn(-maxY, maxY)

                                                            scale = nextScale
                                                            offsetX = nextX
                                                            offsetY = nextY
                                                        }
                                                        pressed.forEach { it.consume() }
                                                    } else if (!isMultiTouch) {
                                                        val change = pressed.first()
                                                        val delta = change.positionChange()
                                                        totalDx += delta.x
                                                        totalDy += delta.y

                                                        if (!pastSlop && hypot(totalDx, totalDy) > viewConfiguration.touchSlop) {
                                                            pastSlop = true
                                                            isGesturing = true
                                                        }

                                                        if (pastSlop && bw > 0f && bh > 0f) {
                                                            val curScale = liveScale.value
                                                            val maxX = (((bW * curScale) - bw) / 2f).coerceAtLeast(0f)
                                                            val maxY = (((bH * curScale) - bh) / 2f).coerceAtLeast(0f)
                                                            if (maxX > 1f || maxY > 1f) {
                                                                offsetX = (liveOffsetX.value + delta.x).coerceIn(-maxX, maxX)
                                                                offsetY = (liveOffsetY.value + delta.y).coerceIn(-maxY, maxY)
                                                            }
                                                            change.consume()
                                                        }
                                                    }
                                                }
                                            } finally {
                                                isGesturing = false
                                            }

                                            if (!isMultiTouch && pastSlop && liveBoxW.value > 0f) {
                                                val curScale = liveScale.value
                                                val curMaxX = (((liveBaseW.value * curScale) - liveBoxW.value) / 2f).coerceAtLeast(0f)
                                                val atLeftEdge = curMaxX <= 2f || liveOffsetX.value >= curMaxX - 2f
                                                val isClearHorizontal = abs(totalDx) > 100f && abs(totalDx) > abs(totalDy) * 1.4f
                                                if (isClearHorizontal && totalDx > 0f && startX <= edgeBackThresholdPx && atLeftEdge) {
                                                    goBack()
                                                } else if (curMaxX <= 2f && isClearHorizontal) {
                                                    if (totalDx > 0f) {
                                                        if (livePageIndex.value == 0) {
                                                            goBack()
                                                        } else {
                                                            viewModel.previousPage()
                                                        }
                                                    } else if (livePageIndex.value < livePageCount.value - 1) {
                                                        viewModel.nextPage()
                                                    }
                                                }
                                            }
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                when {
                                    errorText != null -> {
                                        LightText(
                                            text = errorText ?: "Error rendering PDF",
                                            variant = LightTextVariant.Paragraph,
                                            modifier = Modifier.padding(2f.gridUnitsAsDp()),
                                        )
                                    }
                                    renderedPage != null && boxSize.width > 0 && boxSize.height > 0 -> {
                                        val page = renderedPage!!
                                        val baseImageBitmap = remember(page.bitmap) { page.bitmap.asImageBitmap() }
                                        val baseWidthDp = with(density) { baseW.toDp() }
                                        val baseHeightDp = with(density) { baseH.toDp() }

                                        Image(
                                            bitmap = baseImageBitmap,
                                            contentDescription = "PDF Page ${pageIndex + 1}",
                                            contentScale = ContentScale.FillBounds,
                                            colorFilter = if (invertColors) INVERT_COLOR_FILTER else null,
                                            modifier = Modifier
                                                .size(width = baseWidthDp, height = baseHeightDp)
                                                .graphicsLayer(
                                                    scaleX = scale,
                                                    scaleY = scale,
                                                    translationX = offsetX,
                                                    translationY = offsetY,
                                                ),
                                        )

                                        val activeTile = crispTile?.takeIf { tile ->
                                            !isGesturing &&
                                                tile.pageIndex == pageIndex &&
                                                tile.rotationDegrees == page.rotationDegrees &&
                                                abs(tile.scale - scale) < 0.001f &&
                                                abs(tile.offsetX - offsetX) < 0.5f &&
                                                abs(tile.offsetY - offsetY) < 0.5f
                                        }
                                        if (activeTile != null) {
                                            val tileImageBitmap = remember(activeTile.bitmap) { activeTile.bitmap.asImageBitmap() }
                                            Image(
                                                bitmap = tileImageBitmap,
                                                contentDescription = null,
                                                contentScale = ContentScale.FillBounds,
                                                colorFilter = if (invertColors) INVERT_COLOR_FILTER else null,
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                        }
                                    }
                                    isLoading -> {
                                        LightText(text = "Rendering page...", variant = LightTextVariant.Subheading)
                                    }
                                }
                            }
                        }
                    }

                    // Bottom Page Navigation Bar (hidden in Full Screen, always visible during note word selection)
                    if (!hideChrome) {
                        val isTextPaged = isTextMode && !showInlineImageInTextMode && pageMode == ReaderPageMode.PAGED && pagedPages.isNotEmpty()
                        val canGoBack = when {
                            isSelectingNoteWords -> isTextPaged && safeSubPageIndex > 0
                            isTextPaged -> safeSubPageIndex > 0 || hasPrev
                            else -> hasPrev
                        }
                        val canGoForward = when {
                            isSelectingNoteWords -> isTextPaged && safeSubPageIndex < pagedPages.lastIndex
                            isTextPaged -> safeSubPageIndex < pagedPages.lastIndex || hasNext
                            else -> hasNext
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = horizontalPadDp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (canGoBack) {
                                LightText(
                                    text = "← Prev",
                                    variant = LightTextVariant.Detail,
                                    modifier = Modifier
                                        .weight(1f)
                                        .lightClickable {
                                            when {
                                                isSelectingNoteWords -> turnPrevSubPageOnly()
                                                isTextPaged -> turnPrevInTextMode()
                                                else -> viewModel.previousPage()
                                            }
                                        },
                                )
                            } else {
                                Spacer(modifier = Modifier.weight(1f))
                            }

                            if (isTextPaged || pageCount > 0) {
                                PdfFooterProgressText(
                                    isTextPaged = isTextPaged,
                                    isTextMode = isTextMode,
                                    pageIndex = pageIndex,
                                    pageCount = pageCount,
                                    safeSubPageIndex = safeSubPageIndex,
                                    pagedPagesSize = pagedPages.size,
                                    progressMode = progressMode,
                                    excludeBackMatter = excludeBackMatter,
                                    narrativeBounds = narrativeBounds,
                                    readPermille = { readActiveTextPermille() },
                                    onToggleVisibility = { viewModel.toggleProgressVisibility() },
                                )
                            }

                            Box(
                                modifier = Modifier.weight(1f),
                                contentAlignment = Alignment.CenterEnd,
                            ) {
                                if (canGoForward) {
                                    LightText(
                                        text = "Next →",
                                        variant = LightTextVariant.Detail,
                                        modifier = Modifier.lightClickable {
                                            when {
                                                isSelectingNoteWords -> turnNextSubPageOnly()
                                                isTextPaged -> turnNextInTextMode()
                                                else -> viewModel.nextPage()
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                // Floating 1-Tap Full-Screen Quick HUD (zero layout reflow)
                if (hideChrome && showFullScreenHud && !isOverlayOpen) {
                    val activePermille = if (isTextMode) readActiveTextPermille() else 1000
                    val navStats = NarrativeProgressAnalyzer.computeProgress(
                        bounds = narrativeBounds,
                        currentUnitIndex = pageIndex,
                        unitScrollPermille = activePermille,
                        excludeBackMatter = excludeBackMatter,
                        isPdfFixedPages = true,
                    )
                    val activeTotal = if (excludeBackMatter && narrativeBounds.narrativeCount > 0) {
                        narrativeBounds.narrativeCount
                    } else {
                        pageCount
                    }
                    val hudMode = if (progressMode == ReaderProgressMode.HIDDEN) ReaderProgressMode.BOOK else progressMode
                    val statLabel = NarrativeProgressAnalyzer.formatCompactLabel(
                        mode = hudMode,
                        stats = navStats,
                        chapterPercent = (activePermille / 10).coerceIn(0, 100),
                    ) ?: "${navStats.percent}%"
                    val progressSummary = if (isTextMode && pageMode == ReaderPageMode.PAGED && pagedPages.isNotEmpty()) {
                        "P. ${pageIndex + 1}/$activeTotal (${safeSubPageIndex + 1}/${pagedPages.size}) • $statLabel"
                    } else {
                        "Page ${pageIndex + 1}/$activeTotal • $statLabel"
                    }
                    val hudActions = buildList {
                        if (isTextMode) {
                            add(
                                FullScreenHudChipAction(
                                    label = "Page View",
                                    onClick = {
                                        showFullScreenHud = false
                                        viewModel.exitTextMode()
                                    },
                                )
                            )
                            add(
                                FullScreenHudChipAction(
                                    label = pageMode.chipLabel,
                                    highlighted = pageMode == ReaderPageMode.PAGED,
                                    onClick = { viewModel.togglePageMode(readActiveTextPermille()) },
                                )
                            )
                            add(
                                FullScreenHudChipAction(
                                    label = "Font ${fontSize.displayLabel}",
                                    onClick = { viewModel.cycleFontSize(readActiveTextPermille()) },
                                )
                            )
                            if (showInlineImageInTextMode) {
                                add(
                                    FullScreenHudChipAction(
                                        label = if (invertColors) "Inv On" else "Inv Off",
                                        highlighted = invertColors,
                                        onClick = { viewModel.toggleInvert() },
                                    )
                                )
                            }
                        } else {
                            add(
                                FullScreenHudChipAction(
                                    label = "Text Mode",
                                    onClick = {
                                        showFullScreenHud = false
                                        viewModel.enterTextMode()
                                    },
                                )
                            )
                            add(
                                FullScreenHudChipAction(
                                    label = if (invertColors) "Inv On" else "Inv Off",
                                    highlighted = invertColors,
                                    onClick = { viewModel.toggleInvert() },
                                )
                            )
                            add(
                                FullScreenHudChipAction(
                                    label = if (rotationDegrees == 0) "↻" else "${rotationDegrees}°",
                                    highlighted = rotationDegrees != 0,
                                    onClick = { viewModel.rotateClockwise() },
                                )
                            )
                        }
                        add(
                            FullScreenHudChipAction(
                                label = if (wheelControlsEnabled) "Wheel On" else "Wheel Off",
                                highlighted = wheelControlsEnabled,
                                onClick = { viewModel.toggleWheelControls() },
                            )
                        )
                        add(
                            FullScreenHudChipAction(
                                label = "Settings",
                                onClick = {
                                    showFullScreenHud = false
                                    navigateTo(screenFactory = { act -> SettingsScreen(act) })
                                },
                            )
                        )
                    }
                    FullScreenQuickHud(
                        title = bookTitle,
                        progressSummary = progressSummary,
                        isForeground = isForeground,
                        bookmarkPainter = bookmarkPainter,
                        isBookmarked = isNearSavedBookmark,
                        onToggleBookmark = {
                            viewModel.toggleBookmarkAt(
                                scrollPermille = readActiveTextPermille(),
                                visibleSnippet = findVisibleTextSnippet(),
                                existingMatch = matchedBookmark,
                            )
                        },
                        actions = hudActions,
                        onExitFullScreen = {
                            showFullScreenHud = false
                            viewModel.toggleFullScreen()
                        },
                        onDismiss = { showFullScreenHud = false },
                        bookmarkOnLeft = bookmarkOnLeft,
                    )
                }

                // Press-and-Hold Dictionary + Add Note Overlay Card (active in PDF Text Mode)
                if (isOverlayOpen) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(LightThemeTokens.colors.background.copy(alpha = 0.6f))
                            .pointerInput(Unit) {
                                detectTapGestures { viewModel.dismissLookup() }
                            },
                    ) {
                        DictionaryOverlayCard(
                            heldWord = heldWord,
                            lookupEnabled = lookupEnabled,
                            isLookingUp = isLookingUp,
                            result = lookupResult,
                            bookPrimaryDictId = bookPrimaryDictId,
                            onSetBookPrimaryDict = { dictId -> viewModel.setBookPrimaryDictionary(dictId) },
                            onAddNote = { viewModel.startNoteWordSelection() },
                            onEditNote = { note -> viewModel.openExistingNoteEditor(note) },
                            onDismiss = { viewModel.dismissLookup() },
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 14.dp)
                                .pointerInput(Unit) { detectTapGestures {} },
                        )
                    }
                }

                if (readerWheelMenuOpen) {
                    if (readerWheelStep == "JUMP_PAGE") {
                        val safePage = readerWheelJumpPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
                        WheelValueDial(
                            title = "Jump to Page",
                            stepHint = "PDF WHEEL MODE · DIAL",
                            valueText = "Page ${safePage + 1}",
                            subtitle = "of $pageCount",
                            prevLabel = if (safePage > 0) "Page $safePage" else null,
                            nextLabel = if (safePage + 1 < pageCount) "Page ${safePage + 2}" else null,
                            onConfirm = {
                                readerWheelMenuOpen = false
                                readerWheelStep = "MENU"
                                viewModel.openPage(safePage)
                            },
                            onBack = { readerWheelStep = "MENU" },
                            onExit = {
                                readerWheelMenuOpen = false
                                readerWheelStep = "MENU"
                            },
                        )
                    } else {
                        WheelModeScaffold(
                            title = bookTitle,
                            stepHint = "WHEEL MODE · HOLD OR 2× TO EXIT",
                            items = pdfWheelItems,
                            selectedIndex = readerWheelIdx,
                            onSelectIndex = { readerWheelIdx = it },
                            onActivate = { activatePdfWheelItem(it) },
                            onBack = { readerWheelMenuOpen = false },
                            onExit = { readerWheelMenuOpen = false },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PdfFooterProgressText(
    isTextPaged: Boolean,
    isTextMode: Boolean,
    pageIndex: Int,
    pageCount: Int,
    safeSubPageIndex: Int,
    pagedPagesSize: Int,
    progressMode: ReaderProgressMode,
    excludeBackMatter: Boolean,
    narrativeBounds: NarrativeBounds,
    readPermille: () -> Int,
    onToggleVisibility: () -> Unit,
) {
    val centerText by remember(
        isTextPaged,
        isTextMode,
        pageIndex,
        pageCount,
        safeSubPageIndex,
        pagedPagesSize,
        progressMode,
        excludeBackMatter,
        narrativeBounds,
    ) {
        derivedStateOf {
            val activePermille = if (isTextMode) readPermille() else 1000
            val stats = NarrativeProgressAnalyzer.computeProgress(
                bounds = narrativeBounds,
                currentUnitIndex = pageIndex,
                unitScrollPermille = activePermille,
                excludeBackMatter = excludeBackMatter,
                isPdfFixedPages = true,
            )
            val effectiveMode = if (progressMode == ReaderProgressMode.CHAPTER) ReaderProgressMode.BOOK else progressMode
            val compact = NarrativeProgressAnalyzer.formatCompactLabel(
                mode = effectiveMode,
                stats = stats,
                chapterPercent = (activePermille / 10).coerceIn(0, 100),
            )
            if (isTextPaged) {
                if (compact == null) {
                    "${safeSubPageIndex + 1}/$pagedPagesSize"
                } else {
                    "${safeSubPageIndex + 1}/$pagedPagesSize • $compact"
                }
            } else {
                compact ?: "•••"
            }
        }
    }
    LightText(
        text = centerText,
        variant = LightTextVariant.Detail,
        lighten = true,
        modifier = Modifier
            .lightClickable(onClick = onToggleVisibility)
            .padding(horizontal = 10.dp, vertical = 2.dp),
    )
}

@Composable
private fun PdfControlChip(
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
                color = content.copy(alpha = 0.55f),
                shape = RoundedCornerShape(4.dp),
            )
            .lightClickable(onClick = onClick)
            .padding(horizontal = 5.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        LightText(
            text = label,
            variant = LightTextVariant.Detail,
            color = fg,
        )
    }
}
