package com.setholson.ereader.ui

import android.view.KeyEvent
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.setholson.ereader.data.EReaderBackupMirrorStatus
import com.setholson.ereader.data.EReaderNotesBackup
import com.setholson.ereader.data.ReaderEntryPoint
import com.setholson.ereader.data.ReaderRepository
import com.setholson.ereader.data.TextBookParser
import com.setholson.ereader.db.ReaderDatabase
import com.setholson.ereader.model.BookFormat
import com.setholson.ereader.model.DictionaryPack
import com.setholson.ereader.model.LibraryBook
import com.setholson.ereader.model.ReaderPageMode
import com.setholson.ereader.model.ReaderProgressMode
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
import com.thelightphone.sdk.ui.LightThemeColors
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsViewModel(
    private val repository: ReaderRepository,
) : LightViewModel<Unit>() {

    private val _pdfDarkInvert = MutableStateFlow(true)
    val pdfDarkInvert: StateFlow<Boolean> = _pdfDarkInvert.asStateFlow()

    private val _pageMode = MutableStateFlow(ReaderPageMode.SCROLL)
    val pageMode: StateFlow<ReaderPageMode> = _pageMode.asStateFlow()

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

    private val _progressMode = MutableStateFlow(ReaderProgressMode.BOOK)
    val progressMode: StateFlow<ReaderProgressMode> = _progressMode.asStateFlow()

    private val _excludeBackMatter = MutableStateFlow(true)
    val excludeBackMatter: StateFlow<Boolean> = _excludeBackMatter.asStateFlow()

    private val _dictCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val dictCounts: StateFlow<Map<String, Int>> = _dictCounts.asStateFlow()

    private val _primaryDictId = MutableStateFlow<String?>(null)
    val primaryDictId: StateFlow<String?> = _primaryDictId.asStateFlow()

    private val _onlineDictEnabled = MutableStateFlow(false)
    val onlineDictEnabled: StateFlow<Boolean> = _onlineDictEnabled.asStateFlow()

    private val _downloadingPackId = MutableStateFlow<String?>(null)
    val downloadingPackId: StateFlow<String?> = _downloadingPackId.asStateFlow()

    private val _dictProgress = MutableStateFlow<String?>(null)
    val dictProgress: StateFlow<String?> = _dictProgress.asStateFlow()

    private val _errorText = MutableStateFlow<String?>(null)
    val errorText: StateFlow<String?> = _errorText.asStateFlow()

    private val _userBooks = MutableStateFlow<List<LibraryBook>>(emptyList())
    val userBooks: StateFlow<List<LibraryBook>> = _userBooks.asStateFlow()

    private val _bookDictOverrides = MutableStateFlow<Map<String, String>>(emptyMap())
    val bookDictOverrides: StateFlow<Map<String, String>> = _bookDictOverrides.asStateFlow()

    private val _backupStatus = MutableStateFlow(EReaderBackupMirrorStatus())
    val backupStatus: StateFlow<EReaderBackupMirrorStatus> = _backupStatus.asStateFlow()

    private val _backupSyncing = MutableStateFlow(false)
    val backupSyncing: StateFlow<Boolean> = _backupSyncing.asStateFlow()

    private val _backupStatusMessage = MutableStateFlow<String?>(null)
    val backupStatusMessage: StateFlow<String?> = _backupStatusMessage.asStateFlow()

    private var settingsJob: Job? = null
    private var wheelJob: Job? = null
    private var wheelInvertJob: Job? = null
    private var countsJob: Job? = null
    private var booksJob: Job? = null
    private var bookDictsJob: Job? = null

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        refreshBackupStatus()

        settingsJob?.cancel()
        settingsJob = viewModelScope.launch {
            combine(
                repository.pdfDarkInvertFlow,
                repository.primaryDictIdFlow,
                repository.onlineDictEnabledFlow,
                repository.pageModeFlow,
                repository.wheelControlsEnabledFlow,
            ) { pdfInv, primaryId, onlineOn, mode, wheelOn ->
                SettingsUiSnapshot(pdfInv, primaryId, onlineOn, mode, wheelOn)
            }.collect { snap ->
                _pdfDarkInvert.value = snap.pdfDarkInvert
                _primaryDictId.value = snap.primaryDictId
                _onlineDictEnabled.value = snap.onlineDictEnabled
                _pageMode.value = snap.pageMode
                _wheelControlsEnabled.value = snap.wheelControlsEnabled
            }
        }

        wheelJob?.cancel()
        wheelJob = viewModelScope.launch {
            combine(
                repository.wheelSensitivityFlow,
                repository.wheelSpinAccelerationFlow,
                repository.bookmarkOnLeftFlow,
                repository.progressModeFlow,
                repository.excludeBackMatterFlow,
            ) { sens, accel, bookmarkLeft, progMode, excludeBm ->
                listOf(sens, accel, bookmarkLeft, progMode, excludeBm)
            }.collect { vals ->
                _wheelSensitivity.value = vals[0] as WheelSensitivity
                _wheelSpinAcceleration.value = vals[1] as Boolean
                _bookmarkOnLeft.value = vals[2] as Boolean
                _progressMode.value = vals[3] as ReaderProgressMode
                _excludeBackMatter.value = vals[4] as Boolean
            }
        }

        wheelInvertJob?.cancel()
        wheelInvertJob = viewModelScope.launch {
            repository.wheelInvertedFlow.collect { _wheelInverted.value = it }
        }

        countsJob?.cancel()
        countsJob = viewModelScope.launch {
            repository.dictCountsFlow.collect { _dictCounts.value = it }
        }

        booksJob?.cancel()
        booksJob = viewModelScope.launch {
            combine(
                repository.allProgress,
                ReaderEntryPoint.libraryRefreshSignal,
            ) { progress, _ -> progress }.collect { progress ->
                _userBooks.value = repository.scanLibrary(progress).filter { !it.isBuiltIn }
                _backupStatus.value = EReaderNotesBackup.getMirrorStatus(repository)
            }
        }

        bookDictsJob?.cancel()
        bookDictsJob = viewModelScope.launch {
            repository.bookPrimaryDictOverridesFlow.collect { _bookDictOverrides.value = it }
        }
    }

    fun togglePdfDarkInvert() {
        val next = !_pdfDarkInvert.value
        _pdfDarkInvert.value = next
        viewModelScope.launch {
            repository.setPdfDarkInvert(next)
        }
    }

    fun togglePageMode() {
        val next = _pageMode.value.toggle()
        _pageMode.value = next
        viewModelScope.launch {
            repository.setPageMode(next)
        }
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

    fun toggleBookmarkSide() {
        val next = !_bookmarkOnLeft.value
        _bookmarkOnLeft.value = next
        viewModelScope.launch {
            repository.setBookmarkOnLeft(next)
        }
    }

    fun cycleProgressMode() {
        val next = _progressMode.value.next()
        _progressMode.value = next
        viewModelScope.launch {
            repository.setProgressMode(next)
        }
    }

    fun toggleExcludeBackMatter() {
        val next = !_excludeBackMatter.value
        _excludeBackMatter.value = next
        viewModelScope.launch {
            repository.setExcludeBackMatter(next)
        }
    }

    fun downloadPack(pack: DictionaryPack) {
        if (_downloadingPackId.value != null) return
        viewModelScope.launch {
            _downloadingPackId.value = pack.id
            _errorText.value = null
            _dictProgress.value = "Connecting..."
            val result = repository.downloadDictionaryPack(pack) { msg ->
                _dictProgress.value = msg
            }
            result.onFailure {
                _errorText.value = "Couldn't download ${pack.displayName}. Check Wi-Fi and try again."
            }
            _downloadingPackId.value = null
            _dictProgress.value = null
        }
    }

    fun removePack(pack: DictionaryPack) {
        if (_downloadingPackId.value != null) return
        viewModelScope.launch {
            _errorText.value = null
            repository.removeDictionaryPack(pack)
        }
    }

    fun setPrimary(pack: DictionaryPack) {
        viewModelScope.launch {
            repository.setPrimaryDictionary(pack)
        }
    }

    fun cycleBookFavoriteDict(bookId: String) {
        val counts = _dictCounts.value
        val onlineOn = _onlineDictEnabled.value
        val installed = DictionaryPack.entries.filter { pack ->
            if (pack.isOnlineAutoCache) onlineOn else (counts[pack.id] ?: 0) > 0
        }
        val cycle: List<String?> = listOf(null) + installed.map { it.id }
        if (cycle.size <= 1) return
        val current = _bookDictOverrides.value[bookId]
        val idx = cycle.indexOf(current)
        val next = cycle[(idx + 1) % cycle.size]
        _bookDictOverrides.value = if (next == null) {
            _bookDictOverrides.value - bookId
        } else {
            _bookDictOverrides.value + (bookId to next)
        }
        viewModelScope.launch {
            repository.setBookPrimaryDictId(bookId, next)
        }
    }

    fun deleteBook(book: LibraryBook) {
        viewModelScope.launch {
            repository.deleteBook(book.id)
            _userBooks.value = _userBooks.value.filterNot { it.id == book.id }
            refreshBackupStatus()
        }
    }

    fun refreshBackupStatus() {
        viewModelScope.launch {
            _backupStatus.value = EReaderNotesBackup.getMirrorStatus(repository)
        }
    }

    fun syncDashboardBackupNow() {
        if (_backupSyncing.value) return
        viewModelScope.launch {
            _backupSyncing.value = true
            try {
                val res = EReaderNotesBackup.syncWithDashboard(repository)
                if (res.booksRestored > 0) {
                    ReaderEntryPoint.notifyLibraryChanged()
                }
                val status = EReaderNotesBackup.getMirrorStatus(repository)
                _backupStatus.value = status
                _backupStatusMessage.value = if (res.hasChanges) {
                    res.summaryText()
                } else {
                    "Synced for Light Dashboard (${status.countsSummary()})"
                }
            } finally {
                _backupSyncing.value = false
            }
        }
    }
}

