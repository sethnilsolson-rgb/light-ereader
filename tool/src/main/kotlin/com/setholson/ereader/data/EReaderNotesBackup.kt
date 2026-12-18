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
import java.security.MessageDigest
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

data class EReaderBackupMirrorStatus(
    val bookCount: Int = 0,
    val noteCount: Int = 0,
    val bookmarkCount: Int = 0,
    val lastSyncedEpochMs: Long? = null,
    val hasPendingImport: Boolean = false,
) {
    fun countsSummary(): String {
        val parts = mutableListOf<String>()
        if (bookCount > 0) parts += "$bookCount book${if (bookCount == 1) "" else "s"}"
        if (noteCount > 0) parts += "$noteCount note${if (noteCount == 1) "" else "s"}"
        if (bookmarkCount > 0) parts += "$bookmarkCount bookmark${if (bookmarkCount == 1) "" else "s"}"
        return if (parts.isEmpty()) "No books or notes yet" else parts.joinToString(" · ")
    }
}

data class EReaderBackupImportResult(
    val bookmarksAdded: Int = 0,
    val notesAdded: Int = 0,
    val booksRestored: Int = 0,
    val progressRestored: Int = 0,
    val filesProcessed: Int = 0,
) {
    val hasChanges: Boolean
        get() = bookmarksAdded > 0 || notesAdded > 0 || booksRestored > 0 || progressRestored > 0

    operator fun plus(other: EReaderBackupImportResult): EReaderBackupImportResult =
        EReaderBackupImportResult(
            bookmarksAdded = bookmarksAdded + other.bookmarksAdded,
            notesAdded = notesAdded + other.notesAdded,
            booksRestored = booksRestored + other.booksRestored,
            progressRestored = progressRestored + other.progressRestored,
            filesProcessed = filesProcessed + other.filesProcessed,
        )

    fun summaryText(): String {
        val parts = mutableListOf<String>()
        if (booksRestored > 0) parts += "$booksRestored book${if (booksRestored == 1) "" else "s"}"
        if (notesAdded > 0) parts += "$notesAdded note${if (notesAdded == 1) "" else "s"}"
        if (bookmarksAdded > 0) parts += "$bookmarksAdded bookmark${if (bookmarksAdded == 1) "" else "s"}"
        if (progressRestored > 0) parts += "$progressRestored progress"
        return if (parts.isEmpty()) {
            "Backup checked — already up to date"
        } else {
            "Restored " + parts.joinToString(", ")
        }
    }
}

/**
 * Handles portable JSON + Markdown + Full Library ZIP export, deduplicated restore,
 * and Light Phone Dashboard / LightOS Cloud Backup mirroring (`files/shared/notes_backup/` and
 * `files/shared/import/`) so books, notes, underlines, bookmarks, reading progress, and
 * per-book dictionary preferences carry over cleanly across E-Reader builds or devices.
 */
object EReaderNotesBackup {

    const val BACKUP_JSON_NAME = "ereader_notes_backup.json"
    const val BACKUP_MD_NAME = "EReader_Notes_and_Bookmarks.md"
    const val BACKUP_BOOKS_PREFIX = "books/"
    internal const val MIRROR_META_NAME = "ereader_backup_mirror.meta"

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

    fun mirrorMetaFile(filesDir: File): File = File(filesDir, MIRROR_META_NAME)

    internal fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun hasExternalMirrorUpdate(filesDir: File): Boolean {
        val mirrorJson = File(notesBackupDir(filesDir), BACKUP_JSON_NAME)
        if (!mirrorJson.isFile || mirrorJson.length() == 0L) return false
        val expectedHash = runCatching {
            mirrorMetaFile(filesDir).takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim()
        }.getOrNull()
        val actualHash = runCatching { sha256Hex(mirrorJson.readBytes()) }.getOrNull() ?: return false
        return expectedHash == null || expectedHash != actualHash
    }

