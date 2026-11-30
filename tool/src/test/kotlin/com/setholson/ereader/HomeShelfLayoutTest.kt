package com.setholson.ereader

import com.setholson.ereader.model.BookFormat
import com.setholson.ereader.model.LibraryBook
import com.setholson.ereader.ui.partitionHomeBooks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
