package com.setholson.ereader

import com.setholson.ereader.model.BookFormat
import com.setholson.ereader.model.LibraryBook
import com.setholson.ereader.ui.formatDetailedPosition
import com.setholson.ereader.ui.formatLastReadRelative
import com.setholson.ereader.ui.partitionHomeBooks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeShelfLayoutTest {

    private fun book(n: Int): LibraryBook = LibraryBook(
        id = "book-$n.epub",
        fileName = "book-$n.epub",
        title = "Book $n",
        author = "Author $n",
        format = BookFormat.EPUB,
        fileSizeBytes = 1024L,
        lastModifiedMs = 1000L + n,
        currentPosition = 0,
        totalPositions = 10,
        progressPercent = 0,
        lastReadAt = null,
    )

    @Test
    fun `no continue book fits up to 6 books directly without More Books`() {
        val books = (1..6).map(::book)
        val result = partitionHomeBooks(books, continueBookId = null)
        assertEquals(6, result.visibleBooks.size)
        assertEquals(0, result.overflowCount)
        assertFalse(result.showMoreBooksRow)
    }

    @Test
    fun `no continue book clumps 7th book into More Books keeping 7 total rows`() {
        val books = (1..7).map(::book)
        val result = partitionHomeBooks(books, continueBookId = null)
        assertEquals(5, result.visibleBooks.size)
        assertEquals(2, result.overflowCount)
        assertTrue(result.showMoreBooksRow)
    }

    @Test
    fun `continue book is excluded from shelf and up to 5 other books fit directly`() {
        val books = (1..6).map(::book)
        val result = partitionHomeBooks(books, continueBookId = "book-1.epub")
        assertEquals(5, result.visibleBooks.size)
        assertFalse(result.visibleBooks.any { it.id == "book-1.epub" })
        assertEquals(0, result.overflowCount)
        assertFalse(result.showMoreBooksRow)
    }

    @Test
    fun `continue book with 6 or more other books shows 4 shelf books plus More Books`() {
        val books = (1..10).map(::book)
        val result = partitionHomeBooks(books, continueBookId = "book-1.epub")
        // Total rows = 1 (Continue) + 1 (Bookmarks & Notes) + 4 (visibleBooks) + 1 (More Books) = 7
        assertEquals(4, result.visibleBooks.size)
        assertEquals(5, result.overflowCount)
        assertTrue(result.showMoreBooksRow)
        assertFalse(result.visibleBooks.any { it.id == "book-1.epub" })
    }

    @Test
    fun `single book being read yields zero duplicate shelf books`() {
        val books = listOf(book(1))
        val result = partitionHomeBooks(books, continueBookId = "book-1.epub")
        assertTrue(result.visibleBooks.isEmpty())
        assertFalse(result.showMoreBooksRow)
    }

    @Test
    fun `detailed position and relative timestamps format cleanly`() {
        val epub = book(1).copy(currentPosition = 3, totalPositions = 18, progressPercent = 22)
        assertEquals("Ch. 4 of 18 · 22%", formatDetailedPosition(epub))

        val pdf = book(2).copy(format = BookFormat.PDF, currentPosition = 0, totalPositions = 240, progressPercent = 0)
        assertEquals("Page 1 of 240", formatDetailedPosition(pdf))

        val now = 1_000_000_000L
        assertEquals("Just now", formatLastReadRelative(now - 30_000L, now))
        assertEquals("15m ago", formatLastReadRelative(now - 15 * 60_000L, now))
        assertEquals("3h ago", formatLastReadRelative(now - 3 * 3_600_000L, now))
        assertEquals("Yesterday", formatLastReadRelative(now - 26 * 3_600_000L, now))
        assertNull(formatLastReadRelative(null, now))
    }
}
