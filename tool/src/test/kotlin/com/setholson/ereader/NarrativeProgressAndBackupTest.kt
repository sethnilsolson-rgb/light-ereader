package com.setholson.ereader

import com.setholson.ereader.data.CachedPdfTextBlock
import com.setholson.ereader.data.CachedPdfTextBook
import com.setholson.ereader.data.CachedPdfTextPage
import com.setholson.ereader.data.EReaderNotesBackup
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
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
