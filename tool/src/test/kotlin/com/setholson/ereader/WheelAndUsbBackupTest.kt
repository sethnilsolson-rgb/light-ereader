package com.setholson.ereader

import com.setholson.ereader.data.EReaderNotesBackup
import com.setholson.ereader.db.BookBookmarkEntity
import com.setholson.ereader.db.BookNoteEntity
import com.setholson.ereader.ui.EReaderWheelAction
import com.setholson.ereader.ui.EReaderWheelClickDecision
import com.setholson.ereader.ui.EReaderWheelClickTracker
import com.setholson.ereader.ui.EReaderWheelPageCallbacks
import com.setholson.ereader.ui.LIGHT_KEYCODE_ROTARY_BUTTON_PRESS
import com.setholson.ereader.ui.LIGHT_KEYCODE_ROTARY_TURN_DOWN
import com.setholson.ereader.ui.LIGHT_KEYCODE_ROTARY_TURN_UP
import com.setholson.ereader.ui.SmoothWheelScrollEngine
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
    fun wheelInScrollModeScrollsOnTurnAndAdvancesPageOrChapterOnClick() {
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
        // Pressing wheel in scroll mode advances to next chapter/PDF page (double-click goes back)
        assertEquals(
            EReaderWheelAction.NEXT_PAGE,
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
    fun smoothWheelScrollEngineEasesGraduallyAndReversesImmediately() {
        val engine = SmoothWheelScrollEngine()
        val needsGlide = engine.onPulse(
            direction = 1,
            nowMs = 1_000L,
            actualScrollPx = 0f,
            maxScrollPx = 3_000f,
            baseStepPx = 100f,
            isGliding = false,
        )
        assertTrue(needsGlide)
        assertEquals(100f, engine.targetPx, 0.01f)

        val firstStep = engine.stepFrame(dtSec = 1f / 60f, maxScrollPx = 3_000f)
        assertTrue(firstStep in 15f..35f, "Expected smooth first-frame step, got $firstStep")

        var total = firstStep
        repeat(40) {
            if (!engine.isSettled) {
                total += engine.stepFrame(dtSec = 1f / 60f, maxScrollPx = 3_000f)
            }
        }
        assertTrue(engine.isSettled)
        assertEquals(100f, total, 1.0f)

        engine.onPulse(1, 2_000L, 100f, 3_000f, 100f, isGliding = false)
        engine.onPulse(1, 2_030L, 100f, 3_000f, 100f, isGliding = true)
        assertTrue(engine.targetPx > 250f)

        engine.onPulse(-1, 2_060L, 100f, 3_000f, 100f, isGliding = true)
        assertEquals(0f, engine.targetPx, 0.01f)
    }

    @Test
    fun wheelPageCallbacksAlwaysInvokeLatestPaginatedClosure() {
        val callbacks = EReaderWheelPageCallbacks()
        var currentPage = 0
        val totalPages = 5
        var chapterAdvances = 0

        fun rebind() {
            val capturedPage = currentPage
            callbacks.goNext = {
                if (capturedPage < totalPages - 1) {
                    currentPage = capturedPage + 1
                } else {
                    chapterAdvances += 1
                }
            }
            callbacks.goPrev = {
                if (capturedPage > 0) {
                    currentPage = capturedPage - 1
                }
            }
        }

        rebind()
        callbacks.goNext()
        assertEquals(1, currentPage)
        assertEquals(0, chapterAdvances)

        rebind()
        callbacks.goNext()
        assertEquals(2, currentPage)
        assertEquals(0, chapterAdvances)

        rebind()
        callbacks.goPrev()
        assertEquals(1, currentPage)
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
