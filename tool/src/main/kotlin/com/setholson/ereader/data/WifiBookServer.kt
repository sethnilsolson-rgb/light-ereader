package com.setholson.ereader.data

import android.graphics.Bitmap
import android.graphics.fonts.SystemFonts
import com.setholson.ereader.db.BookBookmarkEntity
import com.setholson.ereader.db.BookNoteEntity
import com.setholson.ereader.model.BookFormat
import com.setholson.ereader.model.WordNoteUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

@Serializable
private data class ReaderStudioBookDto(
    val id: String,
    val fileName: String,
    val title: String,
    val author: String,
    val format: String,
    val fileSizeBytes: Long,
    val currentPosition: Int,
    val totalPositions: Int,
    val progressPercent: Int,
    val lastReadAt: Long?,
    val noteCount: Int,
    val bookmarkCount: Int,
)

@Serializable
private data class ReaderStudioLibraryDto(
    val books: List<ReaderStudioBookDto>,
    val totalNotes: Int,
    val totalBookmarks: Int,
    val lastBookId: String?,
)

@Serializable
private data class ReaderStudioTocItemDto(
    val index: Int,
    val title: String,
)

@Serializable
private data class ReaderStudioBookDetailDto(
    val id: String,
    val title: String,
    val author: String,
    val format: String,
    val currentPosition: Int,
    val totalPositions: Int,
    val chapters: List<ReaderStudioTocItemDto>,
    val noteCount: Int,
    val bookmarkCount: Int,
)

@Serializable
private data class ReaderStudioBlockDto(
    val index: Int,
    val text: String,
    val isHeading: Boolean,
    val isQuote: Boolean,
)

@Serializable
private data class ReaderStudioAnchorDto(
    val p: Int,
    val s: Int,
    val e: Int,
)

@Serializable
private data class ReaderStudioNoteDto(
    val id: Long,
    val bookId: String,
    val bookTitle: String,
    val format: String,
    val positionIndex: Int,
    val chapterTitle: String,
    val anchorsEncoded: String,
    val anchors: List<ReaderStudioAnchorDto>,
    val quotedText: String,
    val noteText: String,
    val scrollPermille: Int,
    val createdAt: Long,
    val updatedAt: Long,
)

@Serializable
private data class ReaderStudioBookmarkDto(
    val id: Long,
    val bookId: String,
    val bookTitle: String,
    val format: String,
    val positionIndex: Int,
    val positionLabel: String,
    val snippet: String,
    val scrollPermille: Int,
    val createdAt: Long,
)

@Serializable
private data class ReaderStudioChapterDto(
    val bookId: String,
    val bookTitle: String,
    val author: String,
    val format: String,
    val positionIndex: Int,
    val totalPositions: Int,
    val chapterTitle: String,
    val prevIndex: Int?,
    val nextIndex: Int?,
    val bookmarked: Boolean,
    val blocks: List<ReaderStudioBlockDto>,
    val notes: List<ReaderStudioNoteDto>,
)

@Serializable
private data class ReaderStudioSearchHitDto(
    val positionIndex: Int,
    val chapterTitle: String,
    val snippet: String,
)

@Serializable
private data class ReaderStudioSearchDto(
    val bookId: String,
    val query: String,
    val hits: List<ReaderStudioSearchHitDto>,
)

@Serializable
private data class SaveBookNoteRequest(
    val id: Long? = null,
    val bookId: String,
    val bookTitle: String = "",
    val format: String = "EPUB",
    val positionIndex: Int = 0,
    val chapterTitle: String = "",
    val anchorsEncoded: String = "",
    val quotedText: String = "",
    val noteText: String = "",
    val scrollPermille: Int = 0,
)

@Serializable
private data class ToggleBookBookmarkRequest(
    val bookId: String,
    val bookTitle: String = "",
    val format: String = "EPUB",
    val positionIndex: Int = 0,
    val positionLabel: String = "",
    val snippet: String = "",
    val scrollPermille: Int = 0,
)

@Serializable
private data class SaveProgressRequest(
    val bookId: String,
    val title: String = "",
    val author: String = "",
    val format: String = "EPUB",
    val positionIndex: Int = 0,
    val totalPositions: Int = 1,
)

data class ReaderStudioFontFace(
    val index: Int,
    val file: File,
    val weight: Int,
    val italic: Boolean,
    val mimeType: String,
    val formatHint: String,
)

/**
 * Local Wi-Fi HTTP server powering the **Light Phone E-Reader Desktop Study Studio**.
 *
 * Lets Light Phone users open a clean, Light-inspired 3-pane workspace in any computer browser
 * on the same Wi-Fi network to:
 * 1. Read their EPUB, PDF, TXT, and Markdown books on a full screen (including Split View).
 * 2. Drag-select any phrase to underline & write full keyboard study notes — synced live to the
 *    phone's Room DB with exact `paragraphIndex:startChar:endChar` word anchors.
 * 3. Search inside open books, manage bookmarks, and sync reading position back to the Light Phone.
 * 4. Drag-and-drop books, download from URL, export Full/Notes ZIP backups, and restore backups.
 */
