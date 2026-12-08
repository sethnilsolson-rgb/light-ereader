package com.setholson.ereader

import com.setholson.ereader.data.EReaderNotesBackup
import com.setholson.ereader.db.BookBookmarkEntity
import com.setholson.ereader.db.BookNoteEntity
import com.setholson.ereader.ui.EReaderWheelAction
import com.setholson.ereader.ui.EReaderWheelClickDecision
import com.setholson.ereader.ui.EReaderWheelClickTracker
import com.setholson.ereader.ui.LIGHT_KEYCODE_ROTARY_BUTTON_PRESS
import com.setholson.ereader.ui.LIGHT_KEYCODE_ROTARY_TURN_DOWN
import com.setholson.ereader.ui.LIGHT_KEYCODE_ROTARY_TURN_UP
import com.setholson.ereader.ui.resolveEReaderWheelAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WheelAndUsbBackupTest {

    @Test
    fun wheelInPagedModeUsesClickOnlyForNextPage() {
        assertEquals(
            EReaderWheelAction.NEXT_PAGE,
            resolveEReaderWheelAction(
                keyCode = LIGHT_KEYCODE_ROTARY_BUTTON_PRESS,
                wheelEnabled = true,
                isPagedLikeMode = true,
                overlayBlocked = false,
            ),
        )
        // Turning the wheel in paged mode passes through to LightOS brightness control
        assertEquals(
            EReaderWheelAction.NONE,
            resolveEReaderWheelAction(
                keyCode = LIGHT_KEYCODE_ROTARY_TURN_UP,
                wheelEnabled = true,
                isPagedLikeMode = true,
                overlayBlocked = false,
            ),
        )
        assertEquals(
            EReaderWheelAction.NONE,
            resolveEReaderWheelAction(
                keyCode = LIGHT_KEYCODE_ROTARY_TURN_DOWN,
                wheelEnabled = true,
                isPagedLikeMode = true,
                overlayBlocked = false,
            ),
        )
    }

    @Test
    fun wheelInScrollModeUsesTurnOnlyForScrolling() {
        assertEquals(
            EReaderWheelAction.SCROLL_UP,
            resolveEReaderWheelAction(
                keyCode = LIGHT_KEYCODE_ROTARY_TURN_UP,
                wheelEnabled = true,
                isPagedLikeMode = false,
                overlayBlocked = false,
            ),
        )
        assertEquals(
            EReaderWheelAction.SCROLL_DOWN,
            resolveEReaderWheelAction(
                keyCode = LIGHT_KEYCODE_ROTARY_TURN_DOWN,
                wheelEnabled = true,
                isPagedLikeMode = false,
                overlayBlocked = false,
            ),
        )
        // Pressing wheel in scroll mode passes through to LightOS default (flashlight)
        assertEquals(
            EReaderWheelAction.NONE,
            resolveEReaderWheelAction(
                keyCode = LIGHT_KEYCODE_ROTARY_BUTTON_PRESS,
                wheelEnabled = true,
                isPagedLikeMode = false,
                overlayBlocked = false,
            ),
        )
    }

    @Test
    fun wheelRespectsDisabledSettingAndOverlays() {
        assertEquals(
            EReaderWheelAction.NONE,
            resolveEReaderWheelAction(
                keyCode = LIGHT_KEYCODE_ROTARY_BUTTON_PRESS,
                wheelEnabled = false,
                isPagedLikeMode = true,
                overlayBlocked = false,
            ),
        )
        assertEquals(
            EReaderWheelAction.NONE,
            resolveEReaderWheelAction(
                keyCode = LIGHT_KEYCODE_ROTARY_TURN_DOWN,
                wheelEnabled = true,
                isPagedLikeMode = false,
                overlayBlocked = true,
            ),
        )
    }

    @Test
    fun wheelClickTrackerSingleAdvancesAndDoubleClickGoesBack() {
        val tracker = EReaderWheelClickTracker(doubleClickWindowMs = 320L)

        assertEquals(EReaderWheelClickDecision.SCHEDULE_NEXT_PAGE, tracker.onPress(1_000L))
        assertTrue(tracker.onSingleClickCommitted(1_000L))

        assertEquals(EReaderWheelClickDecision.SCHEDULE_NEXT_PAGE, tracker.onPress(2_000L))
        assertEquals(EReaderWheelClickDecision.TRIGGER_PREV_PAGE, tracker.onPress(2_200L))
        assertEquals(false, tracker.onSingleClickCommitted(2_000L))

        assertEquals(EReaderWheelClickDecision.SCHEDULE_NEXT_PAGE, tracker.onPress(2_400L))
        assertEquals(EReaderWheelClickDecision.TRIGGER_PREV_PAGE, tracker.onPress(2_650L))
    }

    @Test
    fun backupJsonAndZipRoundTripPreservesBookmarksAndNotes() {
        val bookmarks = listOf(
            BookBookmarkEntity(
                id = 1L,
                bookId = "moby-dick.epub",
                bookTitle = "Moby-Dick",
                format = "EPUB",
                positionIndex = 2,
                positionLabel = "Chapter 1 • 42% in",
                snippet = "Call me Ishmael.",
                scrollPermille = 420,
                createdAt = 1_700_000_000_000L,
            ),
        )
        val notes = listOf(
            BookNoteEntity(
                id = 2L,
                bookId = "moby-dick.epub",
                bookTitle = "Moby-Dick",
                format = "EPUB",
                positionIndex = 2,
                chapterTitle = "Loomings",
                anchorsEncoded = "0:0:4",
                quotedText = "Call me Ishmael.",
                noteText = "Iconic opening line.",
                scrollPermille = 120,
                createdAt = 1_700_000_000_100L,
                updatedAt = 1_700_000_000_200L,
            ),
        )

        val encoded = EReaderNotesBackup.encodeBackupJson(bookmarks, notes, 1_700_000_000_500L)
        val decoded = EReaderNotesBackup.decodeBackupJson(encoded)
        assertNotNull(decoded)
        assertEquals(1, decoded.bookmarks.size)
        assertEquals(1, decoded.notes.size)
        assertEquals("Moby-Dick", decoded.bookmarks.first().bookTitle)
        assertEquals("Iconic opening line.", decoded.notes.first().noteText)

        val md = EReaderNotesBackup.formatNotesMarkdown(bookmarks, notes, 1_700_000_000_500L)
        assertTrue(md.contains("# E-Reader Notes & Bookmarks"))
        assertTrue(md.contains("Call me Ishmael."))
        assertTrue(md.contains("Iconic opening line."))

        val zipBytes = EReaderNotesBackup.exportNotesZipBytes(bookmarks, notes, 1_700_000_000_500L)
        val fromZip = EReaderNotesBackup.extractBackupFromZipBytes(zipBytes)
        assertNotNull(fromZip)
        assertEquals(1, fromZip.bookmarks.size)
        assertEquals(1, fromZip.notes.size)
        assertEquals(420, fromZip.bookmarks.first().scrollPermille)
    }
}
