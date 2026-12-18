package com.setholson.ereader.data

import com.setholson.ereader.db.ReaderDatabase
import com.thelightphone.sdk.EntryPoint
import com.thelightphone.sdk.LightEntryPoint
import com.thelightphone.sdk.LightJob
import com.thelightphone.sdk.LightJobHandler
import com.thelightphone.sdk.LightJobResult
import com.thelightphone.sdk.buildDatabase
import com.thelightphone.toolmanager.ClientLeafNode
import com.thelightphone.toolmanager.ClientToolManifest
import com.thelightphone.toolmanager.FileBrowserSpec
import com.thelightphone.toolmanager.JobSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

const val EREADER_EXPORT_NOTES_JOB_KEY = "export-notes"
const val EREADER_EXPORT_FULL_JOB_KEY = "export-full"

@LightJob(EREADER_EXPORT_NOTES_JOB_KEY)
val ereaderExportNotesJob: LightJobHandler = { ctx, _ ->
    val repo = ReaderRepository.getInstance(
        dbProvider = {
            ctx.buildDatabase(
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
        filesDir = ctx.filesDir,
    )
    EReaderNotesBackup.syncWithDashboard(repo)
    val bookmarks = repo.getAllBookmarksSync()
    val notes = repo.getAllNotesSync()
    val progress = repo.getAllProgressSync()
    val settings = repo.getPortableSettingsSync()
    val zipBytes = EReaderNotesBackup.exportNotesZipBytes(
        bookmarks = bookmarks,
        notes = notes,
        progress = progress,
        settings = settings,
    )
    EReaderNotesBackup.cleanOldExportZips(ctx.filesDir, EREADER_EXPORT_NOTES_JOB_KEY)
    val dateStamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    val fileName = "EReader-NotesBackup-$dateStamp.zip"
    ctx.fileShare.writeBytes("$EREADER_EXPORT_NOTES_JOB_KEY/$fileName", zipBytes)
    LightJobResult.Success(
        outputFilePath = fileName,
        message = "Exported ${notes.size} notes, ${bookmarks.size} bookmarks & reading progress.",
    )
}

@LightJob(EREADER_EXPORT_FULL_JOB_KEY)
val ereaderExportFullJob: LightJobHandler = { ctx, _ ->
    val repo = ReaderRepository.getInstance(
        dbProvider = {
            ctx.buildDatabase(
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
        filesDir = ctx.filesDir,
    )
    EReaderNotesBackup.syncWithDashboard(repo)
    val bookmarks = repo.getAllBookmarksSync()
    val notes = repo.getAllNotesSync()
    val progress = repo.getAllProgressSync()
    val settings = repo.getPortableSettingsSync()
    val dateStamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    val fileName = "EReader-FullBackup-$dateStamp.zip"
    val tempFile = File(ctx.filesDir, ".tmp_$fileName")
    val bookCount = FileOutputStream(tempFile).use { fos ->
        EReaderNotesBackup.writeFullBackupZip(
            output = fos,
            booksDir = repo.booksRootDir,
            bookmarks = bookmarks,
            notes = notes,
            progress = progress,
            settings = settings,
        )
    }
    try {
        EReaderNotesBackup.cleanOldExportZips(ctx.filesDir, EREADER_EXPORT_FULL_JOB_KEY)
        ctx.fileShare.writeBytes("$EREADER_EXPORT_FULL_JOB_KEY/$fileName", tempFile.readBytes())
    } finally {
        tempFile.delete()
    }
    LightJobResult.Success(
        outputFilePath = fileName,
        message = "Exported $bookCount books, ${notes.size} notes, and ${bookmarks.size} bookmarks.",
    )
}

/**
 * Registers E-Reader with the Light Phone Dashboard (Tool Manager) so users can drag and drop
 * DRM-free .epub, .pdf, .txt, and .md books, export/restore complete library + notes bundles,
 * and include both books and notes in LightOS Cloud Backups.
 */
@EntryPoint
object ReaderEntryPoint : LightEntryPoint {

    const val BOOKS_RELATIVE_DIR = "books"
    const val NOTES_BACKUP_RELATIVE_DIR = "notes_backup"
    const val IMPORT_RELATIVE_DIR = "import"

    private val booksSpec = FileBrowserSpec(
        label = "Books (EPUB, PDF, TXT)",
        path = BOOKS_RELATIVE_DIR,
        headerText = "Upload DRM-free .epub, .pdf, .txt, or .md files here from the Light Phone Dashboard. They appear automatically in your E-Reader library and are included in LightOS Cloud Backups.",
    )

    private val notesBackupSpec = FileBrowserSpec(
        label = "Notes & Bookmarks Backup (Auto-Synced)",
        path = NOTES_BACKUP_RELATIVE_DIR,
        headerText = "Automatically updated JSON & Markdown backups of your reading notes, underlines, bookmarks, progress, and per-book dictionaries. Included in LightOS Cloud Backups.",
    )

    private val importSpec = FileBrowserSpec(
        label = "Restore / Import Backup (.zip / .json)",
        path = IMPORT_RELATIVE_DIR,
        headerText = "Upload an E-Reader Full Backup (.zip) or Notes Backup (.json/.zip) from the Light Phone Dashboard to restore books, notes, bookmarks, progress, and settings (duplicates are skipped automatically).",
    )

    private val exportFullJobSpec = JobSpec(
        label = "Export Full Backup (Books + Notes .zip)",
        path = EREADER_EXPORT_FULL_JOB_KEY,
        headerText = "Packages ALL your books, reading notes, underlines, bookmarks, progress, and per-book dictionaries into one portable .zip ready to download from the Light Phone Dashboard.",
        buttonText = "Export Full Backup ZIP",
    )

    private val exportJobSpec = JobSpec(
        label = "Export Notes & Bookmarks (.zip)",
        path = EREADER_EXPORT_NOTES_JOB_KEY,
        headerText = "Packages all reading notes, underlines, bookmarks, progress, and settings (JSON + Markdown) into a lightweight .zip ready to download from the Light Phone Dashboard.",
        buttonText = "Export Notes ZIP",
    )

    private val _libraryRefreshSignal = MutableStateFlow(0L)
    val libraryRefreshSignal: StateFlow<Long> = _libraryRefreshSignal.asStateFlow()

    override fun getToolManagerManifest(): ClientToolManifest {
        return ClientToolManifest(
            title = "E-Reader",
            roots = listOf(
                ClientLeafNode(booksSpec, canBeBackedUp = true),
                ClientLeafNode(notesBackupSpec, canBeBackedUp = true),
                ClientLeafNode(importSpec, canBeBackedUp = false),
                ClientLeafNode(exportFullJobSpec),
                ClientLeafNode(exportJobSpec),
            ),
        )
    }

    fun notifyLibraryChanged() {
        _libraryRefreshSignal.value = System.currentTimeMillis()
    }

    override suspend fun onToolManagerDataUpdate() {
        super.onToolManagerDataUpdate()
        ReaderRepository.peekInstance()?.let { repo ->
            EReaderNotesBackup.syncWithDashboard(repo)
        }
        notifyLibraryChanged()
    }
}
