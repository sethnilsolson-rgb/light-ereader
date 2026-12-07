package com.setholson.ereader.data

import com.setholson.ereader.db.BookBookmarkEntity
import com.setholson.ereader.db.BookNoteEntity
import com.thelightphone.toolmanager.LightFileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@Serializable
data class EReaderBookmarkBackupDto(
    val bookId: String,
    val bookTitle: String,
    val format: String,
    val positionIndex: Int,
    val positionLabel: String = "",
    val snippet: String = "",
    val scrollPermille: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
)

@Serializable
data class EReaderNoteBackupDto(
    val bookId: String,
    val bookTitle: String,
    val format: String,
    val positionIndex: Int,
    val chapterTitle: String = "",
    val anchorsEncoded: String = "",
    val quotedText: String = "",
    val noteText: String = "",
    val scrollPermille: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

@Serializable
data class EReaderNotesBackupDto(
    val formatVersion: Int = 1,
    val exportedAtEpochMs: Long = System.currentTimeMillis(),
    val bookmarks: List<EReaderBookmarkBackupDto> = emptyList(),
    val notes: List<EReaderNoteBackupDto> = emptyList(),
)

data class EReaderBackupImportResult(
    val bookmarksAdded: Int = 0,
    val notesAdded: Int = 0,
    val filesProcessed: Int = 0,
)

/**
 * Handles portable JSON + Markdown export, deduplicated restore, and LightOS USB Dashboard /
 * Cloud Backup mirroring (`files/shared/notes_backup/` and `files/shared/import/`) for
 * E-Reader notes, underlines, and bookmarks.
 */
object EReaderNotesBackup {

    const val BACKUP_JSON_NAME = "ereader_notes_backup.json"
    const val BACKUP_MD_NAME = "EReader_Notes_and_Bookmarks.md"

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val importMutex = Mutex()
    private val mirrorMutex = Mutex()

    fun sharedRoot(filesDir: File): File =
        File(filesDir, LightFileProvider.SHARED_DIR).apply { if (!exists()) mkdirs() }

    fun notesBackupDir(filesDir: File): File =
        File(sharedRoot(filesDir), ReaderEntryPoint.NOTES_BACKUP_RELATIVE_DIR).apply { if (!exists()) mkdirs() }

    fun importDir(filesDir: File): File =
        File(sharedRoot(filesDir), ReaderEntryPoint.IMPORT_RELATIVE_DIR).apply { if (!exists()) mkdirs() }

    fun encodeBackupJson(
        bookmarks: List<BookBookmarkEntity>,
        notes: List<BookNoteEntity>,
        exportedAtEpochMs: Long = System.currentTimeMillis(),
    ): String {
        val dto = EReaderNotesBackupDto(
            formatVersion = 1,
            exportedAtEpochMs = exportedAtEpochMs,
            bookmarks = bookmarks.map { b ->
                EReaderBookmarkBackupDto(
                    bookId = b.bookId,
                    bookTitle = b.bookTitle,
                    format = b.format,
                    positionIndex = b.positionIndex,
                    positionLabel = b.positionLabel,
                    snippet = b.snippet,
                    scrollPermille = b.scrollPermille,
                    createdAt = b.createdAt,
                )
            },
            notes = notes.map { n ->
                EReaderNoteBackupDto(
                    bookId = n.bookId,
                    bookTitle = n.bookTitle,
                    format = n.format,
                    positionIndex = n.positionIndex,
                    chapterTitle = n.chapterTitle,
                    anchorsEncoded = n.anchorsEncoded,
                    quotedText = n.quotedText,
                    noteText = n.noteText,
                    scrollPermille = n.scrollPermille,
                    createdAt = n.createdAt,
                    updatedAt = n.updatedAt,
                )
            },
        )
        return json.encodeToString(dto)
    }

    fun decodeBackupJson(raw: String): EReaderNotesBackupDto? = runCatching {
        json.decodeFromString<EReaderNotesBackupDto>(raw)
    }.getOrNull()

    fun formatNotesMarkdown(
        bookmarks: List<BookBookmarkEntity>,
        notes: List<BookNoteEntity>,
        exportedAtEpochMs: Long = System.currentTimeMillis(),
    ): String = buildString {
        val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(exportedAtEpochMs))
        appendLine("# E-Reader Notes & Bookmarks")
        appendLine()
        appendLine("Exported: $dateStr  ")
        appendLine("Notes & Underlines: ${notes.size} | Bookmarks: ${bookmarks.size}")
        appendLine()

        val notesByBook = notes.groupBy { it.bookTitle.ifBlank { it.bookId } }
        if (notesByBook.isNotEmpty()) {
            appendLine("## Reading Notes & Underlines")
            appendLine()
            notesByBook.toSortedMap(String.CASE_INSENSITIVE_ORDER).forEach { (bookTitle, items) ->
                appendLine("### $bookTitle")
                appendLine()
                items.sortedBy { it.positionIndex }.forEach { note ->
                    val loc = note.chapterTitle.ifBlank { "Position ${note.positionIndex + 1}" }
                    appendLine("- **$loc**")
                    if (note.quotedText.isNotBlank()) {
                        appendLine("  > \"${note.quotedText.replace("\n", " ").trim()}\"")
                    }
                    if (note.noteText.isNotBlank()) {
                        appendLine("  ${note.noteText.trim()}")
                    }
                }
                appendLine()
            }
        }

        val bookmarksByBook = bookmarks.groupBy { it.bookTitle.ifBlank { it.bookId } }
        if (bookmarksByBook.isNotEmpty()) {
            appendLine("## Bookmarks")
            appendLine()
            bookmarksByBook.toSortedMap(String.CASE_INSENSITIVE_ORDER).forEach { (bookTitle, items) ->
                appendLine("### $bookTitle")
                appendLine()
                items.sortedBy { it.positionIndex }.forEach { bm ->
                    val loc = bm.positionLabel.ifBlank { "Position ${bm.positionIndex + 1}" }
                    val snippet = bm.snippet.replace("\n", " ").trim()
                    if (snippet.isNotBlank()) {
                        appendLine("- **$loc** — $snippet")
                    } else {
                        appendLine("- **$loc**")
                    }
                }
                appendLine()
            }
        }
    }

    fun exportNotesZipBytes(
        bookmarks: List<BookBookmarkEntity>,
        notes: List<BookNoteEntity>,
        exportedAtEpochMs: Long = System.currentTimeMillis(),
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry(BACKUP_JSON_NAME))
            zos.write(encodeBackupJson(bookmarks, notes, exportedAtEpochMs).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry(BACKUP_MD_NAME))
            zos.write(formatNotesMarkdown(bookmarks, notes, exportedAtEpochMs).toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    fun extractBackupFromZipBytes(zipBytes: ByteArray): EReaderNotesBackupDto? {
        return runCatching {
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name.endsWith(".json", ignoreCase = true)) {
                        val content = zis.readBytes().toString(Charsets.UTF_8)
                        val parsed = decodeBackupJson(content)
                        if (parsed != null) return@runCatching parsed
                    }
                    entry = zis.nextEntry
                }
                null
            }
        }.getOrNull()
    }

    suspend fun syncSharedBackupMirror(repository: ReaderRepository) = withContext(Dispatchers.IO) {
        mirrorMutex.withLock {
            runCatching {
                val filesDir = repository.filesDirOrNull() ?: return@withLock
                val bookmarks = repository.getAllBookmarksSync()
                val notes = repository.getAllNotesSync()
                val dir = notesBackupDir(filesDir)
                val now = System.currentTimeMillis()
                File(dir, BACKUP_JSON_NAME).writeText(
                    encodeBackupJson(bookmarks, notes, now),
                    Charsets.UTF_8,
                )
                File(dir, BACKUP_MD_NAME).writeText(
                    formatNotesMarkdown(bookmarks, notes, now),
                    Charsets.UTF_8,
                )
            }
        }
    }

    suspend fun processUsbImportFolder(repository: ReaderRepository): EReaderBackupImportResult =
        withContext(Dispatchers.IO) {
            importMutex.withLock {
                val filesDir = repository.filesDirOrNull() ?: return@withLock EReaderBackupImportResult()
                val dir = importDir(filesDir)
                val candidates = dir.listFiles()
                    ?.filter { it.isFile && !it.name.startsWith(".") }
                    ?.sortedBy { it.lastModified() }
                    .orEmpty()
                if (candidates.isEmpty()) return@withLock EReaderBackupImportResult()

                var totalBookmarksAdded = 0
                var totalNotesAdded = 0
                var filesProcessed = 0

                for (file in candidates) {
                    val lower = file.name.lowercase(Locale.US)
                    val dto = when {
                        lower.endsWith(".json") -> runCatching {
                            decodeBackupJson(file.readText(Charsets.UTF_8))
                        }.getOrNull()
                        lower.endsWith(".zip") -> runCatching {
                            extractBackupFromZipBytes(file.readBytes())
                        }.getOrNull()
                        else -> null
                    }
                    if (dto != null) {
                        val res = repository.importNotesBackup(dto)
                        totalBookmarksAdded += res.bookmarksAdded
                        totalNotesAdded += res.notesAdded
                        filesProcessed++
                        runCatching { file.delete() }
                    }
                }

                if (filesProcessed > 0) {
                    syncSharedBackupMirror(repository)
                }

                EReaderBackupImportResult(
                    bookmarksAdded = totalBookmarksAdded,
                    notesAdded = totalNotesAdded,
                    filesProcessed = filesProcessed,
                )
            }
        }
}
