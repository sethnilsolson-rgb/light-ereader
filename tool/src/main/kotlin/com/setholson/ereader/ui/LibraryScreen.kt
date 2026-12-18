package com.setholson.ereader.ui

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.setholson.ereader.data.EReaderNotesBackup
import com.setholson.ereader.data.ReaderEntryPoint
import com.setholson.ereader.data.ReaderRepository
import com.setholson.ereader.db.BookProgressEntity
import com.setholson.ereader.db.ReaderDatabase
import com.setholson.ereader.model.BookFormat
import com.setholson.ereader.model.LibraryBook
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.buildDatabase
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.designVerticalPxToSp
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

internal const val HOME_MAX_TOTAL_ROWS = 7

internal data class HomeBookPartition(
    val visibleBooks: List<LibraryBook>,
    val overflowCount: Int,
) {
    val showMoreBooksRow: Boolean get() = overflowCount > 0
}

/**
 * Partitions user books for the zero-scroll Home screen (matching Gospel Library's 7-row rhythm).
 * Excludes [continueBookId] when shown in Continue Reading to avoid duplication, and clumps
 * overflow books into a single "More Books" row once total rows would exceed [HOME_MAX_TOTAL_ROWS].
 */
internal fun partitionHomeBooks(
    userBooks: List<LibraryBook>,
    continueBookId: String?,
): HomeBookPartition {
    val hasContinue = continueBookId != null
    val shelfBooks = if (hasContinue) {
        userBooks.filterNot { it.id == continueBookId }
    } else {
        userBooks
    }
    // Fixed rows above the shelf: Continue (0 or 1) + Bookmarks & Notes (1)
    val maxShelfSlots = (HOME_MAX_TOTAL_ROWS - (if (hasContinue) 1 else 0) - 1).coerceAtLeast(1)
    return if (shelfBooks.size <= maxShelfSlots) {
        HomeBookPartition(
            visibleBooks = shelfBooks,
            overflowCount = 0,
        )
    } else {
        val visibleCount = (maxShelfSlots - 1).coerceAtLeast(1)
        HomeBookPartition(
            visibleBooks = shelfBooks.take(visibleCount),
            overflowCount = shelfBooks.size - visibleCount,
        )
    }
}

class LibraryViewModel(
    private val repository: ReaderRepository,
) : LightViewModel<Unit>() {

    private val _books = MutableStateFlow<List<LibraryBook>>(emptyList())
    val books: StateFlow<List<LibraryBook>> = _books.asStateFlow()

    private val _continueBook = MutableStateFlow<LibraryBook?>(null)
    val continueBook: StateFlow<LibraryBook?> = _continueBook.asStateFlow()

    private val _bookmarkCount = MutableStateFlow(0)
    val bookmarkCount: StateFlow<Int> = _bookmarkCount.asStateFlow()

    private val _noteCount = MutableStateFlow(0)
    val noteCount: StateFlow<Int> = _noteCount.asStateFlow()

    private val _continueBookNoteCount = MutableStateFlow(0)
    val continueBookNoteCount: StateFlow<Int> = _continueBookNoteCount.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _wheelSensitivity = MutableStateFlow(WheelSensitivity.BALANCED)
    val wheelSensitivity: StateFlow<WheelSensitivity> = _wheelSensitivity.asStateFlow()

    private val manualRefreshTrigger = MutableStateFlow(0L)
    private var scanJob: Job? = null
    private var bookmarkJob: Job? = null
    private var noteJob: Job? = null
    private var wheelJob: Job? = null

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)

        viewModelScope.launch {
            EReaderNotesBackup.processUsbImportFolder(repository)
            EReaderNotesBackup.syncSharedBackupMirror(repository)
        }

        bookmarkJob?.cancel()
        bookmarkJob = viewModelScope.launch {
            repository.bookmarkCount.collect { count ->
                _bookmarkCount.value = count
            }
        }

        noteJob?.cancel()
        noteJob = viewModelScope.launch {
            combine(
                repository.allNotes,
                _continueBook,
            ) { notes, active ->
                notes.size to (if (active == null) 0 else notes.count { it.bookId == active.id })
            }.collect { (total, activeCount) ->
                _noteCount.value = total
                _continueBookNoteCount.value = activeCount
            }
        }

        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            combine(
                repository.allProgress,
                ReaderEntryPoint.libraryRefreshSignal,
                manualRefreshTrigger,
            ) { progress, _, _ -> progress }.collect { progress ->
                rescan(progress)
            }
        }

        wheelJob?.cancel()
        wheelJob = viewModelScope.launch {
            combine(
                repository.wheelSensitivityFlow,
                repository.wheelInvertedFlow,
            ) { sens, _ -> sens }.collect { _wheelSensitivity.value = it }
        }
    }

    fun setWheelSensitivity(sensitivity: WheelSensitivity) {
        _wheelSensitivity.value = sensitivity
        viewModelScope.launch { repository.setWheelSensitivity(sensitivity) }
    }

    fun refreshLibrary() {
        manualRefreshTrigger.value = System.currentTimeMillis()
    }

    fun loadChapterTitles(book: LibraryBook, onLoaded: (List<String>) -> Unit) {
        viewModelScope.launch {
            val titles = repository.loadTextBook(book.id)
                .map { parsed -> parsed.chapters.map { it.title } }
                .getOrDefault(emptyList())
            onLoaded(titles)
        }
    }

    private suspend fun rescan(progress: List<BookProgressEntity>) {
        _isScanning.value = true
        val scanned = repository.scanLibrary(progress)
        _books.value = scanned
        _continueBook.value = scanned
            .filter { !it.isBuiltIn && it.lastReadAt != null }
            .maxByOrNull { it.lastReadAt ?: 0L }
        _isScanning.value = false
    }
}

