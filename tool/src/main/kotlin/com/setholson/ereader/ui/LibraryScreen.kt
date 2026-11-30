package com.setholson.ereader.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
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

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val manualRefreshTrigger = MutableStateFlow(0L)
    private var scanJob: Job? = null
    private var bookmarkJob: Job? = null
    private var noteJob: Job? = null

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)

        bookmarkJob?.cancel()
        bookmarkJob = viewModelScope.launch {
            repository.bookmarkCount.collect { count ->
                _bookmarkCount.value = count
            }
        }

        noteJob?.cancel()
        noteJob = viewModelScope.launch {
            repository.noteCount.collect { count ->
                _noteCount.value = count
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
    }

    fun refreshLibrary() {
        manualRefreshTrigger.value = System.currentTimeMillis()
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
        val books by viewModel.books.collectAsState()
        val continueBook by viewModel.continueBook.collectAsState()
        val bookmarkCount by viewModel.bookmarkCount.collectAsState()
        val noteCount by viewModel.noteCount.collectAsState()

        val userBooks = books.filter { !it.isBuiltIn }
        val partition = partitionHomeBooks(
            userBooks = userBooks,
            continueBookId = continueBook?.id,
        )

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
                        modifier = Modifier.padding(bottom = 2.dp),
                    )

                    // Single-screen, zero-scroll Home layout (consistent with Gospel Library)
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = sidePad),
                    ) {
                        var renderedRows = 0

                        // 1. Continue Reading (compact, only when present)
                        continueBook?.let { recent ->
                            renderedRows += 1
                            HomeCompactRow(
                                title = recent.title,
                                topKicker = "CONTINUE",
                                subtitle = null,
                                trailing = formatCompactProgress(recent),
                                onClick = { openBook(recent) },
                                modifier = Modifier.weight(1.05f),
                            )
                            HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                        }

                        // 2. Bookmarks & Notes (compact single-line)
                        val notesMeta = buildList {
                            if (noteCount > 0) add("$noteCount ${if (noteCount == 1) "note" else "notes"}")
                            if (bookmarkCount > 0) add("$bookmarkCount saved")
                        }.joinToString(" · ").ifBlank { null }

                        renderedRows += 1
                        val hasRowsBelowBookmarks = userBooks.isEmpty() ||
                            partition.visibleBooks.isNotEmpty() ||
                            partition.showMoreBooksRow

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
                        if (hasRowsBelowBookmarks) {
                            HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                        }

                        // 3. Books (or Add Books prompt when empty) + "More Books" when overflowed
                        if (userBooks.isEmpty()) {
                            renderedRows += 1
                            HomeCompactRow(
                                title = "Add Books",
                                topKicker = null,
                                subtitle = "Free Classics · Wi-Fi Upload",
                                trailing = null,
                                onClick = { openAddBooks(AddBooksTab.CLASSICS) },
                                modifier = Modifier.weight(1.05f),
                            )
                        } else {
                            partition.visibleBooks.forEachIndexed { idx, book ->
                                renderedRows += 1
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
                                    onClick = { openBook(book) },
                                    modifier = Modifier.weight(if (authorSub != null) 1.02f else 0.95f),
                                )
                                val hasNext = idx < partition.visibleBooks.lastIndex || partition.showMoreBooksRow
                                if (hasNext) {
                                    HorizontalDivider(thickness = 0.5.dp, color = dividerColor)
                                }
                            }

                            if (partition.showMoreBooksRow) {
                                renderedRows += 1
                                HomeCompactRow(
                                    title = "More Books",
                                    topKicker = null,
                                    subtitle = null,
                                    trailing = "All ${userBooks.size} books",
                                    onClick = {
                                        navigateTo(screenFactory = { act ->
                                            AllBooksScreen(act)
                                        })
                                    },
                                    modifier = Modifier.weight(0.95f),
                                )
                            }
                        }

                        // Keep identical crisp row height even when fewer than 7 rows exist
                        val emptySlots = (HOME_MAX_TOTAL_ROWS - renderedRows).coerceAtLeast(0)
                        if (emptySlots > 0) {
                            Spacer(modifier = Modifier.weight(emptySlots.toFloat()))
                        }

                        Spacer(modifier = Modifier.height(4.dp))
                    }
                }
            }
        }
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

    override val viewModelClass: Class<LibraryViewModel>
        get() = LibraryViewModel::class.java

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
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick),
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

private fun formatCompactProgress(book: LibraryBook): String {
    if (book.progressPercent > 0) return "${book.progressPercent}%"
    val unit = if (book.format == BookFormat.PDF) "Page" else "Ch."
    return "$unit ${book.currentPosition + 1}"
}