    fun cleanOldExportZips(filesDir: File, exportSubdir: String) {
        val dir = File(sharedRoot(filesDir), exportSubdir)
        if (!dir.isDirectory) return
        dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".zip", ignoreCase = true) }
            ?.forEach { runCatching { it.delete() } }
    }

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

    private fun buildReadmeText(
        bookCount: Int?,
        notesCount: Int,
        bookmarksCount: Int,
    ): String = buildString {
        appendLine("E-Reader — Portable Backup (v2)")
        appendLine("===============================")
        if (bookCount != null) appendLine("Books:      $bookCount")
        appendLine("Notes:      $notesCount")
        appendLine("Bookmarks:  $bookmarksCount")
        appendLine()
        appendLine("To restore on any Light Phone via the Light Phone Dashboard:")
        appendLine("  1. Open Light Phone Dashboard (Tool Manager) and select E-Reader.")
        appendLine("  2. Open \"Restore / Import Backup\" and upload this .zip (or $BACKUP_JSON_NAME).")
        appendLine("  3. Open E-Reader (or tap \"Sync Now\" in Settings -> Books, Backup & Restore).")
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
            zos.putNextEntry(ZipEntry("README.txt"))
            zos.write(buildReadmeText(null, notes.size, bookmarks.size).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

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
     * - `README.txt` (Light Phone Dashboard restore instructions)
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
        val bookFiles = if (booksDir.isDirectory) {
            booksDir.walkTopDown()
                .filter { it.isFile && !it.name.startsWith(".") && BookFormat.fromExtension(it.extension) != null }
                .toList()
        } else {
            emptyList()
        }
        var bookCount = 0
        ZipOutputStream(output).use { zos ->
            zos.putNextEntry(ZipEntry("README.txt"))
            zos.write(buildReadmeText(bookFiles.size, notes.size, bookmarks.size).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry(BACKUP_JSON_NAME))
            zos.write(encodeBackupJson(bookmarks, notes, exportedAtEpochMs, progress, settings).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry(BACKUP_MD_NAME))
            zos.write(formatNotesMarkdown(bookmarks, notes, exportedAtEpochMs).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            if (bookFiles.isNotEmpty()) {
                val rootCanonical = booksDir.canonicalFile
                val buf = ByteArray(32 * 1024)
                bookFiles.forEach { file ->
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

                val noteRes = parsedDto?.let { repository.importNotesBackup(it, includeSettings = true) }
                    ?: EReaderBackupImportResult()
                if (booksRestored > 0) {
                    ReaderEntryPoint.notifyLibraryChanged()
                }
                if (parsedDto != null || booksRestored > 0) {
                    writeMirrorFilesInternal(repository)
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

    suspend fun restoreFromNotesBackupMirrorIfNeeded(
        repository: ReaderRepository,
    ): EReaderBackupImportResult = withContext(Dispatchers.IO) {
        val filesDir = repository.filesDirOrNull() ?: return@withContext EReaderBackupImportResult()
        importMutex.withLock {
            if (!hasExternalMirrorUpdate(filesDir)) return@withLock EReaderBackupImportResult()
            val mirrorJson = File(notesBackupDir(filesDir), BACKUP_JSON_NAME)
            val raw = runCatching { mirrorJson.readText(Charsets.UTF_8) }.getOrNull()
                ?: return@withLock EReaderBackupImportResult()
            val dto = decodeBackupJson(raw) ?: return@withLock EReaderBackupImportResult()
            val hasMetaBaseline = mirrorMetaFile(filesDir).isFile
            val shouldApplySettings = hasMetaBaseline || !repository.hasSavedSettingsSync()
            repository.importNotesBackup(dto, includeSettings = shouldApplySettings)
        }
    }

    suspend fun syncSharedBackupMirror(repository: ReaderRepository) = withContext(Dispatchers.IO) {
        val filesDir = repository.filesDirOrNull() ?: return@withContext
        if (hasExternalMirrorUpdate(filesDir)) {
            restoreFromNotesBackupMirrorIfNeeded(repository)
        }
        writeMirrorFilesInternal(repository)
    }

    private suspend fun writeMirrorFilesInternal(repository: ReaderRepository) {
        mirrorMutex.withLock {
            runCatching {
                val filesDir = repository.filesDirOrNull() ?: return@withLock
                val bookmarks = repository.getAllBookmarksSync()
                val notes = repository.getAllNotesSync()
                val progress = repository.getAllProgressSync()
                val settings = repository.getPortableSettingsSync()
                val dir = notesBackupDir(filesDir)
                val now = System.currentTimeMillis()
                val jsonBytes = encodeBackupJson(bookmarks, notes, now, progress, settings)
                    .toByteArray(Charsets.UTF_8)
                writeAtomically(File(dir, BACKUP_JSON_NAME), jsonBytes)
                writeAtomically(
                    File(dir, BACKUP_MD_NAME),
                    formatNotesMarkdown(bookmarks, notes, now).toByteArray(Charsets.UTF_8),
                )
                writeAtomically(
                    mirrorMetaFile(filesDir),
                    sha256Hex(jsonBytes).toByteArray(Charsets.UTF_8),
                )
            }
        }
    }

    suspend fun processUsbImportFolder(repository: ReaderRepository): EReaderBackupImportResult =
        withContext(Dispatchers.IO) {
            importMutex.withLock {
                val filesDir = repository.filesDirOrNull() ?: return@withLock EReaderBackupImportResult()
                val dir = importDir(filesDir)
                val candidates = dir.walkTopDown()
                    .filter { it.isFile && !it.name.startsWith(".") }
                    .sortedBy { it.lastModified() }
                    .toList()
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

    suspend fun syncWithDashboard(repository: ReaderRepository): EReaderBackupImportResult =
        withContext(Dispatchers.IO) {
            val mirrorRestored = restoreFromNotesBackupMirrorIfNeeded(repository)
            val importRestored = processUsbImportFolder(repository)
            writeMirrorFilesInternal(repository)
            mirrorRestored + importRestored
        }

    suspend fun getMirrorStatus(repository: ReaderRepository): EReaderBackupMirrorStatus =
        withContext(Dispatchers.IO) {
            val filesDir = repository.filesDirOrNull()
            val bookCount = if (repository.booksRootDir.isDirectory) {
                repository.booksRootDir.walkTopDown()
                    .count { it.isFile && !it.name.startsWith(".") && BookFormat.fromExtension(it.extension) != null }
            } else {
                0
            }
            val noteCount = repository.getAllNotesSync().size
            val bookmarkCount = repository.getAllBookmarksSync().size
            val mirrorFile = filesDir?.let { File(notesBackupDir(it), BACKUP_JSON_NAME) }
            val lastSynced = mirrorFile?.takeIf { it.isFile && it.length() > 0L }?.lastModified()
            val pendingImport = filesDir?.let { dir ->
                val hasDropFiles = importDir(dir).walkTopDown()
                    .any { it.isFile && !it.name.startsWith(".") }
                hasDropFiles || hasExternalMirrorUpdate(dir)
            } ?: false
            EReaderBackupMirrorStatus(
                bookCount = bookCount,
                noteCount = noteCount,
                bookmarkCount = bookmarkCount,
                lastSyncedEpochMs = lastSynced,
                hasPendingImport = pendingImport,
            )
        }

    private fun writeAtomically(dest: File, bytes: ByteArray) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, ".${dest.name}.tmp")
        try {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}