class SettingsScreen(
    sealedActivity: SealedLightActivity,
) : LightScreen<Unit, SettingsViewModel>(sealedActivity) {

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

    override val viewModelClass: Class<SettingsViewModel>
        get() = SettingsViewModel::class.java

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

    override fun createViewModel() = SettingsViewModel(repository)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val isForeground by isForegroundFlow.collectAsState()
        val pdfDarkInvert by viewModel.pdfDarkInvert.collectAsState()
        val pageMode by viewModel.pageMode.collectAsState()
        val wheelControlsEnabled by viewModel.wheelControlsEnabled.collectAsState()
        val wheelSensitivity by viewModel.wheelSensitivity.collectAsState()
        val wheelSpinAcceleration by viewModel.wheelSpinAcceleration.collectAsState()
        val wheelInverted by viewModel.wheelInverted.collectAsState()
        val bookmarkOnLeft by viewModel.bookmarkOnLeft.collectAsState()
        val progressMode by viewModel.progressMode.collectAsState()
        val excludeBackMatter by viewModel.excludeBackMatter.collectAsState()
        val dictCounts by viewModel.dictCounts.collectAsState()
        val primaryDictId by viewModel.primaryDictId.collectAsState()
        val onlineDictEnabled by viewModel.onlineDictEnabled.collectAsState()
        val downloadingPackId by viewModel.downloadingPackId.collectAsState()
        val dictProgress by viewModel.dictProgress.collectAsState()
        val errorText by viewModel.errorText.collectAsState()
        val userBooks by viewModel.userBooks.collectAsState()
        val bookDictOverrides by viewModel.bookDictOverrides.collectAsState()
        val backupStatus by viewModel.backupStatus.collectAsState()
        val backupSyncing by viewModel.backupSyncing.collectAsState()
        val backupStatusMessage by viewModel.backupStatusMessage.collectAsState()

        val isDark = themeColors == LightThemeColors.Dark

        LightTheme(colors = themeColors) {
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
                            onClick = { goBack() },
                        ),
                        center = LightTopBarCenter.Text("Settings"),
                        isForeground = isForeground,
                        modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
                    )

                    LightScrollView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(start = 1.5f.gridUnitsAsDp()),
                    ) {
                        val rightPad = 1.5f.gridUnitsAsDp()
                        Spacer(modifier = Modifier.height(10.dp))

                        errorText?.let { err ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = rightPad, bottom = 14.dp)
                                    .border(
                                        width = 1.dp,
                                        color = LightThemeTokens.colors.content,
                                        shape = RoundedCornerShape(4.dp),
                                    )
                                    .padding(10.dp),
                            ) {
                                LightText(text = err, variant = LightTextVariant.Detail)
                            }
                        }

                        // 1. APPEARANCE
                        LightText(
                            text = "APPEARANCE",
                            variant = LightTextVariant.Detail,
                            lighten = true,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = rightPad, bottom = 10.dp)
                                .border(
                                    width = 1.dp,
                                    color = LightThemeTokens.colors.content.copy(alpha = 0.4f),
                                    shape = RoundedCornerShape(4.dp),
                                )
                                .lightClickable { LightThemeController.toggle() }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                LightText(
                                    text = if (isDark) "Dark Theme" else "Light Theme",
                                    variant = LightTextVariant.Subheading,
                                )
                                LightText(
                                    text = if (isDark) "Tap to switch to Light Theme" else "Tap to switch to Dark Theme",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            SettingsPill(
                                label = if (isDark) "Light" else "Dark",
                                highlighted = false,
                                onClick = { LightThemeController.toggle() },
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = rightPad, bottom = 10.dp)
                                .border(
                                    width = 1.dp,
                                    color = LightThemeTokens.colors.content.copy(alpha = 0.4f),
                                    shape = RoundedCornerShape(4.dp),
                                )
                                .lightClickable { viewModel.togglePageMode() }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                LightText(
                                    text = "Reading Format: ${pageMode.label}",
                                    variant = LightTextVariant.Subheading,
                                )
                                LightText(
                                    text = if (pageMode == ReaderPageMode.PAGED) {
                                        "Swipe on words to turn pages like a book. Double-tap for full screen."
                                    } else {
                                        "Continuous scroll through chapters. Double-tap for full screen."
                                    },
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            SettingsPill(
                                label = pageMode.chipLabel,
                                highlighted = pageMode == ReaderPageMode.PAGED,
                                onClick = { viewModel.togglePageMode() },
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = rightPad, bottom = 10.dp)
                                .border(
                                    width = 1.dp,
                                    color = LightThemeTokens.colors.content.copy(alpha = 0.4f),
                                    shape = RoundedCornerShape(4.dp),
                                )
                                .lightClickable { viewModel.toggleBookmarkSide() }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                LightText(
                                    text = if (bookmarkOnLeft) "Bookmark Button: Left" else "Bookmark Button: Right",
                                    variant = LightTextVariant.Subheading,
                                )
                                LightText(
                                    text = if (bookmarkOnLeft) {
                                        "Bookmark sits next to Back / Exit on the left. Tap to move to the right."
                                    } else {
                                        "Bookmark sits on the top-right corner. Tap to move to the left."
                                    },
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            SettingsPill(
                                label = if (bookmarkOnLeft) "Left" else "Right",
                                highlighted = false,
                                onClick = { viewModel.toggleBookmarkSide() },
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = rightPad, bottom = 10.dp)
                                .border(
                                    width = 1.dp,
                                    color = LightThemeTokens.colors.content.copy(alpha = 0.4f),
                                    shape = RoundedCornerShape(4.dp),
                                )
                                .lightClickable { viewModel.cycleProgressMode() }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                LightText(
                                    text = "Reading Progress: ${progressMode.label}",
                                    variant = LightTextVariant.Subheading,
                                )
                                LightText(
                                    text = "Choose % read, Time Left, Pages Left, Chapter %, or Off. Tap the progress bar while reading to cycle.",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            SettingsPill(
                                label = progressMode.label,
                                highlighted = progressMode != ReaderProgressMode.HIDDEN,
                                onClick = { viewModel.cycleProgressMode() },
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = rightPad, bottom = 10.dp)
                                .border(
                                    width = 1.dp,
                                    color = LightThemeTokens.colors.content.copy(alpha = 0.4f),
                                    shape = RoundedCornerShape(4.dp),
                                )
                                .lightClickable { viewModel.toggleExcludeBackMatter() }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                LightText(
                                    text = "True Narrative Progress",
                                    variant = LightTextVariant.Subheading,
                                )
                                LightText(
                                    text = if (excludeBackMatter) {
                                        "On — excludes Index, Endnotes, Bibliography, Glossary & Appendices from % / time / pages left."
                                    } else {
                                        "Off — includes back-matter notes, indexes, and appendices in progress."
                                    },
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            SettingsPill(
                                label = if (excludeBackMatter) "On" else "Off",
                                highlighted = excludeBackMatter,
                                onClick = { viewModel.toggleExcludeBackMatter() },
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = rightPad, bottom = 10.dp)
                                .border(
                                    width = 1.dp,
                                    color = LightThemeTokens.colors.content.copy(alpha = 0.4f),
                                    shape = RoundedCornerShape(4.dp),
                                )
                                .lightClickable { viewModel.toggleWheelControls() }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                LightText(
                                    text = "Brightness Wheel Controls",
                                    variant = LightTextVariant.Subheading,
                                )
                                LightText(
                                    text = if (wheelControlsEnabled) {
                                        "Click = next, 2× = prev page/chapter, hold wheel = Wheel Menu. Scroll mode: turn wheel smoothly."
                                    } else {
                                        "Off — wheel turns stay set to LightOS brightness. (Hold wheel opens Wheel Menu; flashlight disabled in-app.)"
                                    },
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            SettingsPill(
                                label = if (wheelControlsEnabled) "On" else "Off",
                                highlighted = wheelControlsEnabled,
                                onClick = { viewModel.toggleWheelControls() },
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = rightPad, bottom = 10.dp)
                                .border(
                                    width = 1.dp,
                                    color = LightThemeTokens.colors.content.copy(alpha = 0.4f),
                                    shape = RoundedCornerShape(4.dp),
                                )
                                .lightClickable { viewModel.cycleWheelSensitivity() }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                LightText(
                                    text = "Wheel Sensitivity",
                                    variant = LightTextVariant.Subheading,
                                )
                                LightText(
                                    text = "${wheelSensitivity.label} (${wheelSensitivity.stepDp.toInt()}dp/tick). Tap to adjust precision.",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            SettingsPill(
                                label = wheelSensitivity.shortLabel,
                                highlighted = false,
                                onClick = { viewModel.cycleWheelSensitivity() },
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = rightPad, bottom = 10.dp)
                                .border(
                                    width = 1.dp,
                                    color = LightThemeTokens.colors.content.copy(alpha = 0.4f),
                                    shape = RoundedCornerShape(4.dp),
                                )
                                .lightClickable { viewModel.toggleWheelSpinAcceleration() }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                LightText(
                                    text = "Spin-to-Fly Acceleration",
                                    variant = LightTextVariant.Subheading,
                                )
                                LightText(
                                    text = if (wheelSpinAcceleration) {
                                        "On — slow clicks stay pinpoint; continuous spinning accelerates cleanly across long chapters."
                                    } else {
                                        "Off — constant step per tick regardless of spin speed."
                                    },
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            SettingsPill(
                                label = if (wheelSpinAcceleration) "On" else "Off",
                                highlighted = wheelSpinAcceleration,
                                onClick = { viewModel.toggleWheelSpinAcceleration() },
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = rightPad, bottom = 10.dp)
                                .border(
                                    width = 1.dp,
                                    color = LightThemeTokens.colors.content.copy(alpha = 0.4f),
                                    shape = RoundedCornerShape(4.dp),
                                )
                                .lightClickable { viewModel.toggleWheelInverted() }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                LightText(
                                    text = "Invert Wheel Direction",
                                    variant = LightTextVariant.Subheading,
                                )
                                LightText(
                                    text = if (wheelInverted) {
                                        "Inverted — turning the wheel up scrolls down, turning down scrolls up."
                                    } else {
                                        "Standard — turning the wheel up scrolls up, turning down scrolls down."
                                    },
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            SettingsPill(
                                label = if (wheelInverted) "On" else "Off",
                                highlighted = wheelInverted,
                                onClick = { viewModel.toggleWheelInverted() },
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = rightPad, bottom = 18.dp)
                                .border(
                                    width = 1.dp,
                                    color = LightThemeTokens.colors.content.copy(alpha = 0.4f),
                                    shape = RoundedCornerShape(4.dp),
                                )
                                .lightClickable { viewModel.togglePdfDarkInvert() }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                LightText(
                                    text = "Auto-Invert PDFs in Dark Mode",
                                    variant = LightTextVariant.Subheading,
                                )
                                LightText(
                                    text = "Turns white PDF pages into OLED black when Dark Theme is on.",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            SettingsPill(
                                label = if (pdfDarkInvert) "On" else "Off",
                                highlighted = pdfDarkInvert,
                                onClick = { viewModel.togglePdfDarkInvert() },
                            )
                        }

                        // 2. PRESS-AND-HOLD DICTIONARIES (Multiple Downloadable Packs)
                        LightText(
                            text = "PRESS-AND-HOLD DICTIONARIES",
                            variant = LightTextVariant.Detail,
                            lighten = true,
                            modifier = Modifier.padding(bottom = 4.dp),
                        )
                        LightText(
                            text = "Download one or more dictionaries. Press and hold any word while reading EPUB/TXT books to look it up.",
                            variant = LightTextVariant.Detail,
                            lighten = true,
                            modifier = Modifier.padding(end = rightPad, bottom = 10.dp),
                        )

                        DictionaryPack.entries.forEach { pack ->
                            val count = dictCounts[pack.id] ?: 0
                            val isInstalled = if (pack.isOnlineAutoCache) onlineDictEnabled else count > 0
                            val isPrimary = isInstalled && primaryDictId == pack.id
                            val isDownloading = downloadingPackId == pack.id
                            val busyOther = downloadingPackId != null && !isDownloading

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = rightPad, bottom = 10.dp)
                                    .border(
                                        width = if (isPrimary) 1.5.dp else 1.dp,
                                        color = LightThemeTokens.colors.content.copy(alpha = if (isPrimary) 0.9f else 0.35f),
                                        shape = RoundedCornerShape(4.dp),
                                    )
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        val titleText = if (isPrimary) "${pack.displayName} ★" else pack.displayName
                                        LightText(
                                            text = titleText,
                                            variant = LightTextVariant.Subheading,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val statusText = when {
                                            isDownloading -> dictProgress ?: "Downloading..."
                                            pack.isOnlineAutoCache && isInstalled -> {
                                                val cachedStr = NumberFormat.getNumberInstance(Locale.US).format(count)
                                                "Enabled • $cachedStr words cached offline"
                                            }
                                            isInstalled -> {
                                                val formatted = NumberFormat.getNumberInstance(Locale.US).format(count)
                                                "Installed • $formatted entries" + if (isPrimary) " • Default" else ""
                                            }
                                            else -> "${pack.sizeHint} • ${pack.description}"
                                        }
                                        LightText(
                                            text = statusText,
                                            variant = LightTextVariant.Detail,
                                            lighten = !isDownloading,
                                            modifier = Modifier.padding(top = 3.dp),
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.height(8.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    when {
                                        isDownloading -> {
                                            SettingsPill("Downloading...", highlighted = false, onClick = {})
                                        }
                                        isInstalled -> {
                                            if (!isPrimary) {
                                                SettingsPill("Set Default", highlighted = true) {
                                                    viewModel.setPrimary(pack)
                                                }
                                            } else {
                                                SettingsPill("Default", highlighted = true, onClick = {})
                                            }
                                            SettingsPill(
                                                label = if (pack.isOnlineAutoCache) "Turn Off" else "Remove",
                                                highlighted = false,
                                            ) { viewModel.removePack(pack) }
                                        }
                                        busyOther -> {
                                            SettingsPill("Please wait...", highlighted = false, onClick = {})
                                        }
                                        else -> {
                                            SettingsPill(
                                                label = if (pack.isOnlineAutoCache) "Enable" else "Download",
                                                highlighted = pack == DictionaryPack.MODERN_WORDSET,
                                            ) { viewModel.downloadPack(pack) }
                                        }
                                    }
                                }
                            }
                        }

                        // 2b. FAVORITE DICTIONARY BY BOOK
                        if (userBooks.isNotEmpty()) {
                            val installedDictCount = DictionaryPack.entries.count { pack ->
                                if (pack.isOnlineAutoCache) onlineDictEnabled else (dictCounts[pack.id] ?: 0) > 0
                            }
                            LightText(
                                text = "FAVORITE DICTIONARY BY BOOK",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(top = 6.dp, bottom = 4.dp),
                            )
                            LightText(
                                text = if (installedDictCount > 0) {
                                    "Tap any book to pick its favorite dictionary (or tap ☆ Book inside a word definition while reading)."
                                } else {
                                    "Download or enable a dictionary above to assign per-book favorites."
                                },
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(end = rightPad, bottom = 8.dp),
                            )

                            userBooks.forEach { book ->
                                val overrideId = bookDictOverrides[book.id]
                                val overridePack = DictionaryPack.fromId(overrideId)
                                val pillLabel = overridePack?.shortName ?: "Default"
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = rightPad, bottom = 8.dp)
                                        .border(
                                            width = 1.dp,
                                            color = LightThemeTokens.colors.content.copy(
                                                alpha = if (overridePack != null) 0.85f else 0.35f,
                                            ),
                                            shape = RoundedCornerShape(4.dp),
                                        )
                                        .lightClickable {
                                            if (installedDictCount > 0) {
                                                viewModel.cycleBookFavoriteDict(book.id)
                                            }
                                        }
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        LightText(
                                            text = book.title,
                                            variant = LightTextVariant.Paragraph,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (book.author.isNotBlank()) {
                                            LightText(
                                                text = book.author,
                                                variant = LightTextVariant.Detail,
                                                lighten = true,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    SettingsPill(
                                        label = pillLabel,
                                        highlighted = overridePack != null,
                                        onClick = {
                                            if (installedDictCount > 0) {
                                                viewModel.cycleBookFavoriteDict(book.id)
                                            }
                                        },
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        // 3. LIGHT PHONE DASHBOARD & CLOUD BACKUP
                        LightText(
                            text = "BOOKS, BACKUP & RESTORE",
                            variant = LightTextVariant.Detail,
                            lighten = true,
                            modifier = Modifier.padding(bottom = 6.dp),
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = rightPad, bottom = 10.dp)
                                .border(
                                    width = 1.dp,
                                    color = LightThemeTokens.colors.content.copy(
                                        alpha = if (backupStatus.hasPendingImport) 0.9f else 0.4f
                                    ),
                                    shape = RoundedCornerShape(4.dp),
                                )
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    LightText(
                                        text = "Light Phone Dashboard",
                                        variant = LightTextVariant.Subheading,
                                    )
                                    val syncedLine = buildString {
                                        append(backupStatus.countsSummary())
                                        if (backupStatus.hasPendingImport) {
                                            append(" · Import ready")
                                        } else {
                                            backupStatus.lastSyncedEpochMs?.let { ts ->
                                                val fmt = SimpleDateFormat("MMM d, h:mm a", Locale.US)
                                                append(" · Synced ${fmt.format(Date(ts))}")
                                            }
                                        }
                                    }
                                    LightText(
                                        text = syncedLine,
                                        variant = LightTextVariant.Detail,
                                        modifier = Modifier.padding(top = 3.dp),
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                SettingsPill(
                                    label = when {
                                        backupSyncing -> "Syncing…"
                                        backupStatus.hasPendingImport -> "Import"
                                        else -> "Sync Now"
                                    },
                                    highlighted = backupStatus.hasPendingImport,
                                    onClick = { viewModel.syncDashboardBackupNow() },
                                )
                            }
                            LightText(
                                text = "Open Light Phone Dashboard (Tool Manager → E-Reader) to upload books, export a Full Backup or Notes ZIP, or drop a backup into Restore / Import. Books & notes are also included in LightOS Cloud Backups.",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                            backupStatusMessage?.let { msg ->
                                LightText(
                                    text = "• $msg",
                                    variant = LightTextVariant.Detail,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }
                        }

                        // 3b. DESKTOP STUDY STUDIO & WI-FI UPLOAD
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = rightPad, bottom = 18.dp)
                                .border(
                                    width = 1.dp,
                                    color = LightThemeTokens.colors.content.copy(alpha = 0.7f),
                                    shape = RoundedCornerShape(4.dp),
                                )
                                .lightClickable {
                                    navigateTo(screenFactory = { act ->
                                        AddBooksScreen(act, initialTab = AddBooksTab.WIFI)
                                    })
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                LightText(
                                    text = "Desktop Study Studio",
                                    variant = LightTextVariant.Subheading,
                                )
                                LightText(
                                    text = "Read books, take full keyboard notes, underline passages, and upload or back up books in any computer browser over Wi-Fi.",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            SettingsPill("Open", highlighted = true) {
                                navigateTo(screenFactory = { act ->
                                    AddBooksScreen(act, initialTab = AddBooksTab.WIFI)
                                })
                            }
                        }

                        // 4. QUICK GUIDE
                        LightText(
                            text = "QUICK GUIDE",
                            variant = LightTextVariant.Detail,
                            lighten = true,
                            modifier = Modifier.padding(bottom = 6.dp),
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = rightPad, bottom = 18.dp)
                                .border(
                                    width = 1.dp,
                                    color = LightThemeTokens.colors.content.copy(alpha = 0.4f),
                                    shape = RoundedCornerShape(4.dp),
                                )
                                .lightClickable {
                                    navigateTo(screenFactory = { act ->
                                        TextReaderScreen(
                                            sealedActivity = act,
                                            bookId = TextBookParser.WELCOME_GUIDE_ID,
                                            bookFormat = BookFormat.GUIDE,
                                            initialChapter = null,
                                        )
                                    })
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                LightText(
                                    text = "E-Reader Quick Guide",
                                    variant = LightTextVariant.Subheading,
                                )
                                LightText(
                                    text = "How to add books, highlight, take notes & use full-screen mode.",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            SettingsPill("Read", highlighted = false) {
                                navigateTo(screenFactory = { act ->
                                    TextReaderScreen(
                                        sealedActivity = act,
                                        bookId = TextBookParser.WELCOME_GUIDE_ID,
                                        bookFormat = BookFormat.GUIDE,
                                        initialChapter = null,
                                    )
                                })
                            }
                        }

                        // 5. MANAGE BOOKS
                        if (userBooks.isNotEmpty()) {
                            LightText(
                                text = "MANAGE BOOKS (${userBooks.size})",
                                variant = LightTextVariant.Detail,
                                lighten = true,
                                modifier = Modifier.padding(bottom = 8.dp),
                            )

                            userBooks.forEach { book ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = rightPad, bottom = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        LightText(
                                            text = book.title,
                                            variant = LightTextVariant.Paragraph,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        LightText(
                                            text = "${book.format.badge} • ${formatFileSize(book.fileSizeBytes)}",
                                            variant = LightTextVariant.Detail,
                                            lighten = true,
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    SettingsPill("Delete", false) { viewModel.deleteBook(book) }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(18.dp))
                    }
                }
            }
        }
    }
}

private data class SettingsUiSnapshot(
    val pdfDarkInvert: Boolean,
    val primaryDictId: String?,
    val onlineDictEnabled: Boolean,
    val pageMode: ReaderPageMode,
    val wheelControlsEnabled: Boolean,
)

@Composable
private fun SettingsPill(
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
                color = content.copy(alpha = 0.75f),
                shape = RoundedCornerShape(4.dp),
            )
            .lightClickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        LightText(text = label, variant = LightTextVariant.Detail, color = fg)
    }
}