@InitialScreen
class LibraryScreen(
    sealedActivity: SealedLightActivity,
) : LightScreen<Unit, LibraryViewModel>(sealedActivity) {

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

    override val viewModelClass: Class<LibraryViewModel>
        get() = LibraryViewModel::class.java

    private val isForegroundFlow = MutableStateFlow(true)
    private val wheelBridge = WheelHardwareBridge()

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (wheelBridge.onKeyDown(keyCode, event)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean {
        if (wheelBridge.onKeyMultiple(keyCode, repeatCount)) return true
        return super.onKeyMultiple(keyCode, repeatCount, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (wheelBridge.onKeyUp(keyCode)) return true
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

    override fun createViewModel() = LibraryViewModel(repository)

    private fun openBook(book: LibraryBook, startPosition: Int? = null) {
        if (book.format == BookFormat.PDF) {
            navigateTo(screenFactory = { act ->
                PdfReaderScreen(
                    sealedActivity = act,
                    bookId = book.id,
                    bookTitle = book.title,
                    initialPage = startPosition,
                )
            })
        } else {
            navigateTo(screenFactory = { act ->
                TextReaderScreen(
                    sealedActivity = act,
                    bookId = book.id,
                    bookFormat = book.format,
                    initialChapter = startPosition,
                )
            })
        }
    }

    private fun openAddBooks(tab: AddBooksTab) {
        navigateTo(screenFactory = { act ->
            AddBooksScreen(act, initialTab = tab)
        })
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val isForeground by isForegroundFlow.collectAsState()
        val books by viewModel.books.collectAsState()
        val continueBook by viewModel.continueBook.collectAsState()
        val bookmarkCount by viewModel.bookmarkCount.collectAsState()
        val noteCount by viewModel.noteCount.collectAsState()
        val continueBookNoteCount by viewModel.continueBookNoteCount.collectAsState()
        val wheelSensitivity by viewModel.wheelSensitivity.collectAsState()
        var loadingToc by remember { mutableStateOf(false) }

        // Double-click Wheel Mode state (persists into Reader)
        val wheelModeActive by WheelModeSession.active.collectAsState()
        var wheelStep by remember { mutableStateOf("HOME") } // HOME, BOOKS, CHAPTERS, SENSITIVITY
        var wheelSelectedIdx by remember { mutableIntStateOf(0) }
        var wheelSelectedBook by remember { mutableStateOf<LibraryBook?>(null) }
        var wheelBookChapters by remember { mutableStateOf<List<String>>(emptyList()) }
        var wheelSensitivityDraftIdx by remember { mutableIntStateOf(wheelSensitivity.ordinal) }

        val userBooks = books.filter { !it.isBuiltIn }
        LaunchedEffect(wheelModeActive) {
            wheelBridge.captureTurns = wheelModeActive
        }

        val wheelItems: List<WheelDialItem> = when (wheelStep) {
            "BOOKS" -> userBooks.map { b ->
                WheelDialItem(
                    id = "book_${b.id}",
                    title = b.title,
                    subtitle = b.author.takeIf { it.isNotBlank() } ?: b.format.badge,
                    trailing = if (b.progressPercent > 0) "${b.progressPercent}%" else b.format.badge,
                )
            } + WheelDialItem(id = "back", title = "‹ Back", trailing = "Home")
            "CHAPTERS" -> buildList {
                val b = wheelSelectedBook
                if (b != null) {
                    add(
                        WheelDialItem(
                            id = "resume_book",
                            title = "Resume Reading",
                            subtitle = if (b.progressPercent > 0) "${b.progressPercent}% read" else "Open where you left off",
                            trailing = "›",
                        )
                    )
                }
                wheelBookChapters.forEachIndexed { idx, title ->
                    add(
                        WheelDialItem(
                            id = "ch_$idx",
                            title = title.ifBlank { "Chapter ${idx + 1}" },
                            trailing = "#${idx + 1}",
                        )
                    )
                }
                add(WheelDialItem(id = "back", title = "‹ Back", trailing = "Library"))
            }
            else -> buildList {
                continueBook?.let { recent ->
                    add(
                        WheelDialItem(
                            id = "continue",
                            title = "Continue Reading",
                            subtitle = recent.title,
                            trailing = if (recent.progressPercent > 0) "${recent.progressPercent}%" else "›",
                        )
                    )
                }
                add(
                    WheelDialItem(
                        id = "books",
                        title = "Browse Library",
                        subtitle = "${userBooks.size} ${if (userBooks.size == 1) "book" else "books"}",
                        trailing = "›",
                    )
                )
                add(
                    WheelDialItem(
                        id = "bookmarks",
                        title = "Bookmarks & Notes",
                        subtitle = "$noteCount notes · $bookmarkCount saved",
                        trailing = "›",
                    )
                )
                add(
                    WheelDialItem(
                        id = "classics",
                        title = "Free Classics",
                        subtitle = "19 offline books",
                        trailing = "›",
                    )
                )
                add(
                    WheelDialItem(
                        id = "wifi",
                        title = "Wi-Fi Transfer",
                        subtitle = "Upload EPUB, PDF, or TXT",
                        trailing = "›",
                    )
                )
                add(
                    WheelDialItem(
                        id = "sensitivity",
                        title = "Wheel Sensitivity",
                        subtitle = "Adjust scroll precision",
                        trailing = wheelSensitivity.shortLabel,
                    )
                )
                add(
                    WheelDialItem(
                        id = "settings",
                        title = "Settings",
                        subtitle = "Format, wheel & dictionaries",
                        trailing = "›",
                    )
                )
            }
        }

        fun wheelGoBack() {
            when (wheelStep) {
                "CHAPTERS" -> {
                    wheelStep = "BOOKS"
                    wheelSelectedIdx = 0
                }
                "BOOKS", "SENSITIVITY" -> {
                    wheelStep = "HOME"
                    wheelSelectedIdx = 0
                }
                else -> WheelModeSession.set(false)
            }
        }

        fun activateWheelItem(item: WheelDialItem) {
            if (item.id == "back") {
                wheelGoBack()
                return
            }
            when (wheelStep) {
                "HOME" -> when (item.id) {
                    "continue" -> continueBook?.let {
                        wheelStep = "HOME"
                        openBook(it)
                    }
                    "books" -> {
                        wheelStep = "BOOKS"
                        wheelSelectedIdx = 0
                    }
                    "bookmarks" -> {
                        WheelModeSession.set(false)
                        navigateTo(screenFactory = { act -> BookmarksScreen(act) })
                    }
                    "classics" -> {
                        WheelModeSession.set(false)
                        openAddBooks(AddBooksTab.CLASSICS)
                    }
                    "wifi" -> {
                        WheelModeSession.set(false)
                        openAddBooks(AddBooksTab.WIFI)
                    }
                    "sensitivity" -> {
                        wheelSensitivityDraftIdx = wheelSensitivity.ordinal
                        wheelStep = "SENSITIVITY"
                    }
                    "settings" -> {
                        WheelModeSession.set(false)
                        navigateTo(screenFactory = { act -> SettingsScreen(act) })
                    }
                }
                "BOOKS" -> {
                    val bookId = item.id.removePrefix("book_")
                    val chosen = userBooks.firstOrNull { it.id == bookId } ?: return
                    if (chosen.format == BookFormat.PDF) {
                        wheelStep = "HOME"
                        openBook(chosen)
                    } else {
                        wheelSelectedBook = chosen
                        wheelBookChapters = emptyList()
                        wheelStep = "CHAPTERS"
                        wheelSelectedIdx = 0
                        viewModel.loadChapterTitles(chosen) { titles ->
                            wheelBookChapters = titles
                        }
                    }
                }
                "CHAPTERS" -> {
                    val chosen = wheelSelectedBook ?: return
                    if (item.id == "resume_book") {
                        wheelStep = "HOME"
                        openBook(chosen)
                    } else {
                        val idx = item.id.removePrefix("ch_").toIntOrNull() ?: 0
                        wheelStep = "HOME"
                        openBook(chosen, startPosition = idx)
                    }
                }
            }
        }

        WheelGestureEffect(
            bridge = wheelBridge,
            onTurnUp = {
                if (!wheelModeActive) return@WheelGestureEffect
                if (wheelStep == "SENSITIVITY") {
                    wheelSensitivityDraftIdx = (wheelSensitivityDraftIdx - 1).coerceAtLeast(0)
                } else if (wheelItems.isNotEmpty()) {
                    wheelSelectedIdx = (wheelSelectedIdx - 1).coerceAtLeast(0)
                }
            },
            onTurnDown = {
                if (!wheelModeActive) return@WheelGestureEffect
                if (wheelStep == "SENSITIVITY") {
                    wheelSensitivityDraftIdx = (wheelSensitivityDraftIdx + 1).coerceAtMost(WheelSensitivity.entries.lastIndex)
                } else if (wheelItems.isNotEmpty()) {
                    wheelSelectedIdx = (wheelSelectedIdx + 1).coerceAtMost(wheelItems.lastIndex)
                }
            },
            onSingleClick = {
                if (!wheelModeActive) return@WheelGestureEffect
                if (wheelStep == "SENSITIVITY") {
                    val picked = WheelSensitivity.entries[wheelSensitivityDraftIdx.coerceIn(0, WheelSensitivity.entries.lastIndex)]
                    viewModel.setWheelSensitivity(picked)
                    wheelStep = "HOME"
                    wheelSelectedIdx = 0
                } else {
                    wheelItems.getOrNull(wheelSelectedIdx.coerceIn(0, (wheelItems.size - 1).coerceAtLeast(0)))
                        ?.let { activateWheelItem(it) }
                }
            },
            onDoubleClick = {
                val next = WheelModeSession.toggle()
                if (next) {
                    wheelStep = "HOME"
                    wheelSelectedIdx = 0
                }
            },
        )
        val shelfBooks = if (continueBook != null) {
            userBooks.filterNot { it.id == continueBook?.id }
        } else {
            userBooks
        }
        // Keep the top screen clean & roomy (5 rows total matching Gospel Library's Hybrid Home),
        // and place every remaining book + Add Books right below the subtle peek divider.
        val maxTopShelf = if (continueBook != null) 3 else 4
        val aboveFoldBooks = shelfBooks.take(maxTopShelf)
        val belowFoldBooks = shelfBooks.drop(maxTopShelf)

        // Expand Continue Reading into a rich hero card whenever there is comfortable room (<= 2 shelf books)
        val expandedContinue = continueBook != null &&
            belowFoldBooks.isEmpty() &&
            aboveFoldBooks.size <= 2

        val homeScrollState = rememberScrollState()
        val coroutineScope = rememberCoroutineScope()
        val density = LocalDensity.current

        LightTheme(colors = themeColors) {
            val content = LightThemeTokens.colors.content
            val dividerColor = content.copy(alpha = 0.16f)
            val sidePad = 1.5f.gridUnitsAsDp()

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background)
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    BatteryTopBar(
                        leftButton = LightBarButton.LightIcon(
                            icon = LightIcons.ADD,
                            contentDescription = "Add Books",
                            onClick = { openAddBooks(AddBooksTab.CLASSICS) },
                        ),
                        center = LightTopBarCenter.Text("E-Reader"),
                        rightButton = LightBarButton.LightIcon(
                            icon = LightIcons.SETTINGS,
                            contentDescription = "Settings",
                            onClick = {
                                navigateTo(screenFactory = { act ->
                                    SettingsScreen(act)
                                })
                            },
                        ),
                        isForeground = isForeground,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )

                    val notesMeta = buildList {
                        if (noteCount > 0) add("$noteCount ${if (noteCount == 1) "note" else "notes"}")
                        if (bookmarkCount > 0) add("$bookmarkCount saved")
                    }.joinToString(" · ").ifBlank { null }

                    if (userBooks.isEmpty()) {
                        // Empty library: natural-height Add Books hero (never clips) + Bookmarks & Notes
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(horizontal = sidePad),
                        ) {
                            EmptyLibraryHero(
                                onOpenClassics = { openAddBooks(AddBooksTab.CLASSICS) },
                                onOpenWifi = { openAddBooks(AddBooksTab.WIFI) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp, bottom = 10.dp),
                            )

                            HorizontalDivider(thickness = 0.5.dp, color = dividerColor)

                            HomeCompactRow(
                                title = "Bookmarks & Notes",
                                topKicker = null,
                                subtitle = null,
                                trailing = notesMeta,
                                onClick = {
                                    navigateTo(screenFactory = { act -> BookmarksScreen(act) })
                                },
                                modifier = Modifier.weight(1f),
                            )

                            Spacer(modifier = Modifier.height(6.dp))
                        }
                    } else {
                        // Hybrid Home: pinned top screen above the fold + subtle peek divider +
                        // direct smooth scroll into the rest of the library & Add Books.
                        BoxWithConstraints(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        ) {
                            val peekHeight = 40.dp
                            val aboveFoldHeight = (maxHeight - peekHeight).coerceAtLeast(240.dp)
                            val scrollToLibraryPx = with(density) { aboveFoldHeight.roundToPx() }
                            val showScrollCue by remember(scrollToLibraryPx) {
                                derivedStateOf { homeScrollState.value < scrollToLibraryPx / 2 }
                            }

                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(homeScrollState)
                                    .padding(horizontal = sidePad),
                            ) {
                                // Top Screen (zero scroll needed for active reading & top shelf)
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(aboveFoldHeight),
                                ) {
                                    // 1. Continue Reading (natural height when expanded so buttons can NEVER clip)
                                    continueBook?.let { recent ->
                                        if (expandedContinue) {
                                            ExpandedContinueCard(
                                                book = recent,
                                                bookNoteCount = continueBookNoteCount,
                                                loadingContents = loadingToc,
                                                onResume = { openBook(recent) },
                                                onOpenContents = {
                                                    if (recent.format == BookFormat.PDF) {
                                                        openBook(recent, startPosition = 0)
                                                    } else if (!loadingToc) {
                                                        loadingToc = true
                                                        viewModel.loadChapterTitles(recent) { titles ->
                                                            loadingToc = false
                                                            if (titles.isNotEmpty()) {
                                                                navigateTo(
                                                                    screenFactory = { act ->
                                                                        TocScreen(
                                                                            sealedActivity = act,
                                                                            bookTitle = recent.title,
                                                                            chapterTitles = titles,
                                                                            currentChapterIndex = recent.currentPosition,
                                                                        )
                                                                    },
                                                                    resultCallback = { selectedIdx ->
                                                                        openBook(recent, startPosition = selectedIdx)
                                                                    },
                                                                )
                                                            } else {
                                                                openBook(recent)
                                                            }
                                                        }
                                                    }
                                                },
                                                onOpenNotes = {
                                                    navigateTo(screenFactory = { act ->
                                                        if (continueBookNoteCount > 0) {
                                                            BookmarksScreen(
                                                                sealedActivity = act,
                                                                initialBookId = recent.id,
                                                                initialBookTitle = recent.title,
                                                            )
                                                        } else {
                                                            BookmarksScreen(act)
                                                        }
                                                    })
                                                },
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(top = 4.dp, bottom = 8.dp),
                                            )
                                        } else {
                                            CompactContinueRow(
                                                book = recent,
                                                onClick = { openBook(recent) },
                                                modifier = Modifier.weight(1.25f),
                                            )
                                        }
                                        HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                                    }

                                    // 2. Bookmarks & Notes (consistent 1-line row matching Gospel Library)
                                    HomeCompactRow(
                                        title = "Bookmarks & Notes",
                                        topKicker = null,
                                        subtitle = null,
                                        trailing = notesMeta,
                                        onClick = {
                                            navigateTo(screenFactory = { act ->
                                                BookmarksScreen(act)
                                            })
                                        },
                                        modifier = Modifier.weight(0.95f),
                                    )
                                    if (aboveFoldBooks.isNotEmpty()) {
                                        HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                                    }

                                    // 3. Top shelf books (prominent when few, crisp when full)
                                    val roomyShelf = aboveFoldBooks.size <= 2 && belowFoldBooks.isEmpty()
                                    aboveFoldBooks.forEachIndexed { idx, book ->
                                        val trailingLabel = if (book.progressPercent > 0) {
                                            "${book.progressPercent}%"
                                        } else {
                                            book.format.badge
                                        }
                                        val authorSub = book.author.takeIf { it.isNotBlank() }
                                        HomeCompactRow(
                                            title = book.title,
                                            topKicker = null,
                                            subtitle = authorSub,
                                            trailing = trailingLabel,
                                            useSubheading = roomyShelf,
                                            progressPercent = if (roomyShelf && book.progressPercent > 0) book.progressPercent else null,
                                            onClick = { openBook(book) },
                                            modifier = Modifier.weight(if (roomyShelf) 1.1f else 1.0f),
                                        )
                                        if (idx < aboveFoldBooks.lastIndex) {
                                            HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                                        }
                                    }
                                }

                                // Subtle Peek Divider & Cue at bottom edge of screen 1
                                HorizontalDivider(
                                    thickness = 1.dp,
                                    color = content.copy(alpha = 0.32f),
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(peekHeight)
                                        .lightClickable {
                                            coroutineScope.launch {
                                                homeScrollState.animateScrollTo(scrollToLibraryPx)
                                            }
                                        },
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    LightText(
                                        text = if (belowFoldBooks.isNotEmpty()) {
                                            "ALL BOOKS (${userBooks.size})"
                                        } else {
                                            "ADD & BROWSE"
                                        },
                                        variant = LightTextVariant.Superfine,
                                        lighten = true,
                                    )
                                    LightText(
                                        text = if (showScrollCue) {
                                            "Scroll ↓"
                                        } else if (belowFoldBooks.isNotEmpty()) {
                                            "${belowFoldBooks.size} more · Add Books"
                                        } else {
                                            "Classics & Wi-Fi"
                                        },
                                        variant = LightTextVariant.Superfine,
                                        lighten = true,
                                    )
                                }

                                // Full Library directly below (every remaining book, 1 tap to read)
                                belowFoldBooks.forEachIndexed { idx, book ->
                                    BookRowItem(
                                        book = book,
                                        onClick = { openBook(book) },
                                    )
                                    if (idx < belowFoldBooks.lastIndex) {
                                        HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                                    }
                                }

                                if (belowFoldBooks.isNotEmpty()) {
                                    HorizontalDivider(
                                        thickness = 0.5.dp,
                                        color = content.copy(alpha = 0.24f),
                                        modifier = Modifier.padding(top = 4.dp),
                                    )
                                    LightText(
                                        text = "ADD BOOKS",
                                        variant = LightTextVariant.Superfine,
                                        lighten = true,
                                        modifier = Modifier.padding(top = 12.dp, bottom = 2.dp),
                                    )
                                }

                                HomeLibraryActionRow(
                                    title = "Free Classics",
                                    subtitle = "19 offline public-domain books",
                                    trailing = "›",
                                    onClick = { openAddBooks(AddBooksTab.CLASSICS) },
                                )
                                HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                                HomeLibraryActionRow(
                                    title = "Upload via Wi-Fi / USB",
                                    subtitle = "Transfer EPUB, PDF & TXT books",
                                    trailing = "›",
                                    onClick = { openAddBooks(AddBooksTab.WIFI) },
                                )

                                Spacer(modifier = Modifier.height(20.dp))
                            }
                        }
                    }
                }

                if (wheelModeActive) {
                    if (wheelStep == "SENSITIVITY") {
                        val entries = WheelSensitivity.entries
                        val safeIdx = wheelSensitivityDraftIdx.coerceIn(0, entries.lastIndex)
                        val cur = entries[safeIdx]
                        WheelValueDial(
                            title = "Wheel Sensitivity",
                            stepHint = "E-READER · STEP 2 OF 2",
                            valueText = cur.label,
                            subtitle = "${cur.stepDp.toInt()} dp per tick",
                            prevLabel = entries.getOrNull(safeIdx - 1)?.label,
                            nextLabel = entries.getOrNull(safeIdx + 1)?.label,
                            onConfirm = {
                                viewModel.setWheelSensitivity(cur)
                                wheelStep = "HOME"
                                wheelSelectedIdx = 0
                            },
                            onBack = { wheelGoBack() },
                            onExit = { WheelModeSession.set(false) },
                        )
                    } else {
                        val headerTitle = when (wheelStep) {
                            "BOOKS" -> "Library"
                            "CHAPTERS" -> wheelSelectedBook?.title ?: "Chapters"
                            else -> "E-Reader"
                        }
                        val stepHint = when (wheelStep) {
                            "BOOKS" -> "WHEEL MODE · PICK A BOOK"
                            "CHAPTERS" -> "WHEEL MODE · PICK CHAPTER"
                            else -> "WHEEL MODE · 2× TO EXIT"
                        }
                        WheelModeScaffold(
                            title = headerTitle,
                            stepHint = stepHint,
                            items = wheelItems,
                            selectedIndex = wheelSelectedIdx,
                            onSelectIndex = { wheelSelectedIdx = it },
                            onActivate = { activateWheelItem(it) },
                            onBack = { wheelGoBack() },
                            onExit = { WheelModeSession.set(false) },
                            emptyText = "No books in library yet.\nPress 2× to exit.",
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyLibraryHero(
    onOpenClassics: () -> Unit,
    onOpenWifi: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val content = LightThemeTokens.colors.content
    Column(
        modifier = modifier
            .fillMaxWidth()
            .border(
                width = 1.dp,
                color = content.copy(alpha = 0.28f),
                shape = RoundedCornerShape(6.dp),
            )
            .padding(horizontal = 14.dp, vertical = 14.dp),
    ) {
        LightText(
            text = "YOUR LIBRARY",
            variant = LightTextVariant.Superfine,
            lighten = true,
        )
        Spacer(modifier = Modifier.height(6.dp))
        LightText(
            text = "Add Your First Book",
            variant = LightTextVariant.Subheading,
        )
        Spacer(modifier = Modifier.height(4.dp))
        LightText(
            text = "Browse 19 free offline classics or transfer your own EPUB, PDF, and TXT books over Wi-Fi.",
            variant = LightTextVariant.Detail,
            lighten = true,
        )
        Spacer(modifier = Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HomeActionButton(
                label = "Free Classics",
                filled = true,
                onClick = onOpenClassics,
                modifier = Modifier.weight(1f),
            )
            HomeActionButton(
                label = "Wi-Fi Upload",
                filled = false,
                onClick = onOpenWifi,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ExpandedContinueCard(
    book: LibraryBook,
    bookNoteCount: Int,
    loadingContents: Boolean,
    onResume: () -> Unit,
    onOpenContents: () -> Unit,
    onOpenNotes: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val content = LightThemeTokens.colors.content
    val progressFraction = (book.progressPercent.coerceIn(0, 100) / 100f)
    val contentsLabel = when {
        loadingContents -> "Loading…"
        book.format == BookFormat.PDF -> "Page 1"
        else -> "Contents"
    }
    val notesLabel = if (bookNoteCount > 0) "Notes ($bookNoteCount)" else "Notes"

    Column(
        modifier = modifier
            .fillMaxWidth()
            .border(
                width = 1.dp,
                color = content.copy(alpha = 0.28f),
                shape = RoundedCornerShape(6.dp),
            )
            .lightClickable(onClick = onResume)
            .padding(horizontal = 12.dp, vertical = 11.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            LightText(
                text = "CONTINUE READING",
                variant = LightTextVariant.Superfine,
                lighten = true,
            )
            FormatBadge(book.format.badge)
        }
        Spacer(modifier = Modifier.height(4.dp))
        LightText(
            text = book.title,
            variant = LightTextVariant.Subheading,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (book.author.isNotBlank()) {
            LightText(
                text = book.author,
                variant = LightTextVariant.Superfine,
                lighten = true,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            LightText(
                text = formatDetailedPosition(book),
                variant = LightTextVariant.Superfine,
                lighten = true,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            formatLastReadRelative(book.lastReadAt)?.let { rel ->
                LightText(
                    text = rel,
                    variant = LightTextVariant.Superfine,
                    lighten = true,
                    maxLines = 1,
                )
            }
        }
        Spacer(modifier = Modifier.height(5.dp))
        MonochromeProgressBar(fraction = progressFraction)
        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            HomeActionButton(
                label = "Continue",
                filled = true,
                onClick = onResume,
                modifier = Modifier.weight(1f),
            )
            HomeActionButton(
                label = contentsLabel,
                filled = false,
                onClick = onOpenContents,
                modifier = Modifier.weight(1f),
            )
            HomeActionButton(
                label = notesLabel,
                filled = false,
                onClick = onOpenNotes,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun CompactContinueRow(
    book: LibraryBook,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            LightText(
                text = "CONTINUE",
                variant = LightTextVariant.Superfine,
                lighten = true,
            )
            LightText(
                text = formatDetailedPosition(book),
                variant = LightTextVariant.Superfine,
                lighten = true,
                maxLines = 1,
            )
        }
        LightText(
            text = book.title,
            variant = LightTextVariant.Paragraph,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 1.dp),
        )
        Spacer(modifier = Modifier.height(4.dp))
        MonochromeProgressBar(fraction = book.progressPercent.coerceIn(0, 100) / 100f)
    }
}

@Composable
private fun MonochromeProgressBar(
    fraction: Float,
    modifier: Modifier = Modifier,
) {
    val content = LightThemeTokens.colors.content
    val clamped = fraction.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(2.5.dp)
            .background(content.copy(alpha = 0.18f), RoundedCornerShape(2.dp)),
    ) {
        if (clamped > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clamped.coerceAtLeast(0.03f))
                    .fillMaxHeight()
                    .background(content, RoundedCornerShape(2.dp)),
            )
        }
    }
}

@Composable
private fun HomeActionButton(
    label: String,
    filled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val content = LightThemeTokens.colors.content
    val bg = if (filled) content else LightThemeTokens.colors.background
    val fg = if (filled) LightThemeTokens.colors.background else content
    Box(
        modifier = modifier
            .background(bg, RoundedCornerShape(5.dp))
            .border(
                width = 1.dp,
                color = content.copy(alpha = if (filled) 1f else 0.55f),
                shape = RoundedCornerShape(5.dp),
            )
            .lightClickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        LightText(
            text = label,
            variant = LightTextVariant.Superfine,
            lineHeight = 18f.designVerticalPxToSp(),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

class AllBooksScreen(
    sealedActivity: SealedLightActivity,
) : LightScreen<Unit, LibraryViewModel>(sealedActivity) {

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

    private val isForegroundFlow = MutableStateFlow(true)

    override val viewModelClass: Class<LibraryViewModel>
        get() = LibraryViewModel::class.java

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        if (isWheelButtonKey(keyCode)) true else super.onKeyDown(keyCode, event)

    override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean =
        if (isWheelButtonKey(keyCode)) true else super.onKeyMultiple(keyCode, repeatCount, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (isWheelButtonKey(keyCode)) true else super.onKeyUp(keyCode, event)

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

    override fun createViewModel() = LibraryViewModel(repository)

    private fun openBook(book: LibraryBook) {
        if (book.format == BookFormat.PDF) {
            navigateTo(screenFactory = { act ->
                PdfReaderScreen(
                    sealedActivity = act,
                    bookId = book.id,
                    bookTitle = book.title,
                    initialPage = null,
                )
            })
        } else {
            navigateTo(screenFactory = { act ->
                TextReaderScreen(
                    sealedActivity = act,
                    bookId = book.id,
                    bookFormat = book.format,
                    initialChapter = null,
                )
            })
        }
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val isForeground by isForegroundFlow.collectAsState()
        val books by viewModel.books.collectAsState()
        val isScanning by viewModel.isScanning.collectAsState()
        val userBooks = books.filter { !it.isBuiltIn }

        LightTheme(colors = themeColors) {
            val content = LightThemeTokens.colors.content
            val sidePad = 1.5f.gridUnitsAsDp()

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background)
                    .swipeToBack { goBack() },
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    BatteryTopBar(
                        leftButton = LightBarButton.LightIcon(
                            icon = LightIcons.BACK,
                            contentDescription = "Back",
                            onClick = { goBack() },
                        ),
                        center = LightTopBarCenter.Text("Books (${userBooks.size})"),
                        rightButton = LightBarButton.LightIcon(
                            icon = LightIcons.ADD,
                            contentDescription = "Add Books",
                            onClick = {
                                navigateTo(screenFactory = { act ->
                                    AddBooksScreen(act, initialTab = AddBooksTab.CLASSICS)
                                })
                            },
                        ),
                        isForeground = isForeground,
                        modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
                    )

                    LightScrollView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(start = sidePad),
                    ) {
                        Spacer(modifier = Modifier.height(6.dp))

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = sidePad, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            LightText(
                                text = "ALL BOOKS",
                                variant = LightTextVariant.Superfine,
                                lighten = true,
                            )
                            LightText(
                                text = if (isScanning) "Scanning…" else "Refresh",
                                variant = LightTextVariant.Superfine,
                                lighten = true,
                                modifier = Modifier.lightClickable { viewModel.refreshLibrary() },
                            )
                        }

                        userBooks.forEachIndexed { idx, book ->
                            BookRowItem(
                                book = book,
                                onClick = { openBook(book) },
                                modifier = Modifier.padding(end = sidePad),
                            )
                            if (idx < userBooks.lastIndex) {
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = content.copy(alpha = 0.16f),
                                    modifier = Modifier.padding(end = sidePad),
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(18.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeCompactRow(
    title: String,
    topKicker: String?,
    subtitle: String?,
    trailing: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    useSubheading: Boolean = false,
    progressPercent: Int? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.Center,
            ) {
                if (!topKicker.isNullOrBlank()) {
                    LightText(
                        text = topKicker,
                        variant = LightTextVariant.Superfine,
                        lighten = true,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                LightText(
                    text = title,
                    variant = if (useSubheading) LightTextVariant.Subheading else LightTextVariant.Paragraph,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    LightText(
                        text = subtitle,
                        variant = LightTextVariant.Superfine,
                        lighten = true,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
            }
            if (!trailing.isNullOrBlank()) {
                Spacer(modifier = Modifier.width(8.dp))
                LightText(
                    text = trailing,
                    variant = LightTextVariant.Superfine,
                    lighten = true,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (progressPercent != null && progressPercent > 0) {
            Spacer(modifier = Modifier.height(5.dp))
            MonochromeProgressBar(fraction = progressPercent / 100f)
        }
    }
}

@Composable
private fun BookRowItem(
    book: LibraryBook,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            LightText(
                text = book.title,
                variant = LightTextVariant.Paragraph,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val detailParts = buildList {
                if (book.author.isNotBlank()) add(book.author)
                if (book.progressPercent > 0) add("${book.progressPercent}%")
            }
            if (detailParts.isNotEmpty()) {
                LightText(
                    text = detailParts.joinToString(" · "),
                    variant = LightTextVariant.Superfine,
                    lighten = true,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        FormatBadge(book.format.badge)
    }
}

@Composable
private fun HomeLibraryActionRow(
    title: String,
    subtitle: String?,
    trailing: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            LightText(
                text = title,
                variant = LightTextVariant.Paragraph,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                LightText(
                    text = subtitle,
                    variant = LightTextVariant.Superfine,
                    lighten = true,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        if (!trailing.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(8.dp))
            LightText(
                text = trailing,
                variant = LightTextVariant.Superfine,
                lighten = true,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun FormatBadge(label: String) {
    Box(
        modifier = Modifier
            .border(
                width = 1.dp,
                color = LightThemeTokens.colors.content.copy(alpha = 0.45f),
                shape = RoundedCornerShape(3.dp),
            )
            .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        LightText(
            text = label,
            variant = LightTextVariant.Superfine,
            lighten = true,
        )
    }
}

internal fun formatDetailedPosition(book: LibraryBook): String {
    val unit = if (book.format == BookFormat.PDF) "Page" else "Ch."
    val current = book.currentPosition + 1
    val total = book.totalPositions.coerceAtLeast(1)
    return if (book.progressPercent > 0) {
        "$unit $current of $total · ${book.progressPercent}%"
    } else {
        "$unit $current of $total"
    }
}

internal fun formatLastReadRelative(lastReadAt: Long?, nowMs: Long = System.currentTimeMillis()): String? {
    if (lastReadAt == null || lastReadAt <= 0L) return null
    val diffMs = (nowMs - lastReadAt).coerceAtLeast(0L)
    val minutes = diffMs / 60_000L
    val hours = diffMs / 3_600_000L
    val days = diffMs / 86_400_000L
    return when {
        minutes < 2L -> "Just now"
        minutes < 60L -> "${minutes}m ago"
        hours < 24L -> "${hours}h ago"
        days == 1L -> "Yesterday"
        days < 14L -> "${days}d ago"
        else -> null
    }
}
