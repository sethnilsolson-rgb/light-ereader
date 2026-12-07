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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

const val EREADER_EXPORT_NOTES_JOB_KEY = "export-notes"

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
    val bookmarks = repo.getAllBookmarksSync()
    val notes = repo.getAllNotesSync()
    val zipBytes = EReaderNotesBackup.exportNotesZipBytes(bookmarks, notes)
    val dateStamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    val fileName = "EReader-NotesBackup-$dateStamp.zip"
    ctx.fileShare.writeBytes("$EREADER_EXPORT_NOTES_JOB_KEY/$fileName", zipBytes)
    LightJobResult.Success(
        outputFilePath = fileName,
        message = "Exported ${notes.size} notes and ${bookmarks.size} bookmarks.",
    )
}

/**
 * Registers E-Reader with Light's USB/browser Dashboard Tool Manager so users can drag and drop
 * DRM-free .epub, .pdf, .txt, and .md books, back up and restore reading notes/bookmarks,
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
        headerText = "Upload DRM-free .epub, .pdf, .txt, or .md files here over USB. They will appear automatically in your E-Reader library.",
    )

    private val notesBackupSpec = FileBrowserSpec(
        label = "Notes & Bookmarks Backup",
        path = NOTES_BACKUP_RELATIVE_DIR,
        headerText = "Automatically updated JSON & Markdown backups of your reading notes, underlines, and bookmarks (also included in LightOS Cloud Backups).",
    )

    private val importSpec = FileBrowserSpec(
        label = "Import Notes Backup (.json / .zip)",
        path = IMPORT_RELATIVE_DIR,
        headerText = "Drop an E-Reader backup .json or .zip file here to merge notes and bookmarks back into your library.",
    )

    private val exportJobSpec = JobSpec(
        label = "Export Notes & Bookmarks (.zip)",
        path = EREADER_EXPORT_NOTES_JOB_KEY,
        headerText = "Packages all reading notes, underlines, and bookmarks (JSON + Markdown) into a single .zip file ready to download over USB.",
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
            EReaderNotesBackup.processUsbImportFolder(repo)
        }
        notifyLibraryChanged()
    }
}