class WifiBookServer(
    private val booksDir: File,
    private val repository: ReaderRepository? = null,
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val onIdleTimeout: () -> Unit = {},
    private val fontFacesProvider: () -> List<ReaderStudioFontFace> = { discoverLightSystemFonts() },
    private val onBookChanged: (String) -> Unit = {},
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val fontFaces: List<ReaderStudioFontFace> by lazy { fontFacesProvider() }

    private var serverSocket: ServerSocket? = null
    private var scope: CoroutineScope? = null
    private var acceptJob: Job? = null
    private var idleWatchdogJob: Job? = null
    private val idleTriggered = AtomicBoolean(false)

    @Volatile
    private var lastActivityMs: Long = System.currentTimeMillis()

    val isRunning: Boolean
        get() = serverSocket != null && !(serverSocket?.isClosed ?: true)

    var boundPort: Int = 0
        private set

    fun touchActivity() {
        lastActivityMs = System.currentTimeMillis()
    }

    fun markPhoneForeground(inForeground: Boolean) {
        if (!inForeground || isRunning) {
            touchActivity()
        }
    }

    fun start(preferredPorts: List<Int> = listOf(8080, 8765, 8888, 0)): Result<String> = runCatching {
        stop()
        if (!booksDir.exists()) booksDir.mkdirs()

        val socket = bindFirstAvailablePort(preferredPorts)
        serverSocket = socket
        boundPort = socket.localPort
        idleTriggered.set(false)
        touchActivity()

        val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = serverScope
        acceptJob = serverScope.launch {
            while (isActive && !socket.isClosed) {
                try {
                    val client = socket.accept()
                    launch { handleClient(client) }
                } catch (_: Throwable) {
                    if (socket.isClosed) break
                }
            }
        }

        if (idleTimeoutMs > 0L) {
            idleWatchdogJob = serverScope.launch {
                val checkIntervalMs = minOf(15_000L, (idleTimeoutMs / 4L).coerceAtLeast(40L))
                while (isActive && !socket.isClosed) {
                    delay(checkIntervalMs)
                    if (System.currentTimeMillis() - lastActivityMs >= idleTimeoutMs) {
                        if (idleTriggered.compareAndSet(false, true)) {
                            onBookChanged("Auto-stopped after inactivity")
                            runCatching { serverSocket?.close() }
                            serverSocket = null
                            boundPort = 0
                            acceptJob?.cancel()
                            acceptJob = null
                            onIdleTimeout()
                            val oldScope = scope
                            scope = null
                            oldScope?.cancel()
                        }
                        break
                    }
                }
            }
        }

        val ip = findLocalIpv4Address() ?: if (preferredPorts == listOf(0)) {
            "127.0.0.1"
        } else {
            throw IllegalStateException("No Wi-Fi IP found. Connect your Light Phone to Wi-Fi and try again.")
        }
        "http://$ip:$boundPort"
    }

    fun stop() {
        idleTriggered.set(true)
        runCatching { serverSocket?.close() }
        serverSocket = null
        idleWatchdogJob?.cancel()
        idleWatchdogJob = null
        acceptJob?.cancel()
        acceptJob = null
        scope?.cancel()
        scope = null
        boundPort = 0
    }

    private fun bindFirstAvailablePort(ports: List<Int>): ServerSocket {
        var lastError: Throwable? = null
        for (port in ports) {
            try {
                return ServerSocket(port).apply { reuseAddress = true }
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("Could not open local Wi-Fi server port.")
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 120_000
            val input = BufferedInputStream(client.getInputStream(), 32 * 1024)
            val output = client.getOutputStream()

            val requestLine = readAsciiLine(input) ?: return
            touchActivity()
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.US)
            val rawTarget = parts[1]
            val path = rawTarget.substringBefore('?')
            val query = rawTarget.substringAfter('?', "")

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                        line.substring(colon + 1).trim()
                }
            }

            val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L

            when {
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    sendResponse(output, 200, "text/html; charset=utf-8", STUDIO_PAGE_HTML.toByteArray(Charsets.UTF_8))
                }
                (method == "GET" || method == "POST") && path == "/api/ping" -> {
                    sendJson(output, 200, """{"ok":true}""")
                }
                method == "GET" && path == "/api/fonts.css" -> {
                    handleFontsCss(output)
                }
                method == "GET" && path == "/api/font" -> {
                    handleFontFile(output, query)
                }
                method == "GET" && path == "/api/books" -> {
                    val jsonBody = buildBooksJson()
                    sendResponse(output, 200, "application/json; charset=utf-8", jsonBody.toByteArray(Charsets.UTF_8))
                }
                method == "GET" && path == "/api/library" -> {
                    handleLibrary(output)
                }
                method == "GET" && path == "/api/book" -> {
                    handleBookDetail(output, query)
                }
                method == "GET" && path == "/api/chapter" -> {
                    handleGetChapter(output, query)
                }
                method == "GET" && path == "/api/pdf-page" -> {
                    handleGetPdfPage(output, query)
                }
                method == "GET" && path == "/api/search" -> {
                    handleSearchBook(output, query)
                }
                method == "GET" && path == "/api/notes" -> {
                    handleGetNotes(output, query)
                }
                method == "POST" && path == "/api/notes" -> {
                    handleSaveNote(input, output, contentLength)
                }
                method == "POST" && path == "/api/notes/delete" -> {
                    handleDeleteNote(output, query)
                }
                method == "GET" && path == "/api/bookmarks" -> {
                    handleGetBookmarks(output, query)
                }
                method == "POST" && path == "/api/bookmark/toggle" -> {
                    handleToggleBookmark(input, output, contentLength)
                }
                method == "POST" && path == "/api/bookmark/delete" -> {
                    handleDeleteBookmark(output, query)
                }
                method == "POST" && path == "/api/progress" -> {
                    handleSaveProgress(input, output, contentLength)
                }
                method == "GET" && path == "/api/backup/notes" -> {
                    handleDownloadNotesBackup(output)
                }
                method == "GET" && path == "/api/backup/full" -> {
                    handleDownloadFullBackup(output)
                }
                method == "POST" && path == "/api/backup/restore" -> {
                    handleBackupRestoreUpload(input, output, query, contentLength)
                }
                method == "POST" && path == "/api/upload" -> {
                    val rawName = parseQueryParam(query, "name").orEmpty()
                    val ext = rawName.substringAfterLast('.', "").lowercase(Locale.US)
                    if (ext == "zip" || ext == "json") {
                        handleBackupRestoreUpload(input, output, query, contentLength)
                    } else {
                        handleBinaryUpload(input, output, query, contentLength)
                    }
                }
                method == "POST" && path == "/api/url" -> {
                    handleRemoteUrlUpload(input, output, contentLength)
                }
                method == "POST" && path == "/api/delete" -> {
                    handleDelete(output, query)
                }
                else -> {
                    sendResponse(output, 404, "text/plain; charset=utf-8", "Not found".toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    private suspend fun handleLibrary(output: OutputStream) {
        val repo = repository ?: run {
            sendJson(output, 500, """{"ok":false,"error":"Library service unavailable"}""")
            return
        }
        val progress = repo.getAllProgressSync()
        val books = repo.scanLibrary(progress)
        val notes = repo.getAllNotesSync()
        val bookmarks = repo.getAllBookmarksSync()
        val noteCounts = notes.groupingBy { it.bookId }.eachCount()
        val bookmarkCounts = bookmarks.groupingBy { it.bookId }.eachCount()

        val dtos = books.map { b ->
            ReaderStudioBookDto(
                id = b.id,
                fileName = b.fileName,
                title = b.title,
                author = b.author,
                format = b.format.name,
                fileSizeBytes = b.fileSizeBytes,
                currentPosition = b.currentPosition,
                totalPositions = b.totalPositions,
                progressPercent = b.progressPercent,
                lastReadAt = b.lastReadAt,
                noteCount = noteCounts[b.id] ?: 0,
                bookmarkCount = bookmarkCounts[b.id] ?: 0,
            )
        }
        val lastBookId = books.filter { it.lastReadAt != null }.maxByOrNull { it.lastReadAt ?: 0L }?.id
            ?: books.firstOrNull { !it.isBuiltIn }?.id
            ?: books.firstOrNull()?.id

        val payload = ReaderStudioLibraryDto(
            books = dtos,
            totalNotes = notes.size,
            totalBookmarks = bookmarks.size,
            lastBookId = lastBookId,
        )
        sendJson(output, 200, json.encodeToString(payload))
    }

    private suspend fun handleBookDetail(output: OutputStream, query: String) {
        val repo = repository ?: run {
            sendJson(output, 500, """{"ok":false,"error":"Reader service unavailable"}""")
            return
        }
        val bookId = parseQueryParam(query, "id").orEmpty()
        if (bookId.isBlank()) {
            sendJson(output, 400, """{"ok":false,"error":"Missing book id"}""")
            return
        }
        val progress = repo.getProgressSync(bookId)
        val notes = repo.getAllNotesSync().filter { it.bookId == bookId }
        val bookmarks = repo.getAllBookmarksSync().filter { it.bookId == bookId }

        val file = repo.resolveBookFile(bookId)
        val format = when {
            bookId == TextBookParser.WELCOME_GUIDE_ID -> BookFormat.GUIDE
            file != null -> BookFormat.fromExtension(file.extension) ?: BookFormat.TXT
            else -> {
                sendJson(output, 404, """{"ok":false,"error":"Book not found"}""")
                return
            }
        }

        if (format == BookFormat.PDF && file != null) {
            val meta = PdfBookLoader.peekMetadata(file)
            val totalPages = meta.totalPositions.coerceAtLeast(1)
            val chapters = (0 until totalPages).map { idx ->
                ReaderStudioTocItemDto(index = idx, title = "Page ${idx + 1}")
            }
            val dto = ReaderStudioBookDetailDto(
                id = bookId,
                title = progress?.title?.ifBlank { meta.title } ?: meta.title,
                author = meta.author,
                format = format.name,
                currentPosition = (progress?.currentPosition ?: 0).coerceIn(0, totalPages - 1),
                totalPositions = totalPages,
                chapters = chapters,
                noteCount = notes.size,
                bookmarkCount = bookmarks.size,
            )
            onActivity("Opened PDF: ${dto.title}")
            sendJson(output, 200, json.encodeToString(dto))
            return
        }

        val parsed = repo.loadTextBook(bookId).getOrElse { err ->
            sendJson(output, 500, """{"ok":false,"error":${jsonString(err.message ?: "Could not open book")}}""")
            return
        }
        val total = parsed.chapters.size.coerceAtLeast(1)
        val dto = ReaderStudioBookDetailDto(
            id = bookId,
            title = parsed.title,
            author = parsed.author,
            format = format.name,
            currentPosition = (progress?.currentPosition ?: 0).coerceIn(0, total - 1),
            totalPositions = total,
            chapters = parsed.chapters.mapIndexed { idx, ch ->
                ReaderStudioTocItemDto(index = idx, title = ch.title.ifBlank { "Chapter ${idx + 1}" })
            },
            noteCount = notes.size,
            bookmarkCount = bookmarks.size,
        )
        onActivity("Opened ${parsed.title}")
        sendJson(output, 200, json.encodeToString(dto))
    }

    private suspend fun handleGetChapter(output: OutputStream, query: String) {
        val repo = repository ?: run {
            sendJson(output, 500, """{"ok":false,"error":"Reader service unavailable"}""")
            return
        }
        val bookId = parseQueryParam(query, "id").orEmpty()
        val pos = parseQueryParam(query, "pos")?.toIntOrNull() ?: 0
        if (bookId.isBlank()) {
            sendJson(output, 400, """{"ok":false,"error":"Missing book id"}""")
            return
        }

        val file = repo.resolveBookFile(bookId)
        val format = when {
            bookId == TextBookParser.WELCOME_GUIDE_ID -> BookFormat.GUIDE
            file != null -> BookFormat.fromExtension(file.extension) ?: BookFormat.TXT
            else -> {
                sendJson(output, 404, """{"ok":false,"error":"Book not found"}""")
                return
            }
        }

        val allBookmarks = repo.getAllBookmarksSync().filter { it.bookId == bookId }
        val allNotes = repo.getAllNotesSync().filter { it.bookId == bookId }

        if (format == BookFormat.PDF && file != null) {
            val meta = PdfBookLoader.peekMetadata(file)
            val total = meta.totalPositions.coerceAtLeast(1)
            val safePos = pos.coerceIn(0, total - 1)
            val pageNotes = allNotes.filter { it.positionIndex == safePos }.map { it.toDto() }
            val isBookmarked = allBookmarks.any { it.positionIndex == safePos }
            val dto = ReaderStudioChapterDto(
                bookId = bookId,
                bookTitle = meta.title,
                author = meta.author,
                format = BookFormat.PDF.name,
                positionIndex = safePos,
                totalPositions = total,
                chapterTitle = "Page ${safePos + 1} of $total",
                prevIndex = if (safePos > 0) safePos - 1 else null,
                nextIndex = if (safePos + 1 < total) safePos + 1 else null,
                bookmarked = isBookmarked,
                blocks = emptyList(),
                notes = pageNotes,
            )
            sendJson(output, 200, json.encodeToString(dto))
            return
        }

        val parsed = repo.loadTextBook(bookId).getOrElse { err ->
            sendJson(output, 500, """{"ok":false,"error":${jsonString(err.message ?: "Failed to load chapter")}}""")
            return
        }
        if (parsed.chapters.isEmpty()) {
            sendJson(output, 404, """{"ok":false,"error":"Book has no readable chapters"}""")
            return
        }
        val safePos = pos.coerceIn(0, parsed.chapters.lastIndex)
        val chapter = parsed.chapters[safePos]
        val chapterNotes = allNotes.filter { it.positionIndex == safePos }.map { it.toDto() }
        val isBookmarked = allBookmarks.any { it.positionIndex == safePos }

        val dto = ReaderStudioChapterDto(
            bookId = bookId,
            bookTitle = parsed.title,
            author = parsed.author,
            format = format.name,
            positionIndex = safePos,
            totalPositions = parsed.chapters.size,
            chapterTitle = chapter.title.ifBlank { "Chapter ${safePos + 1}" },
            prevIndex = if (safePos > 0) safePos - 1 else null,
            nextIndex = if (safePos + 1 < parsed.chapters.size) safePos + 1 else null,
            bookmarked = isBookmarked,
            blocks = chapter.blocks.mapIndexed { idx, block ->
                ReaderStudioBlockDto(
                    index = idx,
                    text = block.text,
                    isHeading = block.isHeading,
                    isQuote = block.isQuote,
                )
            },
            notes = chapterNotes,
        )
        sendJson(output, 200, json.encodeToString(dto))
    }

    private suspend fun handleGetPdfPage(output: OutputStream, query: String) {
        val repo = repository ?: run {
            sendResponse(output, 500, "text/plain; charset=utf-8", "Unavailable".toByteArray())
            return
        }
        val bookId = parseQueryParam(query, "id").orEmpty()
        val page = parseQueryParam(query, "page")?.toIntOrNull() ?: 0
        val width = (parseQueryParam(query, "w")?.toIntOrNull() ?: 1400).coerceIn(600, 2000)

        val rendered = repo.renderPdfPage(bookId = bookId, pageIndex = page, targetWidthPx = width).getOrElse { err ->
            sendResponse(output, 404, "text/plain; charset=utf-8", (err.message ?: "Render failed").toByteArray())
            return
        }
        val pngBytes = try {
            ByteArrayOutputStream().use { baos ->
                rendered.bitmap.compress(Bitmap.CompressFormat.PNG, 92, baos)
                baos.toByteArray()
            }
        } finally {
            runCatching { rendered.bitmap.recycle() }
        }
        sendResponse(output, 200, "image/png", pngBytes)
    }

    private suspend fun handleSearchBook(output: OutputStream, query: String) {
        val repo = repository ?: run {
            sendJson(output, 500, """{"ok":false,"error":"Reader service unavailable"}""")
            return
        }
        val bookId = parseQueryParam(query, "id").orEmpty()
        val term = parseQueryParam(query, "q").orEmpty().trim()
        if (bookId.isBlank() || term.length < 2) {
            sendJson(output, 200, json.encodeToString(ReaderStudioSearchDto(bookId, term, emptyList())))
            return
        }
        val parsed = repo.loadTextBook(bookId).getOrNull() ?: run {
            sendJson(output, 200, json.encodeToString(ReaderStudioSearchDto(bookId, term, emptyList())))
            return
        }
        val needle = term.lowercase(Locale.US)
        val hits = mutableListOf<ReaderStudioSearchHitDto>()
        for ((chIdx, chapter) in parsed.chapters.withIndex()) {
            for (block in chapter.blocks) {
                val lower = block.text.lowercase(Locale.US)
                val matchAt = lower.indexOf(needle)
                if (matchAt >= 0) {
                    val start = (matchAt - 48).coerceAtLeast(0)
                    val end = (matchAt + term.length + 96).coerceAtMost(block.text.length)
                    val prefix = if (start > 0) "…" else ""
                    val suffix = if (end < block.text.length) "…" else ""
                    val snippet = prefix + block.text.substring(start, end).replace('\n', ' ').trim() + suffix
                    hits.add(
                        ReaderStudioSearchHitDto(
                            positionIndex = chIdx,
                            chapterTitle = chapter.title.ifBlank { "Chapter ${chIdx + 1}" },
                            snippet = snippet,
                        )
                    )
                    if (hits.size >= 40) break
                }
            }
            if (hits.size >= 40) break
        }
        sendJson(output, 200, json.encodeToString(ReaderStudioSearchDto(bookId, term, hits)))
    }

    private suspend fun handleGetNotes(output: OutputStream, query: String) {
        val repo = repository ?: run {
            sendJson(output, 500, """{"ok":false,"error":"Unavailable"}""")
            return
        }
        val bookId = parseQueryParam(query, "bookId")
        val notes = repo.getAllNotesSync()
            .let { list -> if (!bookId.isNullOrBlank()) list.filter { it.bookId == bookId } else list }
            .sortedByDescending { it.updatedAt }
            .map { it.toDto() }
        sendJson(output, 200, json.encodeToString(notes))
    }

    private suspend fun handleSaveNote(
        input: BufferedInputStream,
        output: OutputStream,
        contentLength: Long,
    ) {
        val repo = repository ?: run {
            sendJson(output, 500, """{"ok":false,"error":"Unavailable"}""")
            return
        }
        val body = readBodyUtf8(input, contentLength) ?: run {
            sendJson(output, 400, """{"ok":false,"error":"Invalid body"}""")
            return
        }
        val req = runCatching { json.decodeFromString<SaveBookNoteRequest>(body) }.getOrNull() ?: run {
            sendJson(output, 400, """{"ok":false,"error":"Invalid JSON"}""")
            return
        }
        if (req.bookId.isBlank()) {
            sendJson(output, 400, """{"ok":false,"error":"bookId is required"}""")
            return
        }
        val existing = req.id?.let { id -> repo.getAllNotesSync().firstOrNull { it.id == id } }
        val now = System.currentTimeMillis()
        val entity = BookNoteEntity(
            id = existing?.id ?: 0L,
            bookId = req.bookId,
            bookTitle = req.bookTitle.ifBlank { existing?.bookTitle ?: req.bookId },
            format = req.format.ifBlank { existing?.format ?: "EPUB" },
            positionIndex = req.positionIndex,
            chapterTitle = req.chapterTitle.ifBlank { existing?.chapterTitle ?: "Section ${req.positionIndex + 1}" },
            anchorsEncoded = req.anchorsEncoded.ifBlank { existing?.anchorsEncoded.orEmpty() },
            quotedText = req.quotedText.ifBlank { existing?.quotedText.orEmpty() },
            noteText = req.noteText.trim(),
            scrollPermille = req.scrollPermille.coerceIn(0, 1000),
            createdAt = existing?.createdAt ?: now,
            updatedAt = now,
        )
        val savedId = repo.saveNote(entity)
        val saved = entity.copy(id = if (savedId > 0L) savedId else entity.id)
        onActivity(if (existing == null) "Saved note in ${saved.bookTitle}" else "Updated note in ${saved.bookTitle}")
        sendJson(output, 200, json.encodeToString(saved.toDto()))
    }

    private suspend fun handleDeleteNote(output: OutputStream, query: String) {
        val repo = repository ?: run {
            sendJson(output, 500, """{"ok":false,"error":"Unavailable"}""")
            return
        }
        val id = parseQueryParam(query, "id")?.toLongOrNull() ?: run {
            sendJson(output, 400, """{"ok":false,"error":"Missing note id"}""")
            return
        }
        val target = repo.getAllNotesSync().firstOrNull { it.id == id }
        if (target != null) {
            repo.deleteNote(target)
            onActivity("Deleted note in ${target.bookTitle}")
        }
        sendJson(output, 200, """{"ok":true}""")
    }

    private suspend fun handleGetBookmarks(output: OutputStream, query: String) {
        val repo = repository ?: run {
            sendJson(output, 500, """{"ok":false,"error":"Unavailable"}""")
            return
        }
        val bookId = parseQueryParam(query, "bookId")
        val bookmarks = repo.getAllBookmarksSync()
            .let { list -> if (!bookId.isNullOrBlank()) list.filter { it.bookId == bookId } else list }
            .sortedByDescending { it.createdAt }
            .map { it.toDto() }
        sendJson(output, 200, json.encodeToString(bookmarks))
    }

    private suspend fun handleToggleBookmark(
        input: BufferedInputStream,
        output: OutputStream,
        contentLength: Long,
    ) {
        val repo = repository ?: run {
            sendJson(output, 500, """{"ok":false,"error":"Unavailable"}""")
            return
        }
        val body = readBodyUtf8(input, contentLength) ?: run {
            sendJson(output, 400, """{"ok":false,"error":"Invalid body"}""")
            return
        }
        val req = runCatching { json.decodeFromString<ToggleBookBookmarkRequest>(body) }.getOrNull() ?: run {
            sendJson(output, 400, """{"ok":false,"error":"Invalid JSON"}""")
            return
        }
        val existing = repo.getAllBookmarksSync().firstOrNull {
            it.bookId == req.bookId && it.positionIndex == req.positionIndex
        }
        val fmt = BookFormat.entries.firstOrNull { it.name.equals(req.format, ignoreCase = true) } ?: BookFormat.EPUB
        if (existing != null) {
            repo.deleteBookmark(existing)
            onActivity("Removed bookmark: ${existing.positionLabel}")
            sendJson(output, 200, """{"ok":true,"bookmarked":false}""")
        } else {
            repo.toggleBookmark(
                bookId = req.bookId,
                bookTitle = req.bookTitle.ifBlank { req.bookId },
                format = fmt,
                positionIndex = req.positionIndex,
                positionLabel = req.positionLabel.ifBlank { "Chapter ${req.positionIndex + 1}" },
                snippet = req.snippet,
                currentlyBookmarked = false,
                scrollPermille = req.scrollPermille,
            )
            onActivity("Bookmarked ${req.bookTitle.ifBlank { req.bookId }}")
            sendJson(output, 200, """{"ok":true,"bookmarked":true}""")
        }
    }

    private suspend fun handleDeleteBookmark(output: OutputStream, query: String) {
        val repo = repository ?: run {
            sendJson(output, 500, """{"ok":false,"error":"Unavailable"}""")
            return
        }
        val id = parseQueryParam(query, "id")?.toLongOrNull() ?: run {
            sendJson(output, 400, """{"ok":false,"error":"Missing bookmark id"}""")
            return
        }
        val target = repo.getAllBookmarksSync().firstOrNull { it.id == id }
        if (target != null) {
            repo.deleteBookmark(target)
            onActivity("Removed bookmark: ${target.positionLabel}")
        }
        sendJson(output, 200, """{"ok":true}""")
    }

    private suspend fun handleSaveProgress(
        input: BufferedInputStream,
        output: OutputStream,
        contentLength: Long,
    ) {
        val repo = repository ?: run {
            sendJson(output, 500, """{"ok":false,"error":"Unavailable"}""")
            return
        }
        val body = readBodyUtf8(input, contentLength) ?: run {
            sendJson(output, 400, """{"ok":false,"error":"Invalid body"}""")
            return
        }
        val req = runCatching { json.decodeFromString<SaveProgressRequest>(body) }.getOrNull() ?: run {
            sendJson(output, 400, """{"ok":false,"error":"Invalid JSON"}""")
            return
        }
        val fmt = BookFormat.entries.firstOrNull { it.name.equals(req.format, ignoreCase = true) } ?: BookFormat.EPUB
        repo.saveProgress(
            bookId = req.bookId,
            title = req.title.ifBlank { req.bookId },
            author = req.author,
            format = fmt,
            positionIndex = req.positionIndex,
            totalPositions = req.totalPositions.coerceAtLeast(1),
        )
        sendJson(output, 200, """{"ok":true}""")
    }

    private suspend fun handleDownloadNotesBackup(output: OutputStream) {
        val repo = repository
        if (repo == null) {
            sendJson(output, 500, """{"ok":false,"error":"Backup service unavailable"}""")
            return
        }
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
        val dateStamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val fileName = "EReader-NotesBackup-$dateStamp.zip"
        sendDownloadResponse(output, fileName, "application/zip", zipBytes)
        onBookChanged("Exported notes backup (${notes.size} notes, ${bookmarks.size} bookmarks)")
    }

    private suspend fun handleDownloadFullBackup(output: OutputStream) {
        val repo = repository
        if (repo == null) {
            sendJson(output, 500, """{"ok":false,"error":"Backup service unavailable"}""")
            return
        }
        val bookmarks = repo.getAllBookmarksSync()
        val notes = repo.getAllNotesSync()
        val progress = repo.getAllProgressSync()
        val settings = repo.getPortableSettingsSync()
        val dateStamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val fileName = "EReader-FullBackup-$dateStamp.zip"
        val tempZip = File(booksDir.parentFile ?: booksDir, ".wifi_full_backup_${System.currentTimeMillis()}.zip")
        try {
            val bookCount = FileOutputStream(tempZip).use { fos ->
                EReaderNotesBackup.writeFullBackupZip(
                    output = fos,
                    booksDir = booksDir,
                    bookmarks = bookmarks,
                    notes = notes,
                    progress = progress,
                    settings = settings,
                )
            }
            sendFileDownloadResponse(output, fileName, "application/zip", tempZip)
            onBookChanged("Exported full backup ($bookCount books, ${notes.size} notes)")
        } catch (t: Throwable) {
            sendJson(output, 500, """{"ok":false,"error":${jsonString(t.message ?: "Backup failed")}}""")
        } finally {
            runCatching { tempZip.delete() }
        }
    }

    private suspend fun handleBackupRestoreUpload(
        input: BufferedInputStream,
        output: OutputStream,
        query: String,
        contentLength: Long,
    ) {
        val repo = repository
        if (repo == null) {
            sendJson(output, 500, """{"ok":false,"error":"Restore service unavailable"}""")
            return
        }
        val rawName = parseQueryParam(query, "name").orEmpty().ifBlank { "backup.zip" }
        val ext = rawName.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext != "zip" && ext != "json") {
            sendJson(output, 400, """{"ok":false,"error":"Upload a .zip or .json E-Reader backup file"}""")
            return
        }
        if (contentLength <= 0L) {
            sendJson(output, 400, """{"ok":false,"error":"Empty backup file"}""")
            return
        }

        val tempFile = File(booksDir.parentFile ?: booksDir, ".wifi_restore_${System.currentTimeMillis()}.$ext")
        try {
            FileOutputStream(tempFile).use { fos ->
                val buf = ByteArray(32 * 1024)
                var remaining = contentLength
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val read = input.read(buf, 0, toRead)
                    if (read == -1) break
                    fos.write(buf, 0, read)
                    remaining -= read
                }
            }
            val res = EReaderNotesBackup.restoreBackupFile(tempFile, repo)
            if (res.filesProcessed == 0) {
                sendJson(output, 400, """{"ok":false,"error":"No valid E-Reader books or notes found inside backup"}""")
                return
            }
            val summary = buildString {
                val parts = mutableListOf<String>()
                if (res.booksRestored > 0) parts.add("${res.booksRestored} book(s)")
                if (res.notesAdded > 0) parts.add("${res.notesAdded} note(s)")
                if (res.bookmarksAdded > 0) parts.add("${res.bookmarksAdded} bookmark(s)")
                if (res.progressRestored > 0) parts.add("${res.progressRestored} reading spot(s)")
                append(if (parts.isEmpty()) "Backup already up to date" else "Restored ${parts.joinToString(", ")}")
            }
            onBookChanged(summary)
            sendJson(
                output,
                200,
                """{"ok":true,"isBackup":true,"summary":${jsonString(summary)},"booksRestored":${res.booksRestored},"notesAdded":${res.notesAdded},"bookmarksAdded":${res.bookmarksAdded},"progressRestored":${res.progressRestored}}""",
            )
        } catch (t: Throwable) {
            sendJson(output, 500, """{"ok":false,"error":${jsonString(t.message ?: "Restore failed")}}""")
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    private fun handleBinaryUpload(
        input: BufferedInputStream,
        output: OutputStream,
        query: String,
        contentLength: Long,
    ) {
        val rawName = parseQueryParam(query, "name").orEmpty()
        val safeName = FreeBooksCatalog.sanitizeBookFileName(rawName)
        val ext = safeName.substringAfterLast('.', "").lowercase(Locale.US)

        if (BookFormat.fromExtension(ext) == null) {
            sendJson(output, 400, """{"ok":false,"error":"Unsupported file type. Upload .epub, .pdf, .txt, .md, or backup .zip/.json"}""")
            return
        }
        if (contentLength <= 0L) {
            sendJson(output, 400, """{"ok":false,"error":"Empty upload"}""")
            return
        }

        val target = File(booksDir, safeName)
        val temp = File(booksDir, ".$safeName.upload")
        try {
            FileOutputStream(temp).use { fos ->
                val buf = ByteArray(32 * 1024)
                var remaining = contentLength
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val read = input.read(buf, 0, toRead)
                    if (read == -1) break
                    fos.write(buf, 0, read)
                    remaining -= read
                }
            }
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.delete()
                sendJson(output, 500, """{"ok":false,"error":"Could not save file on phone"}""")
                return
            }
            ReaderEntryPoint.notifyLibraryChanged()
            onBookChanged("Received: ${target.name}")
            sendJson(output, 200, """{"ok":true,"name":${jsonString(target.name)},"size":${target.length()}}""")
        } catch (t: Throwable) {
            temp.delete()
            sendJson(output, 500, """{"ok":false,"error":${jsonString(t.message ?: "Upload failed")}}""")
        }
    }

    private suspend fun handleRemoteUrlUpload(
        input: BufferedInputStream,
        output: OutputStream,
        contentLength: Long,
    ) {
        if (contentLength <= 0L || contentLength > 4096L) {
            sendJson(output, 400, """{"ok":false,"error":"Invalid URL payload"}""")
            return
        }
        val urlText = readBodyUtf8(input, contentLength)?.trim().orEmpty()
        val result = FreeBooksCatalog.downloadBookToDir(urlText, booksDir)
        result.onSuccess { file ->
            ReaderEntryPoint.notifyLibraryChanged()
            onBookChanged("Downloaded: ${file.name}")
            sendJson(output, 200, """{"ok":true,"name":${jsonString(file.name)},"size":${file.length()}}""")
        }.onFailure { err ->
            sendJson(output, 400, """{"ok":false,"error":${jsonString(err.message ?: "Download failed")}}""")
        }
    }

    private fun handleDelete(output: OutputStream, query: String) {
        val name = parseQueryParam(query, "name").orEmpty()
        val root = booksDir.canonicalFile
        val target = File(root, name).canonicalFile
        if (!target.path.startsWith(root.path) || !target.isFile) {
            sendJson(output, 404, """{"ok":false,"error":"Book not found"}""")
            return
        }
        val deleted = target.delete()
        if (deleted) {
            ReaderEntryPoint.notifyLibraryChanged()
            onBookChanged("Removed: ${target.name}")
            sendJson(output, 200, """{"ok":true}""")
        } else {
            sendJson(output, 500, """{"ok":false,"error":"Could not delete file"}""")
        }
    }

    private fun onActivity(msg: String) {
        onBookChanged(msg)
    }

    private fun BookNoteEntity.toDto(): ReaderStudioNoteDto {
        val decoded = WordNoteUtils.decodeAnchors(anchorsEncoded).map {
            ReaderStudioAnchorDto(p = it.paragraphIndex, s = it.startChar, e = it.endChar)
        }
        return ReaderStudioNoteDto(
            id = id,
            bookId = bookId,
            bookTitle = bookTitle,
            format = format,
            positionIndex = positionIndex,
            chapterTitle = chapterTitle,
            anchorsEncoded = anchorsEncoded,
            anchors = decoded,
            quotedText = quotedText,
            noteText = noteText,
            scrollPermille = scrollPermille,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
    }

    private fun BookBookmarkEntity.toDto(): ReaderStudioBookmarkDto = ReaderStudioBookmarkDto(
        id = id,
        bookId = bookId,
        bookTitle = bookTitle,
        format = format,
        positionIndex = positionIndex,
        positionLabel = positionLabel,
        snippet = snippet,
        scrollPermille = scrollPermille,
        createdAt = createdAt,
    )

    private fun readBodyUtf8(input: BufferedInputStream, contentLength: Long): String? {
        if (contentLength <= 0L || contentLength > 2 * 1024 * 1024L) return null
        val bytes = ByteArray(contentLength.toInt())
        var offset = 0
        while (offset < bytes.size) {
            val r = input.read(bytes, offset, bytes.size - offset)
            if (r == -1) break
            offset += r
        }
        return String(bytes, 0, offset, Charsets.UTF_8)
    }

    private fun buildBooksJson(): String {
        val files = booksDir.listFiles()
            ?.filter { it.isFile && !it.name.startsWith(".") && BookFormat.fromExtension(it.extension) != null }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        val items = files.joinToString(",") { f ->
            """{"name":${jsonString(f.name)},"size":${f.length()}}"""
        }
        return """{"books":[$items]}"""
    }

    private fun handleFontsCss(output: OutputStream) {
        val css = buildString {
            if (fontFaces.isEmpty()) {
                append("/* Light system Akkurat font not present on this device */\n")
            } else {
                for (face in fontFaces) {
                    val styleStr = if (face.italic) "italic" else "normal"
                    append("@font-face {\n")
                    append("  font-family: 'LightAkkurat';\n")
                    append("  src: url('/api/font?i=${face.index}') format('${face.formatHint}');\n")
                    append("  font-weight: ${face.weight};\n")
                    append("  font-style: $styleStr;\n")
                    append("  font-display: swap;\n")
                    append("}\n")
                }
            }
        }
        sendResponse(
            output = output,
            status = 200,
            contentType = "text/css; charset=utf-8",
            body = css.toByteArray(Charsets.UTF_8),
            cacheControl = "public, max-age=3600",
        )
    }

    private fun handleFontFile(output: OutputStream, query: String) {
        val idx = parseQueryParam(query, "i")?.toIntOrNull()
        val face = idx?.let { i -> fontFaces.firstOrNull { it.index == i } }
        if (face == null || !face.file.exists() || !face.file.canRead()) {
            sendResponse(output, 404, "text/plain; charset=utf-8", "Font not found".toByteArray(Charsets.UTF_8))
            return
        }
        val bytes = runCatching { face.file.readBytes() }.getOrNull()
        if (bytes == null) {
            sendResponse(output, 404, "text/plain; charset=utf-8", "Font unreadable".toByteArray(Charsets.UTF_8))
            return
        }
        sendResponse(
            output = output,
            status = 200,
            contentType = face.mimeType,
            body = bytes,
            cacheControl = "public, max-age=86400",
        )
    }

    private fun sendJson(output: OutputStream, status: Int, body: String) {
        sendResponse(output, status, "application/json; charset=utf-8", body.toByteArray(Charsets.UTF_8))
    }

    private fun sendResponse(
        output: OutputStream,
        status: Int,
        contentType: String,
        body: ByteArray,
        cacheControl: String = "no-store",
    ) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Internal Server Error"
        }
        val header = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: $cacheControl\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun sendDownloadResponse(output: OutputStream, fileName: String, contentType: String, body: ByteArray) {
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Disposition: attachment; filename=\"$fileName\"\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun sendFileDownloadResponse(output: OutputStream, fileName: String, contentType: String, file: File) {
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Disposition: attachment; filename=\"$fileName\"\r\n")
            append("Content-Length: ${file.length()}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        val buf = ByteArray(32 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val r = fis.read(buf)
                if (r <= 0) break
                output.write(buf, 0, r)
            }
        }
        output.flush()
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
            if (baos.size() > 8192) break
        }
        return baos.toString("ISO-8859-1")
    }

    private fun parseQueryParam(query: String, key: String): String? {
        if (query.isBlank()) return null
        for (pair in query.split('&')) {
            val k = pair.substringBefore('=')
            if (k == key) {
                val v = pair.substringAfter('=', "")
                return runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
            }
        }
        return null
    }

    private fun jsonString(value: String): String {
        val escaped = value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "")
        return "\"$escaped\""
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS: Long = 5L * 60L * 1000L

        fun discoverLightSystemFonts(): List<ReaderStudioFontFace> {
            return runCatching {
                val seen = HashSet<Pair<Int, Boolean>>()
                SystemFonts.getAvailableFonts()
                    .filter { it.file?.name?.contains("Akkurat", ignoreCase = true) == true }
                    .sortedWith(compareBy({ it.style.weight }, { it.style.slant }))
                    .mapNotNull { font ->
                        val file = font.file ?: return@mapNotNull null
                        if (!file.exists() || !file.canRead()) return@mapNotNull null
                        val weight = font.style.weight
                        val italic = font.style.slant != 0
                        if (!seen.add(weight to italic)) return@mapNotNull null
                        val ext = file.extension.lowercase(Locale.US)
                        val (mime, fmt) = when (ext) {
                            "otf" -> "font/otf" to "opentype"
                            "woff2" -> "font/woff2" to "woff2"
                            else -> "font/ttf" to "truetype"
                        }
                        Triple(file, weight to italic, mime to fmt)
                    }
                    .mapIndexed { idx, (file, stylePair, typePair) ->
                        ReaderStudioFontFace(
                            index = idx,
                            file = file,
                            weight = stylePair.first,
                            italic = stylePair.second,
                            mimeType = typePair.first,
                            formatHint = typePair.second,
                        )
                    }
            }.getOrDefault(emptyList())
        }

        fun findLocalIpv4Address(): String? {
            val candidates = mutableListOf<Pair<Int, String>>()
            val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return null
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.lowercase(Locale.US)
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        val priority = when {
                            name.startsWith("wlan") || name.startsWith("en") -> 0
                            name.startsWith("eth") || name.startsWith("ap") -> 1
                            else -> 2
                        }
                        candidates.add(priority to host)
                    }
                }
            }
            return candidates.sortedBy { it.first }.firstOrNull()?.second
        }

        private val STUDIO_PAGE_HTML = $$"""
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Light Phone E-Reader — Desktop Study Studio</title>
<link rel="stylesheet" href="/api/fonts.css">
<style>
  :root {
    --bg: #f7f6f2;
    --panel: #ffffff;
    --panel-alt: #f0eee8;
    --ink: #141414;
    --ink-2: #575550;
    --ink-3: #8c8880;
    --line: #dedbd3;
    --line-strong: #141414;
    --accent-bg: #141414;
    --accent-fg: #ffffff;
    --ul-bg: rgba(20, 20, 20, 0.08);
    --ul-border: #141414;
    --font-ui: "LightAkkurat", -apple-system, BlinkMacSystemFont, "Inter", "Segoe UI", Roboto, sans-serif;
    --font-read: var(--font-ui);
    --read-size: 19px;
  }
  body.dark {
    --bg: #0c0c0c;
    --panel: #121212;
    --panel-alt: #1a1a1a;
    --ink: #f3f2ee;
    --ink-2: #b0ada5;
    --ink-3: #78756e;
    --line: #2a2a28;
    --line-strong: #f3f2ee;
    --accent-bg: #f3f2ee;
    --accent-fg: #0c0c0c;
    --ul-bg: rgba(255, 255, 255, 0.12);
    --ul-border: #f3f2ee;
  }
  body.serif {
    --font-read: Georgia, "Iowan Old Style", "Palatino Linotype", "Book Antiqua", serif;
  }
  * { box-sizing: border-box; }
  html, body { height: 100%; margin: 0; padding: 0; background: var(--bg); color: var(--ink); font-family: var(--font-ui); -webkit-font-smoothing: antialiased; }
  .app { display: grid; grid-template-rows: 52px 1fr; height: 100vh; overflow: hidden; }

  /* Topbar */
  .topbar {
    display: flex; align-items: center; justify-content: space-between; gap: 12px;
    padding: 0 16px; background: var(--panel); border-bottom: 1px solid var(--line);
  }
  .brand { display: flex; align-items: center; gap: 10px; min-width: 0; }
  .brand-mark {
    width: 24px; height: 24px; border-radius: 50%; border: 1.5px solid var(--ink);
    display: inline-flex; align-items: center; justify-content: center; font-size: 11px; font-weight: 700; flex-shrink: 0;
  }
  .brand-title { font-size: 14px; font-weight: 600; letter-spacing: -0.01em; white-space: nowrap; }
  .brand-sub { font-size: 11px; color: var(--ink-3); text-transform: uppercase; letter-spacing: 0.08em; white-space: nowrap; }
  .pill-sync {
    font-size: 11px; color: var(--ink-2); background: var(--panel-alt); border: 1px solid var(--line);
    border-radius: 999px; padding: 3px 9px; white-space: nowrap;
  }
  .top-controls { display: flex; align-items: center; gap: 6px; flex-wrap: nowrap; overflow-x: auto; }
  .btn {
    border: 1px solid var(--line); background: var(--panel); color: var(--ink);
    border-radius: 6px; padding: 6px 10px; font-size: 12px; font-weight: 500; cursor: pointer;
    display: inline-flex; align-items: center; gap: 5px; white-space: nowrap; text-decoration: none;
  }
  .btn:hover { border-color: var(--line-strong); }
  .btn.primary { background: var(--accent-bg); color: var(--accent-fg); border-color: var(--accent-bg); }
  .btn.active { background: var(--accent-bg); color: var(--accent-fg); border-color: var(--accent-bg); }
  .btn:disabled { opacity: 0.4; cursor: default; }

  /* 3-pane Workspace */
  .workspace { display: grid; grid-template-columns: 280px 1fr 340px; min-height: 0; overflow: hidden; }
  .pane { display: flex; flex-direction: column; min-height: 0; overflow: hidden; }
  .left { background: var(--panel); border-right: 1px solid var(--line); }
  .center { background: var(--bg); position: relative; }
  .right { background: var(--panel); border-left: 1px solid var(--line); }

  /* Tabs */
  .tabs { display: grid; grid-template-columns: repeat(4, 1fr); border-bottom: 1px solid var(--line); background: var(--panel-alt); }
  .tab {
    border: 0; background: transparent; color: var(--ink-2); font-size: 11px; font-weight: 600;
    letter-spacing: 0.04em; text-transform: uppercase; padding: 10px 4px; cursor: pointer;
    border-bottom: 2px solid transparent;
  }
  .tab.active { color: var(--ink); border-bottom-color: var(--ink); background: var(--panel); }

  .pane-scroll { flex: 1; overflow-y: auto; padding: 12px; }
  .section-label { font-size: 10px; font-weight: 700; text-transform: uppercase; letter-spacing: 0.09em; color: var(--ink-3); margin: 12px 0 6px; }
  .section-label:first-child { margin-top: 2px; }

  /* Library Cards */
  .book-item {
    padding: 10px; border: 1px solid var(--line); border-radius: 7px; margin-bottom: 8px;
    cursor: pointer; background: var(--panel); transition: border-color .12s;
  }
  .book-item:hover { border-color: var(--line-strong); }
  .book-item.active { border-color: var(--line-strong); background: var(--panel-alt); }
  .book-top { display: flex; justify-content: space-between; align-items: flex-start; gap: 6px; }
  .book-title { font-size: 13px; font-weight: 600; line-height: 1.3; word-break: break-word; }
  .badge {
    font-size: 10px; font-weight: 700; letter-spacing: 0.04em; padding: 2px 5px; border-radius: 4px;
    border: 1px solid var(--line); color: var(--ink-2); flex-shrink: 0;
  }
  .book-author { font-size: 11px; color: var(--ink-2); margin-top: 2px; }
  .book-meta { display: flex; justify-content: space-between; font-size: 11px; color: var(--ink-3); margin-top: 6px; }
  .pbar { height: 3px; background: var(--line); border-radius: 2px; margin-top: 6px; overflow: hidden; }
  .pbar > div { height: 100%; background: var(--ink); }

  /* TOC & Search */
  .toc-item {
    padding: 8px 10px; border-radius: 6px; cursor: pointer; font-size: 13px; color: var(--ink-2);
    border: 1px solid transparent; margin-bottom: 2px; display: flex; gap: 8px; align-items: baseline;
  }
  .toc-item:hover { background: var(--panel-alt); color: var(--ink); }
  .toc-item.active { background: var(--accent-bg); color: var(--accent-fg); font-weight: 600; }
  .toc-num { font-size: 11px; opacity: 0.6; min-width: 24px; }

  .search-box { display: flex; gap: 6px; margin-bottom: 10px; }
  .input {
    width: 100%; padding: 8px 10px; font-size: 13px; border: 1px solid var(--line);
    border-radius: 6px; background: var(--bg); color: var(--ink); font-family: var(--font-ui);
  }
  .input:focus { outline: none; border-color: var(--line-strong); }
  .hit {
    padding: 9px; border: 1px solid var(--line); border-radius: 6px; margin-bottom: 7px; cursor: pointer;
    background: var(--panel);
  }
  .hit:hover { border-color: var(--line-strong); }
  .hit-ch { font-size: 11px; font-weight: 700; color: var(--ink-2); margin-bottom: 3px; }
  .hit-snip { font-size: 12px; color: var(--ink); line-height: 1.45; }

  /* Transfer / Backup panel */
  .drop {
    border: 1.5px dashed var(--ink-3); border-radius: 8px; padding: 18px 12px; text-align: center;
    cursor: pointer; background: var(--bg); transition: border-color .15s;
  }
  .drop.over { border-color: var(--ink); background: var(--panel-alt); }
  .drop p { margin: 0 0 8px; font-size: 12px; color: var(--ink-2); line-height: 1.4; }
  .stack { display: flex; flex-direction: column; gap: 7px; }
  .status-line { font-size: 12px; color: var(--ink-2); min-height: 16px; margin-top: 6px; line-height: 1.4; }
  .file-row {
    display: flex; justify-content: space-between; align-items: center; gap: 8px;
    padding: 7px 0; border-bottom: 1px solid var(--line); font-size: 12px;
  }
  .file-row:last-child { border-bottom: 0; }

  /* Center Reading Canvas */
  .reader-grid { flex: 1; display: grid; grid-template-columns: 1fr; min-height: 0; overflow: hidden; }
  .reader-grid.split { grid-template-columns: 1fr 1fr; }
  .reader-col { display: flex; flex-direction: column; min-height: 0; overflow: hidden; }
  .reader-col + .reader-col { border-left: 1px solid var(--line); }

  .reader-bar {
    display: flex; align-items: center; justify-content: space-between; gap: 10px;
    padding: 10px 20px; border-bottom: 1px solid var(--line); background: var(--panel);
  }
  .reader-title-wrap { min-width: 0; }
  .reader-title { font-size: 15px; font-weight: 600; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  .reader-sub { font-size: 12px; color: var(--ink-2); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  .reader-actions { display: flex; align-items: center; gap: 6px; flex-shrink: 0; }

  .canvas-scroll { flex: 1; overflow-y: auto; padding: 32px 24px 96px; }
  .measure { max-width: 660px; margin: 0 auto; font-family: var(--font-read); font-size: var(--read-size); line-height: 1.72; }
  .ch-header { margin-bottom: 26px; padding-bottom: 14px; border-bottom: 1px solid var(--line); }
  .ch-header h1 { font-size: 1.45em; margin: 0 0 4px; font-weight: 600; letter-spacing: -0.015em; line-height: 1.25; }
  .ch-header .ch-book { font-family: var(--font-ui); font-size: 12px; color: var(--ink-3); text-transform: uppercase; letter-spacing: 0.08em; }

  .blk { margin: 0 0 1.05em; position: relative; }
  .blk.heading { font-family: var(--font-ui); font-size: 1.08em; font-weight: 700; margin-top: 1.5em; margin-bottom: 0.6em; }
  .blk.quote { padding-left: 16px; border-left: 2px solid var(--line-strong); color: var(--ink-2); font-style: italic; }
  .ul-span {
    background: var(--ul-bg); border-bottom: 2px solid var(--ul-border); border-radius: 2px;
    cursor: pointer; padding: 0 1px;
  }
  .ul-span:hover { opacity: 0.8; }

  .nav-footer {
    max-width: 660px; margin: 36px auto 0; padding-top: 18px; border-top: 1px solid var(--line);
    display: flex; justify-content: space-between; align-items: center; gap: 12px; font-family: var(--font-ui);
  }

  /* PDF Viewer */
  .pdf-wrap { display: flex; flex-direction: column; align-items: center; gap: 14px; }
  .pdf-toolbar {
    display: flex; align-items: center; gap: 8px; flex-wrap: wrap; justify-content: center;
    padding: 8px 12px; background: var(--panel); border: 1px solid var(--line); border-radius: 8px;
  }
  .pdf-img {
    max-width: 100%; height: auto; background: #fff; border: 1px solid var(--line);
    box-shadow: 0 4px 20px rgba(0,0,0,0.08); border-radius: 3px;
  }
  body.dark .pdf-img.invert { filter: invert(0.92) hue-rotate(180deg); }

  /* Right Study Notebook */
  .nb-head { padding: 12px 14px 8px; border-bottom: 1px solid var(--line); }
  .nb-head-row { display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px; }
  .nb-title { font-size: 13px; font-weight: 700; letter-spacing: 0.02em; }
  .chips { display: flex; gap: 5px; flex-wrap: wrap; }
  .chip {
    font-size: 11px; padding: 4px 8px; border-radius: 999px; border: 1px solid var(--line);
    background: transparent; color: var(--ink-2); cursor: pointer;
  }
  .chip.active { background: var(--accent-bg); color: var(--accent-fg); border-color: var(--accent-bg); }

  .editor-box { padding: 12px 14px; border-bottom: 1px solid var(--line); background: var(--panel-alt); }
  .quote-preview {
    font-family: var(--font-read); font-size: 13px; font-style: italic; color: var(--ink-2);
    border-left: 2px solid var(--line-strong); padding: 4px 8px; margin-bottom: 8px;
    max-height: 76px; overflow-y: auto; line-height: 1.4;
  }
  textarea.note-input {
    width: 100%; min-height: 82px; resize: vertical; padding: 9px 10px;
    border: 1px solid var(--line); border-radius: 6px; background: var(--panel); color: var(--ink);
    font-family: var(--font-ui); font-size: 13px; line-height: 1.5;
  }
  textarea.note-input:focus { outline: none; border-color: var(--line-strong); }
  .editor-actions { display: flex; justify-content: space-between; align-items: center; margin-top: 8px; gap: 6px; }

  .note-card {
    padding: 10px 12px; border: 1px solid var(--line); border-radius: 7px; margin-bottom: 8px;
    background: var(--panel);
  }
  .note-card:hover { border-color: var(--ink-3); }
  .note-ref { font-size: 11px; font-weight: 700; color: var(--ink-2); cursor: pointer; }
  .note-ref:hover { text-decoration: underline; color: var(--ink); }
  .note-quote {
    font-family: var(--font-read); font-size: 12.5px; color: var(--ink-2); margin: 5px 0;
    padding-left: 8px; border-left: 2px solid var(--line); font-style: italic;
  }
  .note-body { font-size: 13px; line-height: 1.5; white-space: pre-wrap; margin: 5px 0 0; }
  .note-foot { display: flex; justify-content: space-between; align-items: center; margin-top: 8px; font-size: 11px; color: var(--ink-3); }

  /* Floating Selection Popover */
  .popover {
    position: fixed; z-index: 999; display: none; gap: 4px; padding: 5px;
    background: var(--accent-bg); color: var(--accent-fg); border-radius: 8px;
    box-shadow: 0 8px 24px rgba(0,0,0,0.25);
  }
  .popover.show { display: flex; }
  .pop-btn {
    border: 0; background: transparent; color: var(--accent-fg); font-size: 12px; font-weight: 600;
    padding: 6px 9px; border-radius: 5px; cursor: pointer; white-space: nowrap;
  }
  .pop-btn:hover { background: rgba(128,128,128,0.28); }

  .empty { text-align: center; color: var(--ink-3); font-size: 13px; padding: 28px 14px; line-height: 1.5; }
  .toast {
    position: fixed; bottom: 18px; left: 50%; transform: translateX(-50%);
    background: var(--accent-bg); color: var(--accent-fg); padding: 8px 14px; border-radius: 999px;
    font-size: 12px; font-weight: 600; opacity: 0; pointer-events: none; transition: opacity .18s; z-index: 1000;
  }
  .toast.show { opacity: 1; }

  @media (max-width: 1024px) {
    .workspace { grid-template-columns: 240px 1fr 290px; }
  }
  @media (max-width: 820px) {
    .workspace { grid-template-columns: 1fr; }
    .left, .right { display: none; }
    .left.mobile-open, .right.mobile-open { display: flex; position: fixed; inset: 52px 0 0 0; z-index: 40; }
  }
</style>
</head>
<body class="dark">
<div class="app">
  <header class="topbar">
    <div class="brand">
      <span class="brand-mark">L</span>
      <div>
        <div class="brand-title">E-Reader Study Studio</div>
        <div class="brand-sub">Light Phone · Live Local Wi-Fi</div>
      </div>
      <span class="pill-sync" id="syncBadge">Connected</span>
    </div>
    <div class="top-controls">
      <button class="btn" id="btnSplit" title="Compare two chapters or books side-by-side">Split View</button>
      <button class="btn" id="btnFont">Font: Light</button>
      <button class="btn" id="btnSmaller">A−</button>
      <button class="btn" id="btnLarger">A+</button>
      <button class="btn" id="btnTheme">Paper</button>
      <button class="btn primary" id="btnQuickTransfer">Upload / Backup</button>
    </div>
  </header>

  <main class="workspace">
    <!-- LEFT SIDEBAR -->
    <aside class="pane left" id="leftPane">
      <div class="tabs">
        <button class="tab active" data-tab="library">Library</button>
        <button class="tab" data-tab="toc">Chapters</button>
        <button class="tab" data-tab="search">Search</button>
        <button class="tab" data-tab="transfer">Transfer</button>
      </div>
      <div class="pane-scroll" id="leftBody"></div>
    </aside>

    <!-- CENTER READING CANVAS -->
    <section class="pane center">
      <div class="reader-grid" id="readerGrid">
        <!-- Primary Pane -->
        <div class="reader-col" id="primaryCol">
          <div class="reader-bar">
            <div class="reader-title-wrap">
              <div class="reader-title" id="pTitle">Select a Book</div>
              <div class="reader-sub" id="pSub">Choose any book from your Light Phone library</div>
            </div>
            <div class="reader-actions">
              <button class="btn" id="btnBookmark" disabled>☆ Bookmark</button>
              <button class="btn" id="btnAddChapterNote" disabled>+ Note</button>
            </div>
          </div>
          <div class="canvas-scroll" id="primaryScroll">
            <div class="empty">Loading your Light Phone library…</div>
          </div>
        </div>

        <!-- Secondary Split Pane (Hidden until Split View is active) -->
        <div class="reader-col" id="secondaryCol" style="display:none;">
          <div class="reader-bar">
            <div class="reader-title-wrap">
              <div class="reader-title" id="sTitle">Reference Pane</div>
              <div class="reader-sub" id="sSub">Pick any book or chapter to compare</div>
            </div>
            <div class="reader-actions">
              <select class="btn" id="splitBookSelect" style="max-width:150px;"></select>
              <select class="btn" id="splitChapSelect" style="max-width:130px;"></select>
            </div>
          </div>
          <div class="canvas-scroll" id="secondaryScroll">
            <div class="empty">Select a book above to read side-by-side.</div>
          </div>
        </div>
      </div>
    </section>

    <!-- RIGHT STUDY NOTEBOOK -->
    <aside class="pane right" id="rightPane">
      <div class="nb-head">
        <div class="nb-head-row">
          <span class="nb-title">Study Notebook</span>
          <span style="font-size:11px;color:var(--ink-3);" id="nbCount">0 notes</span>
        </div>
        <div class="chips" id="nbChips">
          <button class="chip active" data-filter="chapter">This Section</button>
          <button class="chip" data-filter="book">This Book</button>
          <button class="chip" data-filter="all">All Notes</button>
          <button class="chip" data-filter="bookmarks">Bookmarks</button>
        </div>
      </div>

      <div class="editor-box" id="editorBox">
        <div id="editorQuote" class="quote-preview" style="display:none;"></div>
        <textarea id="noteInput" class="note-input" placeholder="Select any phrase in a book to underline & annotate, or type a chapter note here… (⌘S / Ctrl+S to save)"></textarea>
        <div class="editor-actions">
          <span style="font-size:11px;color:var(--ink-3);" id="editorHint">Ready</span>
          <div style="display:flex;gap:6px;">
            <button class="btn" id="btnCancelEdit" style="display:none;">Cancel</button>
            <button class="btn primary" id="btnSaveNote">Save Note</button>
          </div>
        </div>
      </div>

      <div class="pane-scroll" id="nbList"></div>
    </aside>
  </main>
</div>

<!-- Floating text selection popover -->
<div class="popover" id="selPopover">
  <button class="pop-btn" id="popNote">Underline &amp; Note</button>
  <button class="pop-btn" id="popUnderline">Underline</button>
  <button class="pop-btn" id="popCopy">Copy Quote</button>
</div>

<div class="toast" id="toast"></div>

<script>
const S = {
  library: null,
  leftTab: 'library',
  bookDetail: null,
  chapter: null,
  allNotes: [],
  allBookmarks: [],
  nbFilter: 'chapter',
  splitOpen: false,
  splitBookId: null,
  splitDetail: null,
  splitChapter: null,
  pdfZoom: 100,
  pdfInvert: true,
  fontSize: 19,
  editingNoteId: null,
  draftAnchor: '',
  draftQuote: '',
  pendingSel: null,
};

const $ = id => document.getElementById(id);

function esc(s) {
  return String(s == null ? '' : s)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

function fmtSize(b) {
  if (b < 1024) return b + ' B';
  if (b < 1024 * 1024) return (b / 1024).toFixed(0) + ' KB';
  return (b / (1024 * 1024)).toFixed(1) + ' MB';
}

function fmtDate(ms) {
  if (!ms) return '';
  try { return new Date(ms).toLocaleDateString(undefined, { month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit' }); }
  catch { return ''; }
}

let toastTimer = null;
function showToast(msg) {
  const t = $('toast');
  t.textContent = msg;
  t.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => t.classList.remove('show'), 2400);
}

async function apiGet(url) {
  const res = await fetch(url);
  if (!res.ok) throw new Error('Request failed: ' + res.status);
  return res.json();
}

async function apiPost(url, obj) {
  const res = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(obj || {}),
  });
  if (!res.ok) throw new Error('Request failed: ' + res.status);
  return res.json();
}

async function refreshLibrary(openFirstIfNone) {
  try {
    const [lib, notes, bms] = await Promise.all([
      apiGet('/api/library'),
      apiGet('/api/notes'),
      apiGet('/api/bookmarks'),
    ]);
    S.library = lib;
    S.allNotes = notes || [];
    S.allBookmarks = bms || [];
    $('syncBadge').textContent = (lib.books.length) + ' books · ' + S.allNotes.length + ' notes';
    renderLeft();
    renderNotebook();
    populateSplitSelectors();
    if (openFirstIfNone && !S.chapter && lib.lastBookId) {
      await openBook(lib.lastBookId);
    }
  } catch (e) {
    $('primaryScroll').innerHTML = '<div class="empty">Could not reach Light Phone. Keep the Desktop Study Studio screen open on your phone.</div>';
  }
}

async function openBook(bookId, explicitPos) {
  try {
    const detail = await apiGet('/api/book?id=' + encodeURIComponent(bookId));
    S.bookDetail = detail;
    const pos = explicitPos != null ? explicitPos : (detail.currentPosition || 0);
    await loadChapter(bookId, pos, true);
    renderLeft();
  } catch (e) {
    showToast('Could not open book');
  }
}

async function loadChapter(bookId, pos, syncProgress, opts) {
  const o = opts || {};
  const sameSection = !!(S.chapter && S.chapter.bookId === bookId && S.chapter.positionIndex === pos);
  const preserveScroll = o.preserveScroll != null ? o.preserveScroll : sameSection;
  const ch = await apiGet('/api/chapter?id=' + encodeURIComponent(bookId) + '&pos=' + pos);
  S.chapter = ch;
  $('pTitle').textContent = ch.bookTitle;
  $('pSub').textContent = ch.chapterTitle + (ch.author ? ' · ' + ch.author : '');
  $('btnBookmark').disabled = false;
  $('btnAddChapterNote').disabled = false;
  $('btnBookmark').textContent = ch.bookmarked ? '★ Bookmarked' : '☆ Bookmark';
  $('btnBookmark').classList.toggle('active', !!ch.bookmarked);

  renderPrimaryCanvas(preserveScroll);
  renderNotebook();
  if (S.leftTab === 'toc') renderLeft();

  if (syncProgress) {
    apiPost('/api/progress', {
      bookId: ch.bookId,
      title: ch.bookTitle,
      author: ch.author || '',
      format: ch.format,
      positionIndex: ch.positionIndex,
      totalPositions: ch.totalPositions,
    }).catch(() => {});
  }
}

function renderAnnotatedText(text, blockIdx, notes) {
  const ranges = [];
  (notes || []).forEach(n => {
    (n.anchors || []).forEach(a => {
      if (a.p === blockIdx && a.e > a.s) {
        ranges.push({ s: Math.max(0, a.s), e: Math.min(text.length, a.e), id: n.id });
      }
    });
  });
  if (!ranges.length) return esc(text);
  ranges.sort((a, b) => a.s - b.s);
  let out = '';
  let cursor = 0;
  for (const r of ranges) {
    const s = Math.max(cursor, r.s);
    const e = Math.max(s, r.e);
    if (s > cursor) out += esc(text.slice(cursor, s));
    if (e > s) {
      out += '<span class="ul-span" data-note-id="' + r.id + '">' + esc(text.slice(s, e)) + '</span>';
    }
    cursor = e;
  }
  if (cursor < text.length) out += esc(text.slice(cursor));
  return out;
}

function renderPrimaryCanvas(preserveScroll) {
  const ch = S.chapter;
  const host = $('primaryScroll');
  const savedScroll = preserveScroll ? host.scrollTop : 0;
  if (!ch) {
    host.innerHTML = '<div class="empty">Select a book from your Library to start studying.</div>';
    return;
  }
  if (ch.format === 'PDF') {
    const imgUrl = '/api/pdf-page?id=' + encodeURIComponent(ch.bookId) + '&page=' + ch.positionIndex + '&w=1500';
    host.innerHTML =
      '<div class="pdf-wrap">' +
        '<div class="pdf-toolbar">' +
          '<button class="btn" id="pdfPrev"' + (ch.prevIndex == null ? ' disabled' : '') + '>← Prev</button>' +
          '<span style="font-size:12px;font-weight:600;">Page ' + (ch.positionIndex + 1) + ' / ' + ch.totalPositions + '</span>' +
          '<button class="btn" id="pdfNext"' + (ch.nextIndex == null ? ' disabled' : '') + '>Next →</button>' +
          '<button class="btn" id="pdfZoomOut">−</button>' +
          '<span style="font-size:12px;min-width:40px;text-align:center;">' + S.pdfZoom + '%</span>' +
          '<button class="btn" id="pdfZoomIn">+</button>' +
          '<button class="btn" id="pdfInvertBtn">' + (S.pdfInvert ? 'Paper' : 'Invert') + '</button>' +
        '</div>' +
        '<img class="pdf-img ' + (S.pdfInvert ? 'invert' : '') + '" id="pdfPageImg" src="' + imgUrl + '" style="width:' + S.pdfZoom + '%;" alt="PDF Page ' + (ch.positionIndex + 1) + '">' +
      '</div>';
    const prev = $('pdfPrev'), next = $('pdfNext');
    if (prev) prev.onclick = () => ch.prevIndex != null && loadChapter(ch.bookId, ch.prevIndex, true, { preserveScroll: false });
    if (next) next.onclick = () => ch.nextIndex != null && loadChapter(ch.bookId, ch.nextIndex, true, { preserveScroll: false });
    $('pdfZoomOut').onclick = () => { S.pdfZoom = Math.max(50, S.pdfZoom - 15); renderPrimaryCanvas(true); };
    $('pdfZoomIn').onclick = () => { S.pdfZoom = Math.min(180, S.pdfZoom + 15); renderPrimaryCanvas(true); };
    $('pdfInvertBtn').onclick = () => { S.pdfInvert = !S.pdfInvert; renderPrimaryCanvas(true); };
    host.scrollTop = savedScroll;
    if (preserveScroll) requestAnimationFrame(() => { host.scrollTop = savedScroll; });
    return;
  }

  let html = '<article class="measure">';
  html += '<div class="ch-header"><div class="ch-book">' + esc(ch.bookTitle) + '</div><h1>' + esc(ch.chapterTitle) + '</h1></div>';
  (ch.blocks || []).forEach(b => {
    const cls = 'blk' + (b.isHeading ? ' heading' : '') + (b.isQuote ? ' quote' : '');
    html += '<p class="' + cls + '" data-bidx="' + b.index + '">' + renderAnnotatedText(b.text, b.index, ch.notes) + '</p>';
  });
  html += '<div class="nav-footer">';
  html += ch.prevIndex != null
    ? '<button class="btn" id="chPrevBtn">← Previous Chapter</button>'
    : '<span></span>';
  html += '<span style="font-size:12px;color:var(--ink-3);">' + (ch.positionIndex + 1) + ' of ' + ch.totalPositions + '</span>';
  html += ch.nextIndex != null
    ? '<button class="btn primary" id="chNextBtn">Next Chapter →</button>'
    : '<span></span>';
  html += '</div></article>';

  host.innerHTML = html;
  host.scrollTop = savedScroll;
  if (preserveScroll) requestAnimationFrame(() => { host.scrollTop = savedScroll; });

  const pBtn = $('chPrevBtn'), nBtn = $('chNextBtn');
  if (pBtn) pBtn.onclick = () => loadChapter(ch.bookId, ch.prevIndex, true, { preserveScroll: false });
  if (nBtn) nBtn.onclick = () => loadChapter(ch.bookId, ch.nextIndex, true, { preserveScroll: false });

  host.querySelectorAll('.ul-span').forEach(el => {
    el.addEventListener('click', ev => {
      ev.stopPropagation();
      const nid = Number(el.getAttribute('data-note-id'));
      const found = S.allNotes.find(x => x.id === nid) || (ch.notes || []).find(x => x.id === nid);
      if (found) startEditNote(found);
    });
  });
}

/* Selection -> Exact Word Anchor (paragraphIndex:startChar:endChar) */
function getSelectionAnchorInPrimary() {
  const sel = window.getSelection();
  if (!sel || sel.isCollapsed || sel.rangeCount === 0) return null;
  const range = sel.getRangeAt(0);
  const rawText = sel.toString().trim();
  if (!rawText) return null;

  let node = range.startContainer;
  while (node && node !== document && !(node.nodeType === 1 && node.hasAttribute('data-bidx'))) {
    node = node.parentNode;
  }
  if (!node || !node.hasAttribute || !$('primaryScroll').contains(node)) return null;
  const bidx = Number(node.getAttribute('data-bidx'));

  // Walk text nodes inside this block to compute exact character offsets
  const walker = document.createTreeWalker(node, NodeFilter.SHOW_TEXT, null);
  let startChar = -1, endChar = -1, offset = 0;
  let cur;
  while ((cur = walker.nextNode())) {
    const len = cur.nodeValue.length;
    if (cur === range.startContainer) startChar = offset + range.startOffset;
    if (cur === range.endContainer) {
      endChar = offset + range.endOffset;
      break;
    }
    offset += len;
  }
  if (startChar < 0) startChar = 0;
  if (endChar <= startChar) endChar = startChar + rawText.length;
  const rect = range.getBoundingClientRect();
  return {
    bidx,
    startChar,
    endChar,
    anchorsEncoded: bidx + ':' + startChar + ':' + endChar,
    quote: rawText.slice(0, 260),
    rect,
  };
}

document.addEventListener('mouseup', () => {
  setTimeout(() => {
    const info = getSelectionAnchorInPrimary();
    const pop = $('selPopover');
    if (!info || !S.chapter || S.chapter.format === 'PDF') {
      pop.classList.remove('show');
      S.pendingSel = null;
      return;
    }
    S.pendingSel = info;
    const x = Math.max(12, Math.min(window.innerWidth - 280, info.rect.left + info.rect.width / 2 - 120));
    const y = Math.max(60, info.rect.top - 44);
    pop.style.left = x + 'px';
    pop.style.top = y + 'px';
    pop.classList.add('show');
  }, 15);
});

$('popNote').onclick = () => {
  if (!S.pendingSel) return;
  S.editingNoteId = null;
  S.draftAnchor = S.pendingSel.anchorsEncoded;
  S.draftQuote = S.pendingSel.quote;
  $('editorQuote').textContent = '“' + S.draftQuote + '”';
  $('editorQuote').style.display = 'block';
  $('editorHint').textContent = 'Underline + note ready';
  $('btnCancelEdit').style.display = 'inline-flex';
  $('noteInput').value = '';
  $('noteInput').focus();
  $('selPopover').classList.remove('show');
  window.getSelection().removeAllRanges();
};

$('popUnderline').onclick = async () => {
  if (!S.pendingSel || !S.chapter) return;
  const sel = S.pendingSel;
  $('selPopover').classList.remove('show');
  window.getSelection().removeAllRanges();
  await saveNoteToPhone({
    bookId: S.chapter.bookId,
    bookTitle: S.chapter.bookTitle,
    format: S.chapter.format,
    positionIndex: S.chapter.positionIndex,
    chapterTitle: S.chapter.chapterTitle,
    anchorsEncoded: sel.anchorsEncoded,
    quotedText: sel.quote,
    noteText: '',
  });
  showToast('Underlined on phone');
};

$('popCopy').onclick = () => {
  if (!S.pendingSel || !S.chapter) return;
  const ref = S.chapter.bookTitle + ' — ' + S.chapter.chapterTitle;
  navigator.clipboard?.writeText('“' + S.pendingSel.quote + '”\n— ' + ref);
  $('selPopover').classList.remove('show');
  showToast('Quote copied');
};

/* Notes & Bookmarks */
function startEditNote(note) {
  S.editingNoteId = note.id;
  S.draftAnchor = note.anchorsEncoded || '';
  S.draftQuote = note.quotedText || '';
  if (S.draftQuote) {
    $('editorQuote').textContent = '“' + S.draftQuote + '”';
    $('editorQuote').style.display = 'block';
  } else {
    $('editorQuote').style.display = 'none';
  }
  $('noteInput').value = note.noteText || '';
  $('editorHint').textContent = 'Editing note #' + note.id;
  $('btnCancelEdit').style.display = 'inline-flex';
  $('btnSaveNote').textContent = 'Update Note';
  $('noteInput').focus();
}

function resetEditor() {
  S.editingNoteId = null;
  S.draftAnchor = '';
  S.draftQuote = '';
  $('editorQuote').style.display = 'none';
  $('noteInput').value = '';
  $('editorHint').textContent = 'Ready';
  $('btnCancelEdit').style.display = 'none';
  $('btnSaveNote').textContent = 'Save Note';
}

async function saveNoteToPhone(payload) {
  await apiPost('/api/notes', payload);
  await refreshLibrary(false);
  if (S.chapter) await loadChapter(S.chapter.bookId, S.chapter.positionIndex, false);
}

$('btnSaveNote').onclick = async () => {
  if (!S.chapter) { showToast('Open a book first'); return; }
  const text = $('noteInput').value.trim();
  if (!text && !S.draftAnchor) { showToast('Type a note or select text first'); return; }
  const editing = S.editingNoteId ? S.allNotes.find(n => n.id === S.editingNoteId) : null;
  await saveNoteToPhone({
    id: S.editingNoteId,
    bookId: editing ? editing.bookId : S.chapter.bookId,
    bookTitle: editing ? editing.bookTitle : S.chapter.bookTitle,
    format: editing ? editing.format : S.chapter.format,
    positionIndex: editing ? editing.positionIndex : S.chapter.positionIndex,
    chapterTitle: editing ? editing.chapterTitle : S.chapter.chapterTitle,
    anchorsEncoded: S.draftAnchor,
    quotedText: S.draftQuote,
    noteText: text,
  });
  resetEditor();
  showToast('Saved & synced to Light Phone');
};

$('btnCancelEdit').onclick = resetEditor;
$('btnAddChapterNote').onclick = () => {
  resetEditor();
  $('editorHint').textContent = 'New note on ' + (S.chapter ? S.chapter.chapterTitle : '');
  $('noteInput').focus();
};

$('noteInput').addEventListener('keydown', e => {
  if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 's') {
    e.preventDefault();
    $('btnSaveNote').click();
  }
});

$('btnBookmark').onclick = async () => {
  if (!S.chapter) return;
  const snippet = (S.chapter.blocks && S.chapter.blocks[0]) ? S.chapter.blocks[0].text.slice(0, 100) : S.chapter.chapterTitle;
  const res = await apiPost('/api/bookmark/toggle', {
    bookId: S.chapter.bookId,
    bookTitle: S.chapter.bookTitle,
    format: S.chapter.format,
    positionIndex: S.chapter.positionIndex,
    positionLabel: S.chapter.chapterTitle,
    snippet,
  });
  showToast(res.bookmarked ? 'Bookmarked on Light Phone' : 'Bookmark removed');
  await refreshLibrary(false);
  await loadChapter(S.chapter.bookId, S.chapter.positionIndex, false);
};

function renderNotebook() {
  const list = $('nbList');
  const prevNbScroll = list.scrollTop;
  if (S.nbFilter === 'bookmarks') {
    $('nbCount').textContent = S.allBookmarks.length + ' bookmarks';
    if (!S.allBookmarks.length) {
      list.innerHTML = '<div class="empty">No bookmarks yet. Click ☆ Bookmark while reading any chapter or PDF page.</div>';
      return;
    }
    list.innerHTML = S.allBookmarks.map(b =>
      '<div class="note-card">' +
        '<div class="note-ref" data-jump-book="' + esc(b.bookId) + '" data-jump-pos="' + b.positionIndex + '">★ ' + esc(b.bookTitle) + ' · ' + esc(b.positionLabel) + '</div>' +
        (b.snippet ? '<div class="note-quote">' + esc(b.snippet) + '</div>' : '') +
        '<div class="note-foot">' +
          '<span>' + fmtDate(b.createdAt) + '</span>' +
          '<button class="btn" data-del-bm="' + b.id + '" style="padding:3px 7px;font-size:11px;">Remove</button>' +
        '</div>' +
      '</div>'
    ).join('');
    list.scrollTop = prevNbScroll;
    list.querySelectorAll('[data-jump-book]').forEach(el => {
      el.onclick = () => openBook(el.getAttribute('data-jump-book'), Number(el.getAttribute('data-jump-pos')));
    });
    list.querySelectorAll('[data-del-bm]').forEach(el => {
      el.onclick = async () => {
        await fetch('/api/bookmark/delete?id=' + el.getAttribute('data-del-bm'), { method: 'POST' });
        await refreshLibrary(false);
        if (S.chapter) await loadChapter(S.chapter.bookId, S.chapter.positionIndex, false, { preserveScroll: true });
      };
    });
    return;
  }

  let notes = S.allNotes;
  if (S.nbFilter === 'chapter' && S.chapter) {
    notes = notes.filter(n => n.bookId === S.chapter.bookId && n.positionIndex === S.chapter.positionIndex);
  } else if (S.nbFilter === 'book' && S.chapter) {
    notes = notes.filter(n => n.bookId === S.chapter.bookId);
  }
  $('nbCount').textContent = notes.length + (notes.length === 1 ? ' note' : ' notes');

  if (!notes.length) {
    list.innerHTML = '<div class="empty">No notes here yet. Select any sentence in your book to underline &amp; add a study note.</div>';
    return;
  }
  list.innerHTML = notes.map(n =>
    '<div class="note-card">' +
      '<div class="note-ref" data-jump-book="' + esc(n.bookId) + '" data-jump-pos="' + n.positionIndex + '">' + esc(n.bookTitle) + ' · ' + esc(n.chapterTitle) + '</div>' +
      (n.quotedText ? '<div class="note-quote">“' + esc(n.quotedText) + '”</div>' : '') +
      (n.noteText ? '<div class="note-body">' + esc(n.noteText) + '</div>' : '<div class="note-body" style="color:var(--ink-3);font-style:italic;">Underlined passage</div>') +
      '<div class="note-foot">' +
        '<span>' + fmtDate(n.updatedAt) + '</span>' +
        '<div style="display:flex;gap:4px;">' +
          '<button class="btn" data-edit-note="' + n.id + '" style="padding:3px 7px;font-size:11px;">Edit</button>' +
          '<button class="btn" data-del-note="' + n.id + '" style="padding:3px 7px;font-size:11px;">Delete</button>' +
        '</div>' +
      '</div>' +
    '</div>'
  ).join('');
  list.scrollTop = prevNbScroll;

  list.querySelectorAll('[data-jump-book]').forEach(el => {
    el.onclick = () => openBook(el.getAttribute('data-jump-book'), Number(el.getAttribute('data-jump-pos')));
  });
  list.querySelectorAll('[data-edit-note]').forEach(el => {
    el.onclick = () => {
      const n = S.allNotes.find(x => x.id === Number(el.getAttribute('data-edit-note')));
      if (n) startEditNote(n);
    };
  });
  list.querySelectorAll('[data-del-note]').forEach(el => {
    el.onclick = async () => {
      if (!confirm('Delete this note from your Light Phone?')) return;
      await fetch('/api/notes/delete?id=' + el.getAttribute('data-del-note'), { method: 'POST' });
      await refreshLibrary(false);
      if (S.chapter) await loadChapter(S.chapter.bookId, S.chapter.positionIndex, false);
      showToast('Note deleted');
    };
  });
}

/* Left Sidebar Rendering */
function renderLeft() {
  const host = $('leftBody');
  if (S.leftTab === 'library') {
    const books = (S.library && S.library.books) || [];
    if (!books.length) {
      host.innerHTML = '<div class="empty">No books on your Light Phone yet. Open the Transfer tab to drag &amp; drop EPUB, PDF, or TXT files!</div>';
      return;
    }
    host.innerHTML = '<div class="section-label">On Your Light Phone (' + books.length + ')</div>' + books.map(b => {
      const active = S.chapter && S.chapter.bookId === b.id;
      const meta = (b.noteCount ? b.noteCount + ' notes · ' : '') + (b.progressPercent ? b.progressPercent + '% read' : 'Not started');
      return '<div class="book-item ' + (active ? 'active' : '') + '" data-open-book="' + esc(b.id) + '">' +
        '<div class="book-top">' +
          '<div class="book-title">' + esc(b.title) + '</div>' +
          '<span class="badge">' + esc(b.format) + '</span>' +
        '</div>' +
        (b.author ? '<div class="book-author">' + esc(b.author) + '</div>' : '') +
        '<div class="book-meta"><span>' + esc(meta) + '</span><span>' + (b.fileSizeBytes ? fmtSize(b.fileSizeBytes) : '') + '</span></div>' +
        (b.progressPercent > 0 ? '<div class="pbar"><div style="width:' + b.progressPercent + '%"></div></div>' : '') +
      '</div>';
    }).join('');
    host.querySelectorAll('[data-open-book]').forEach(el => {
      el.onclick = () => openBook(el.getAttribute('data-open-book'));
    });
    return;
  }

  if (S.leftTab === 'toc') {
    if (!S.bookDetail) {
      host.innerHTML = '<div class="empty">Open a book first to browse its chapters or pages.</div>';
      return;
    }
    host.innerHTML = '<div class="section-label">' + esc(S.bookDetail.title) + '</div>' +
      S.bookDetail.chapters.map(c => {
        const active = S.chapter && S.chapter.positionIndex === c.index;
        return '<div class="toc-item ' + (active ? 'active' : '') + '" data-pos="' + c.index + '"><span class="toc-num">' + (c.index + 1) + '</span><span>' + esc(c.title) + '</span></div>';
      }).join('');
    host.querySelectorAll('[data-pos]').forEach(el => {
      el.onclick = () => loadChapter(S.bookDetail.id, Number(el.getAttribute('data-pos')), true);
    });
    return;
  }

  if (S.leftTab === 'search') {
    const label = S.chapter ? 'Search inside “' + S.chapter.bookTitle + '”' : 'Open a book to search';
    host.innerHTML =
      '<div class="section-label">' + esc(label) + '</div>' +
      '<div class="search-box">' +
        '<input class="input" id="searchInput" type="text" placeholder="Type word or phrase…">' +
        '<button class="btn primary" id="searchGo">Go</button>' +
      '</div>' +
      '<div id="searchResults"><div class="empty">Full-text offline search across every chapter of the open EPUB/TXT book.</div></div>';
    const run = async () => {
      const q = $('searchInput').value.trim();
      if (!S.chapter || q.length < 2) return;
      $('searchResults').innerHTML = '<div class="empty">Searching…</div>';
      const data = await apiGet('/api/search?id=' + encodeURIComponent(S.chapter.bookId) + '&q=' + encodeURIComponent(q));
      if (!data.hits || !data.hits.length) {
        $('searchResults').innerHTML = '<div class="empty">No matches found.</div>';
        return;
      }
      $('searchResults').innerHTML = data.hits.map(h =>
        '<div class="hit" data-hit-pos="' + h.positionIndex + '">' +
          '<div class="hit-ch">' + esc(h.chapterTitle) + '</div>' +
          '<div class="hit-snip">' + esc(h.snippet) + '</div>' +
        '</div>'
      ).join('');
      $('searchResults').querySelectorAll('[data-hit-pos]').forEach(el => {
        el.onclick = () => loadChapter(S.chapter.bookId, Number(el.getAttribute('data-hit-pos')), true);
      });
    };
    $('searchGo').onclick = run;
    $('searchInput').addEventListener('keydown', e => { if (e.key === 'Enter') run(); });
    return;
  }

  if (S.leftTab === 'transfer') {
    const files = ((S.library && S.library.books) || []).filter(b => b.format !== 'GUIDE');
    const fileRowsHtml = files.length ? files.map(f =>
      '<div class="file-row">' +
        '<div style="min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">' + esc(f.fileName) + '</div>' +
        '<button class="btn" data-del-file="' + esc(f.fileName) + '" style="padding:3px 7px;font-size:11px;">Delete</button>' +
      '</div>'
    ).join('') : '<div style="font-size:12px;color:var(--ink-3);">No uploaded files yet.</div>';
    host.innerHTML =
      '<div class="section-label">Upload Books or Restore Backup</div>' +
      '<div class="drop" id="dropZone">' +
        '<p>Drag &amp; drop <b>.epub</b>, <b>.pdf</b>, <b>.txt</b>, <b>.md</b>, or backup <b>.zip/.json</b></p>' +
        '<button class="btn primary" type="button" id="pickFilesBtn">Choose Files</button>' +
        '<input type="file" id="fileInput" multiple accept=".epub,.pdf,.txt,.md,.markdown,.zip,.json" style="display:none">' +
      '</div>' +
      '<div class="status-line" id="uploadStatus"></div>' +
      '<div class="section-label">Download from Direct URL</div>' +
      '<div class="search-box">' +
        '<input class="input" id="urlInput" type="text" placeholder="https://example.com/book.epub">' +
        '<button class="btn" id="urlSendBtn">Send</button>' +
      '</div>' +
      '<div class="section-label">Backup &amp; Carry Over</div>' +
      '<div class="stack">' +
        '<a class="btn primary" href="/api/backup/full" style="justify-content:center;">Download Full Backup (.zip)</a>' +
        '<a class="btn" href="/api/backup/notes" style="justify-content:center;">Notes &amp; Progress Only (.zip)</a>' +
        '<button class="btn" type="button" id="restoreBtn" style="justify-content:center;">Restore Backup (.zip / .json)</button>' +
        '<input type="file" id="restoreInput" accept=".zip,.json" style="display:none">' +
      '</div>' +
      '<div class="section-label">Manage Files on Phone (' + files.length + ')</div>' +
      '<div>' + fileRowsHtml + '</div>';
    const drop = $('dropZone'), fi = $('fileInput'), st = $('uploadStatus');
    $('pickFilesBtn').onclick = () => fi.click();
    drop.onclick = e => { if (e.target !== $('pickFilesBtn')) fi.click(); };
    drop.ondragover = e => { e.preventDefault(); drop.classList.add('over'); };
    drop.ondragleave = () => drop.classList.remove('over');
    drop.ondrop = e => { e.preventDefault(); drop.classList.remove('over'); uploadFiles(e.dataTransfer.files, st); };
    fi.onchange = () => { uploadFiles(fi.files, st); fi.value = ''; };

    $('restoreBtn').onclick = () => $('restoreInput').click();
    $('restoreInput').onchange = async () => {
      const f = $('restoreInput').files[0];
      if (!f) return;
      st.textContent = 'Restoring ' + f.name + '…';
      const res = await fetch('/api/backup/restore?name=' + encodeURIComponent(f.name), { method: 'POST', body: f });
      const data = await res.json();
      st.textContent = data.ok ? ('Done! ' + (data.summary || 'Restored.')) : ('Error: ' + (data.error || 'Failed'));
      await refreshLibrary(false);
    };

    $('urlSendBtn').onclick = async () => {
      const link = $('urlInput').value.trim();
      if (!link) return;
      st.textContent = 'Downloading on Light Phone…';
      const res = await fetch('/api/url', { method: 'POST', body: link });
      const data = await res.json();
      st.textContent = data.ok ? ('Added: ' + data.name) : ('Error: ' + (data.error || 'Failed'));
      if (data.ok) { $('urlInput').value = ''; await refreshLibrary(false); }
    };

    host.querySelectorAll('[data-del-file]').forEach(el => {
      el.onclick = async () => {
        const name = el.getAttribute('data-del-file');
        if (!confirm('Delete "' + name + '" from your Light Phone?')) return;
        await fetch('/api/delete?name=' + encodeURIComponent(name), { method: 'POST' });
        await refreshLibrary(false);
        showToast('Deleted ' + name);
      };
    });
  }
}

async function uploadFiles(files, statusEl) {
  if (!files || !files.length) return;
  for (let i = 0; i < files.length; i++) {
    const f = files[i];
    statusEl.textContent = 'Uploading (' + (i + 1) + '/' + files.length + '): ' + f.name + '…';
    const res = await fetch('/api/upload?name=' + encodeURIComponent(f.name), { method: 'POST', body: f });
    const data = await res.json();
    if (!res.ok || !data.ok) {
      statusEl.textContent = 'Error: ' + (data.error || 'Failed');
      return;
    }
  }
  statusEl.textContent = 'Done! Uploaded ' + files.length + ' file(s).';
  showToast('Uploaded to Light Phone');
  await refreshLibrary(false);
}

/* Split View (Side-by-side reference reader) */
function populateSplitSelectors() {
  const sel = $('splitBookSelect');
  const books = (S.library && S.library.books) || [];
  sel.innerHTML = books.map(b => '<option value="' + esc(b.id) + '">' + esc(b.title) + '</option>').join('');
  if (S.splitBookId) sel.value = S.splitBookId;
}

async function loadSplitBook(bookId, pos) {
  if (!bookId) return;
  S.splitBookId = bookId;
  const detail = await apiGet('/api/book?id=' + encodeURIComponent(bookId));
  S.splitDetail = detail;
  $('splitChapSelect').innerHTML = detail.chapters.map(c => '<option value="' + c.index + '">' + esc(c.title) + '</option>').join('');
  const targetPos = pos != null ? pos : (detail.currentPosition || 0);
  $('splitChapSelect').value = String(targetPos);
  await loadSplitChapter(bookId, targetPos);
}

async function loadSplitChapter(bookId, pos) {
  const ch = await apiGet('/api/chapter?id=' + encodeURIComponent(bookId) + '&pos=' + pos);
  S.splitChapter = ch;
  $('sTitle').textContent = ch.bookTitle;
  $('sSub').textContent = ch.chapterTitle;
  const host = $('secondaryScroll');
  if (ch.format === 'PDF') {
    const imgUrl = '/api/pdf-page?id=' + encodeURIComponent(ch.bookId) + '&page=' + ch.positionIndex + '&w=1200';
    host.innerHTML = '<div class="pdf-wrap"><img class="pdf-img ' + (S.pdfInvert ? 'invert' : '') + '" src="' + imgUrl + '" style="width:100%;"></div>';
  } else {
    let html = '<article class="measure"><div class="ch-header"><div class="ch-book">' + esc(ch.bookTitle) + '</div><h1>' + esc(ch.chapterTitle) + '</h1></div>';
    (ch.blocks || []).forEach(b => {
      const cls = 'blk' + (b.isHeading ? ' heading' : '') + (b.isQuote ? ' quote' : '');
      html += '<p class="' + cls + '">' + esc(b.text) + '</p>';
    });
    html += '</article>';
    host.innerHTML = html;
  }
  host.scrollTop = 0;
}

/* Wire Topbar & Tab Events */
document.querySelectorAll('.tab').forEach(btn => {
  btn.onclick = () => {
    document.querySelectorAll('.tab').forEach(b => b.classList.remove('active'));
    btn.classList.add('active');
    S.leftTab = btn.getAttribute('data-tab');
    renderLeft();
  };
});

document.querySelectorAll('#nbChips .chip').forEach(btn => {
  btn.onclick = () => {
    document.querySelectorAll('#nbChips .chip').forEach(b => b.classList.remove('active'));
    btn.classList.add('active');
    S.nbFilter = btn.getAttribute('data-filter');
    renderNotebook();
  };
});

$('btnSplit').onclick = async () => {
  S.splitOpen = !S.splitOpen;
  $('btnSplit').classList.toggle('active', S.splitOpen);
  $('readerGrid').classList.toggle('split', S.splitOpen);
  $('secondaryCol').style.display = S.splitOpen ? 'flex' : 'none';
  if (S.splitOpen && !S.splitChapter && S.library && S.library.books.length) {
    const startId = S.chapter ? S.chapter.bookId : S.library.books[0].id;
    $('splitBookSelect').value = startId;
    await loadSplitBook(startId, S.chapter ? S.chapter.positionIndex : 0);
  }
};

$('splitBookSelect').onchange = () => loadSplitBook($('splitBookSelect').value);
$('splitChapSelect').onchange = () => loadSplitChapter($('splitBookSelect').value, Number($('splitChapSelect').value));

$('btnQuickTransfer').onclick = () => {
  S.leftTab = 'transfer';
  document.querySelectorAll('.tab').forEach(b => b.classList.toggle('active', b.getAttribute('data-tab') === 'transfer'));
  renderLeft();
};

$('btnFont').onclick = () => {
  const isSerif = document.body.classList.toggle('serif');
  $('btnFont').textContent = isSerif ? 'Font: Serif' : 'Font: Light';
};
$('btnSmaller').onclick = () => {
  S.fontSize = Math.max(14, S.fontSize - 2);
  document.documentElement.style.setProperty('--read-size', S.fontSize + 'px');
};
$('btnLarger').onclick = () => {
  S.fontSize = Math.min(28, S.fontSize + 2);
  document.documentElement.style.setProperty('--read-size', S.fontSize + 'px');
};
$('btnTheme').onclick = () => {
  const dark = document.body.classList.toggle('dark');
  $('btnTheme').textContent = dark ? 'Paper' : 'Dark';
};

document.addEventListener('keydown', e => {
  if (document.activeElement && (document.activeElement.tagName === 'TEXTAREA' || document.activeElement.tagName === 'INPUT')) return;
  if (!S.chapter) return;
  if (e.key === 'ArrowLeft' && S.chapter.prevIndex != null) loadChapter(S.chapter.bookId, S.chapter.prevIndex, true, { preserveScroll: false });
  if (e.key === 'ArrowRight' && S.chapter.nextIndex != null) loadChapter(S.chapter.bookId, S.chapter.nextIndex, true, { preserveScroll: false });
});

// Keep phone server alive while user is actively reading/scrolling/typing; stay silent when idle so 5-min auto-stop saves battery
let lastInteractionAt = Date.now();
['pointerdown', 'keydown', 'wheel', 'scroll'].forEach(evt => {
  document.addEventListener(evt, () => { lastInteractionAt = Date.now(); }, { passive: true, capture: true });
});
setInterval(() => {
  if (Date.now() - lastInteractionAt < 60000) {
    fetch('/api/ping', { method: 'POST' })
      .then(r => {
        if (!r.ok) $('syncBadge').textContent = 'Paused on Phone';
      })
      .catch(() => { $('syncBadge').textContent = 'Paused on Phone'; });
  }
}, 45000);

refreshLibrary(true);
</script>
</body>
</html>
        """.trimIndent()
    }
}
