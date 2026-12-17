package com.setholson.ereader.data

import com.setholson.ereader.db.BookBookmarkEntity
import com.setholson.ereader.db.BookNoteEntity
import com.setholson.ereader.db.BookProgressEntity
import com.setholson.ereader.model.BookFormat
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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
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
data class EReaderProgressBackupDto(
    val bookId: String,
    val title: String,
    val author: String = "",
    val format: String = BookFormat.EPUB.name,
    val currentPosition: Int = 0,
    val totalPositions: Int = 1,
    val scrollIndex: Int = 0,
    val progressPercent: Int = 0,
    val lastReadAt: Long = System.currentTimeMillis(),
)

@Serializable
data class EReaderNotesBackupDto(
    val formatVersion: Int = 2,
    val exportedAtEpochMs: Long = System.currentTimeMillis(),
    val bookmarks: List<EReaderBookmarkBackupDto> = emptyList(),
    val notes: List<EReaderNoteBackupDto> = emptyList(),
    val progress: List<EReaderProgressBackupDto> = emptyList(),
    val settings: Map<String, String> = emptyMap(),
)

data class EReaderBackupImportResult(
    val bookmarksAdded: Int = 0,
    val notesAdded: Int = 0,
    val booksRestored: Int = 0,
    val progressRestored: Int = 0,
    val filesProcessed: Int = 0,
)

/**
 * Handles portable JSON + Markdown + Full Library ZIP export, deduplicated restore,
 * and LightOS USB Dashboard / Cloud Backup mirroring (`files/shared/notes_backup/` and
 * `files/shared/import/`) so books, notes, underlines, bookmarks, reading progress, and
 * per-book dictionary preferences carry over cleanly across E-Reader builds or devices.
 */
object EReaderNotesBackup {

