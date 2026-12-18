package com.setholson.ereader

import com.setholson.ereader.data.CachedPdfTextBlock
import com.setholson.ereader.data.CachedPdfTextBook
import com.setholson.ereader.data.CachedPdfTextPage
import com.setholson.ereader.data.EREADER_EXPORT_FULL_JOB_KEY
import com.setholson.ereader.data.EREADER_EXPORT_NOTES_JOB_KEY
import com.setholson.ereader.data.EReaderBackupImportResult
import com.setholson.ereader.data.EReaderBackupMirrorStatus
import com.setholson.ereader.data.EReaderNotesBackup
import com.setholson.ereader.data.ReaderEntryPoint
import com.thelightphone.toolmanager.ClientLeafNode
import com.thelightphone.toolmanager.FileBrowserSpec
import com.thelightphone.toolmanager.JobSpec
import com.setholson.ereader.db.BookBookmarkEntity
import com.setholson.ereader.db.BookNoteEntity
import com.setholson.ereader.db.BookProgressEntity
import com.setholson.ereader.model.BookChapter
import com.setholson.ereader.model.BookFormat
import com.setholson.ereader.model.NarrativeProgressAnalyzer
import com.setholson.ereader.model.ParsedBook
import com.setholson.ereader.model.ReaderProgressMode
import com.setholson.ereader.model.TextBlock
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NarrativeProgressAndBackupTest {

    private fun words(n: Int): String = (1..n).joinToString(" ") { "word$it" }

    @Test
    fun analyzeTextBook_excludesBackMatterChaptersFromNarrativeProgress() {
        val book = ParsedBook(
            title = "Deep History",
            author = "Author",
            chapters = listOf(
                BookChapter(0, "Chapter 1", listOf(TextBlock(words(550)))),
                BookChapter(1, "Chapter 2", listOf(TextBlock(words(550)))),
                BookChapter(2, "Chapter 3", listOf(TextBlock(words(550)))),
                BookChapter(3, "Chapter 4", listOf(TextBlock(words(550)))),
                BookChapter(4, "Endnotes", listOf(TextBlock(words(900)))),
                BookChapter(5, "Bibliography", listOf(TextBlock(words(800)))),
                BookChapter(6, "Index", listOf(TextBlock(words(700)))),
            ),
        )

        val bounds = NarrativeProgressAnalyzer.analyzeTextBook(book)
        assertEquals(4, bounds.narrativeCount)
        assertEquals(3, bounds.excludedBackMatterCount)
        assertEquals(2200, bounds.narrativeTotalWords)

        // Halfway through Chapter 2 (idx=1, 50% in) => 550 + 275 = 825 / 2200 => 38%
        val statsExcluded = NarrativeProgressAnalyzer.computeProgress(
            bounds = bounds,
            currentUnitIndex = 1,
            unitScrollPermille = 500,
            excludeBackMatter = true,
        )
        assertEquals(38, statsExcluded.percent)
        assertEquals(5, statsExcluded.pagesLeft) // 1375 / 275 = 5 pages
        assertEquals(6, statsExcluded.minutesLeft) // ceil(1375 / 235) = 6 mins
        assertFalse(statsExcluded.inBackMatter)

        // When including back matter, same spot is much smaller % (825 / 4600 = 18%)
        val statsIncluded = NarrativeProgressAnalyzer.computeProgress(
            bounds = bounds,
            currentUnitIndex = 1,
            unitScrollPermille = 500,
            excludeBackMatter = false,
        )
        assertTrue(statsIncluded.percent < statsExcluded.percent)

        // Inside Endnotes with exclusion enabled -> 100% + inBackMatter
        val statsInNotes = NarrativeProgressAnalyzer.computeProgress(
            bounds = bounds,
            currentUnitIndex = 4,
            unitScrollPermille = 100,
            excludeBackMatter = true,
        )
        assertTrue(statsInNotes.inBackMatter)
        assertEquals(100, statsInNotes.percent)
        assertEquals(
            "Back matter",
            NarrativeProgressAnalyzer.formatCompactLabel(ReaderProgressMode.TIME_LEFT, statsInNotes, 10),
        )
    }

    @Test
    fun analyzePdfBook_detectsBackMatterPagesFromExtractedHeadings() {
        val pages = (0 until 20).map { p ->
            when (p) {
                15 -> CachedPdfTextPage(p, listOf(CachedPdfTextBlock("Notes", isHeading = true), CachedPdfTextBlock(words(200))))
                18 -> CachedPdfTextPage(p, listOf(CachedPdfTextBlock("Index", isHeading = true), CachedPdfTextBlock(words(200))))
                else -> CachedPdfTextPage(p, listOf(CachedPdfTextBlock(words(250))))
            }
        }
        val cached = CachedPdfTextBook(pageCount = 20, pages = pages, extractorVersion = 4)
        val bounds = NarrativeProgressAnalyzer.analyzePdfBook(20, cached)
        assertEquals(15, bounds.narrativeCount)
        assertEquals(5, bounds.excludedBackMatterCount)

        val stats = NarrativeProgressAnalyzer.computeProgress(
            bounds = bounds,
            currentUnitIndex = 14,
            unitScrollPermille = 1000,
            excludeBackMatter = true,
            isPdfFixedPages = true,
        )
        assertEquals(100, stats.percent)
        assertEquals(0, stats.pagesLeft)
    }

    @Test
    fun fullBackupZip_packagesBooksNotesProgressAndPerBookDictionaries() {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "ereader_backup_test_${System.nanoTime()}")
        tempDir.mkdirs()
        try {
            File(tempDir, "sample.txt").writeText("Hello Light Phone!", Charsets.UTF_8)
            File(tempDir, "nested").mkdirs()
            File(tempDir, "nested/guide.epub").writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))

            val zipBytes = EReaderNotesBackup.exportFullBackupZipBytes(
                booksDir = tempDir,
                bookmarks = listOf(
                    BookBookmarkEntity(
                        bookId = "sample.txt",
                        bookTitle = "Sample",
                        format = BookFormat.TXT.name,
                        positionIndex = 0,
                        positionLabel = "Chapter 1",
                        snippet = "Hello",
                    )
                ),
                notes = listOf(
                    BookNoteEntity(
                        bookId = "sample.txt",
                        bookTitle = "Sample",
                        format = BookFormat.TXT.name,
                        positionIndex = 0,
                        chapterTitle = "Chapter 1",
                        anchorsEncoded = "0:0:5",
                        quotedText = "Hello",
                        noteText = "Great intro",
                    )
                ),
                progress = listOf(
                    BookProgressEntity(
                        bookId = "sample.txt",
                        title = "Sample",
                        author = "Tester",
                        format = BookFormat.TXT.name,
                        currentPosition = 0,
                        totalPositions = 1,
                        scrollIndex = 450,
                        progressPercent = 45,
                    )
                ),
                settings = mapOf(
                    "book_primary_dict_sample.txt" to "webster_1828",
                    "exclude_back_matter" to "true",
                ),
            )

            val entries = mutableSetOf<String>()
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                var e = zis.nextEntry
                while (e != null) {
                    entries.add(e.name)
                    e = zis.nextEntry
                }
            }
            assertTrue(EReaderNotesBackup.BACKUP_JSON_NAME in entries)
            assertTrue(EReaderNotesBackup.BACKUP_MD_NAME in entries)
            assertTrue("books/sample.txt" in entries)
            assertTrue("books/nested/guide.epub" in entries)

            val decoded = EReaderNotesBackup.extractBackupFromZipBytes(zipBytes)
            assertNotNull(decoded)
            assertEquals(2, decoded.formatVersion)
            assertEquals(1, decoded.notes.size)
            assertEquals(1, decoded.bookmarks.size)
            assertEquals(1, decoded.progress.size)
            assertEquals("webster_1828", decoded.settings["book_primary_dict_sample.txt"])
            assertTrue("README.txt" in entries)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun dashboardManifestAndCloudBackupExternalMirrorDetectionWork() {
        val manifest = ReaderEntryPoint.getToolManagerManifest()
        assertEquals("E-Reader", manifest.title)
        val leaves = manifest.roots.filterIsInstance<ClientLeafNode>()
        assertEquals(5, leaves.size)

        val booksLeaf = leaves.first { (it.spec as? FileBrowserSpec)?.path == ReaderEntryPoint.BOOKS_RELATIVE_DIR }
        assertTrue(booksLeaf.canBeBackedUp)
        val notesLeaf = leaves.first { (it.spec as? FileBrowserSpec)?.path == ReaderEntryPoint.NOTES_BACKUP_RELATIVE_DIR }
        assertTrue(notesLeaf.canBeBackedUp)
        val importLeaf = leaves.first { (it.spec as? FileBrowserSpec)?.path == ReaderEntryPoint.IMPORT_RELATIVE_DIR }
        assertFalse(importLeaf.canBeBackedUp)
        assertTrue(leaves.any { (it.spec as? JobSpec)?.path == EREADER_EXPORT_FULL_JOB_KEY })
        assertTrue(leaves.any { (it.spec as? JobSpec)?.path == EREADER_EXPORT_NOTES_JOB_KEY })

        val tempDir = File(System.getProperty("java.io.tmpdir"), "ereader-dash-test-${System.nanoTime()}")
        tempDir.mkdirs()
        try {
            assertFalse(EReaderNotesBackup.hasExternalMirrorUpdate(tempDir))
            val mirrorFile = File(EReaderNotesBackup.notesBackupDir(tempDir), EReaderNotesBackup.BACKUP_JSON_NAME)
            val payload = EReaderNotesBackup.encodeBackupJson(emptyList(), emptyList()).toByteArray(Charsets.UTF_8)
            mirrorFile.writeBytes(payload)
            assertTrue(EReaderNotesBackup.hasExternalMirrorUpdate(tempDir))

            EReaderNotesBackup.mirrorMetaFile(tempDir)
                .writeText(EReaderNotesBackup.sha256Hex(payload), Charsets.UTF_8)
            assertFalse(EReaderNotesBackup.hasExternalMirrorUpdate(tempDir))

            val updatedPayload = EReaderNotesBackup.encodeBackupJson(
                bookmarks = listOf(
                    BookBookmarkEntity(
                        bookId = "book.epub",
                        bookTitle = "Book",
                        format = BookFormat.EPUB.name,
                        positionIndex = 1,
                        positionLabel = "Ch. 1",
                        snippet = "Sample snippet",
                    )
                ),
                notes = emptyList(),
            ).toByteArray(Charsets.UTF_8)
            mirrorFile.writeBytes(updatedPayload)
            assertTrue(EReaderNotesBackup.hasExternalMirrorUpdate(tempDir))

            val exportDir = File(EReaderNotesBackup.sharedRoot(tempDir), EREADER_EXPORT_FULL_JOB_KEY).apply { mkdirs() }
            val oldZip = File(exportDir, "EReader-FullBackup-2026-01-01.zip").apply { writeText("old") }
            EReaderNotesBackup.cleanOldExportZips(tempDir, EREADER_EXPORT_FULL_JOB_KEY)
            assertFalse(oldZip.exists())
        } finally {
            tempDir.deleteRecursively()
        }

        assertEquals(
            "3 books · 2 notes · 1 bookmark",
            EReaderBackupMirrorStatus(bookCount = 3, noteCount = 2, bookmarkCount = 1).countsSummary(),
        )
        val combined = EReaderBackupImportResult(booksRestored = 1, filesProcessed = 1) +
            EReaderBackupImportResult(notesAdded = 2, filesProcessed = 1)
        assertTrue(combined.hasChanges)
        assertEquals("Restored 1 book, 2 notes", combined.summaryText())
    }
}