    const val BACKUP_JSON_NAME = "ereader_notes_backup.json"
    const val BACKUP_MD_NAME = "EReader_Notes_and_Bookmarks.md"
    const val BACKUP_BOOKS_PREFIX = "books/"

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
        progress: List<BookProgressEntity> = emptyList(),
        settings: Map<String, String> = emptyMap(),
    ): String {
        val dto = EReaderNotesBackupDto(
            formatVersion = 2,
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
            progress = progress.map { p ->
                EReaderProgressBackupDto(
                    bookId = p.bookId,
                    title = p.title,
                    author = p.author,
                    format = p.format,
                    currentPosition = p.currentPosition,
                    totalPositions = p.totalPositions,
                    scrollIndex = p.scrollIndex,
                    progressPercent = p.progressPercent,
                    lastReadAt = p.lastReadAt,
                )
            },
            settings = settings,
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
        progress: List<BookProgressEntity> = emptyList(),
        settings: Map<String, String> = emptyMap(),
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry(BACKUP_JSON_NAME))
            zos.write(encodeBackupJson(bookmarks, notes, exportedAtEpochMs, progress, settings).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry(BACKUP_MD_NAME))
            zos.write(formatNotesMarkdown(bookmarks, notes, exportedAtEpochMs).toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    /**
     * Streams a complete portable E-Reader backup ZIP containing:
     * - `ereader_notes_backup.json` (notes, underlines, bookmarks, progress, per-book settings)
     * - `EReader_Notes_and_Bookmarks.md` (human-readable notes & bookmarks)
     * - `books/<file>` for every user book in [booksDir]
     */
    fun writeFullBackupZip(
        output: OutputStream,
        booksDir: File,
        bookmarks: List<BookBookmarkEntity>,
        notes: List<BookNoteEntity>,
        progress: List<BookProgressEntity> = emptyList(),
        settings: Map<String, String> = emptyMap(),
        exportedAtEpochMs: Long = System.currentTimeMillis(),
    ): Int {
        var bookCount = 0
        ZipOutputStream(output).use { zos ->
            zos.putNextEntry(ZipEntry(BACKUP_JSON_NAME))
            zos.write(encodeBackupJson(bookmarks, notes, exportedAtEpochMs, progress, settings).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry(BACKUP_MD_NAME))
            zos.write(formatNotesMarkdown(bookmarks, notes, exportedAtEpochMs).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            if (booksDir.isDirectory) {
                val rootCanonical = booksDir.canonicalFile
                val buf = ByteArray(32 * 1024)
                booksDir.walkTopDown()
                    .filter { it.isFile && !it.name.startsWith(".") && BookFormat.fromExtension(it.extension) != null }
                    .forEach { file ->
                        val rel = file.canonicalFile.relativeTo(rootCanonical).path.replace('\\', '/')
                        if (rel.isNotBlank() && !rel.startsWith("..")) {
                            zos.putNextEntry(ZipEntry("$BACKUP_BOOKS_PREFIX$rel"))
                            FileInputStream(file).use { fis ->
                                while (true) {
                                    val r = fis.read(buf)
                                    if (r <= 0) break
                                    zos.write(buf, 0, r)
                                }
                            }
                            zos.closeEntry()
                            bookCount++
                        }
                    }
            }
        }
        return bookCount
    }

    fun exportFullBackupZipBytes(
        booksDir: File,
        bookmarks: List<BookBookmarkEntity>,
        notes: List<BookNoteEntity>,
        progress: List<BookProgressEntity> = emptyList(),
        settings: Map<String, String> = emptyMap(),
        exportedAtEpochMs: Long = System.currentTimeMillis(),
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        writeFullBackupZip(baos, booksDir, bookmarks, notes, progress, settings, exportedAtEpochMs)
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

    /**
     * Restores a `.json` backup, a notes `.zip` backup, or a full library `.zip` backup
     * (extracting any `.epub`, `.pdf`, `.txt`, `.md` files into `booksRootDir` and merging
     * all notes, bookmarks, reading progress, and per-book preferences).
     */
    suspend fun restoreBackupFile(
        file: File,
        repository: ReaderRepository,
    ): EReaderBackupImportResult = withContext(Dispatchers.IO) {
        val lower = file.name.lowercase(Locale.US)
        when {
            lower.endsWith(".json") -> {
                val dto = runCatching { decodeBackupJson(file.readText(Charsets.UTF_8)) }.getOrNull()
                    ?: return@withContext EReaderBackupImportResult()
                val res = repository.importNotesBackup(dto)
                syncSharedBackupMirror(repository)
                res
            }
            lower.endsWith(".zip") -> {
                var parsedDto: EReaderNotesBackupDto? = null
                var booksRestored = 0
                val rootCanonical = repository.booksRootDir.canonicalFile
                val buf = ByteArray(32 * 1024)

                runCatching {
                    ZipInputStream(FileInputStream(file)).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            val entryName = entry.name.replace('\\', '/').trimStart('/')
                            if (!entry.isDirectory && !entryName.contains("..")) {
                                when {
                                    entryName.endsWith(".json", ignoreCase = true) && parsedDto == null -> {
                                        val content = zis.readBytes().toString(Charsets.UTF_8)
                                        parsedDto = decodeBackupJson(content)
                                    }
                                    else -> {
                                        val stripped = if (entryName.startsWith(BACKUP_BOOKS_PREFIX, ignoreCase = true)) {
                                            entryName.substring(BACKUP_BOOKS_PREFIX.length)
                                        } else {
                                            entryName
                                        }
                                        val ext = stripped.substringAfterLast('.', "").lowercase(Locale.US)
                                        if (stripped.isNotBlank() && BookFormat.fromExtension(ext) != null) {
                                            val target = File(rootCanonical, stripped).canonicalFile
                                            if (target.path.startsWith(rootCanonical.path)) {
                                                target.parentFile?.mkdirs()
                                                if (!target.exists()) {
                                                    FileOutputStream(target).use { fos ->
                                                        while (true) {
                                                            val r = zis.read(buf)
                                                            if (r <= 0) break
                                                            fos.write(buf, 0, r)
                                                        }
                                                    }
                                                    booksRestored++
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            entry = zis.nextEntry
                        }
                    }
                }

                val noteRes = parsedDto?.let { repository.importNotesBackup(it) } ?: EReaderBackupImportResult()
                if (booksRestored > 0) {
                    ReaderEntryPoint.notifyLibraryChanged()
                }
                if (parsedDto != null || booksRestored > 0) {
                    syncSharedBackupMirror(repository)
                }
                EReaderBackupImportResult(
                    bookmarksAdded = noteRes.bookmarksAdded,
                    notesAdded = noteRes.notesAdded,
                    booksRestored = booksRestored,
                    progressRestored = noteRes.progressRestored,
                    filesProcessed = if (parsedDto != null || booksRestored > 0) 1 else 0,
                )
            }
            else -> EReaderBackupImportResult()
        }
    }

    suspend fun syncSharedBackupMirror(repository: ReaderRepository) = withContext(Dispatchers.IO) {
        mirrorMutex.withLock {
            runCatching {
                val filesDir = repository.filesDirOrNull() ?: return@withLock
                val bookmarks = repository.getAllBookmarksSync()
                val notes = repository.getAllNotesSync()
                val progress = repository.getAllProgressSync()
                val settings = repository.getPortableSettingsSync()
                val dir = notesBackupDir(filesDir)
                val now = System.currentTimeMillis()
                File(dir, BACKUP_JSON_NAME).writeText(
                    encodeBackupJson(bookmarks, notes, now, progress, settings),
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
                var totalBooksRestored = 0
                var totalProgressRestored = 0
                var filesProcessed = 0

                for (file in candidates) {
                    val res = restoreBackupFile(file, repository)
                    if (res.filesProcessed > 0) {
                        totalBookmarksAdded += res.bookmarksAdded
                        totalNotesAdded += res.notesAdded
                        totalBooksRestored += res.booksRestored
                        totalProgressRestored += res.progressRestored
                        filesProcessed++
                        runCatching { file.delete() }
                    }
                }

                EReaderBackupImportResult(
                    bookmarksAdded = totalBookmarksAdded,
                    notesAdded = totalNotesAdded,
                    booksRestored = totalBooksRestored,
                    progressRestored = totalProgressRestored,
                    filesProcessed = filesProcessed,
                )
            }
        }
}
