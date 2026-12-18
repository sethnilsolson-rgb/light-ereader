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
import com.setholson.ereader.ui.WheelMultiClickClassifier
import com.setholson.ereader.ui.WheelPressDecision
import com.setholson.ereader.ui.WheelSensitivity
import com.setholson.ereader.ui.findMatchingEReaderBookmark
import com.setholson.ereader.ui.resolveEReaderWheelAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
    fun wheelInvertSwapsScrollDirectionWithoutAffectingClicks() {
        assertEquals(
            EReaderWheelAction.SCROLL_DOWN,
            resolveEReaderWheelAction(
                keyCode = LIGHT_KEYCODE_ROTARY_TURN_UP,
                wheelEnabled = true,
                isPagedLikeMode = false,
                overlayBlocked = false,
                wheelInverted = true,
            ),
        )
        assertEquals(
            EReaderWheelAction.SCROLL_UP,
            resolveEReaderWheelAction(
                keyCode = LIGHT_KEYCODE_ROTARY_TURN_DOWN,
                wheelEnabled = true,
                isPagedLikeMode = false,
                overlayBlocked = false,
                wheelInverted = true,
            ),
        )
        assertEquals(
            EReaderWheelAction.NEXT_PAGE,
            resolveEReaderWheelAction(
                keyCode = LIGHT_KEYCODE_ROTARY_BUTTON_PRESS,
                wheelEnabled = true,
                isPagedLikeMode = false,
                overlayBlocked = false,
                wheelInverted = true,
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
        assertTrue(firstStep in 3f..15f, "Expected gentle C1 first-frame step, got $firstStep")

        var total = firstStep
        repeat(60) {
            if (!engine.isSettled) {
                val delta = engine.stepFrame(dtSec = 1f / 60f, maxScrollPx = 3_000f)
                assertTrue(delta >= 0f, "Spring must not overshoot target, got delta=$delta")
                total += delta
            }
        }
        assertTrue(engine.isSettled)
        assertEquals(100f, total, 0.8f)

        engine.onPulse(1, 2_000L, 100f, 3_000f, 100f, isGliding = false)
        engine.onPulse(1, 2_030L, 100f, 3_000f, 100f, isGliding = true)
        assertTrue(engine.targetPx > 350f)

        engine.onPulse(-1, 2_060L, 100f, 3_000f, 100f, isGliding = true)
        assertEquals(0f, engine.targetPx, 0.01f)
    }

    @Test
    fun bookmarkMatchingStaysSyncedAcrossNormalAndFullScreen() {
        val bm = BookBookmarkEntity(
            id = 10L,
            bookId = "book-1",
            bookTitle = "Moby Dick",
            format = "EPUB",
            positionIndex = 2,
            positionLabel = "Chapter 3",
            scrollPermille = 444,
            snippet = "Call me Ishmael",
        )
        // Normal max=1350, scrollY=600 -> 444; Full-Screen max=950 (chromeDelta=400), scrollY=600 -> 632
        val inFull = findMatchingEReaderBookmark(
            bookmarks = listOf(bm),
            isPagedMode = false,
            pagePermilleStart = 0,
            pagePermilleEnd = 1000,
            isLastPage = false,
            scrollPx = 600,
            maxScrollPx = 950,
            isFullScreen = true,
            chromeDeltaPx = 400,
        )
        assertNotNull(inFull, "Bookmark saved in normal scroll must remain matched in full-screen")
        assertEquals(10L, inFull.id)

        val scrolledAway = findMatchingEReaderBookmark(
            bookmarks = listOf(bm),
            isPagedMode = false,
            pagePermilleStart = 0,
            pagePermilleEnd = 1000,
            isLastPage = false,
            scrollPx = 40,
            maxScrollPx = 950,
            isFullScreen = true,
            chromeDeltaPx = 400,
        )
        assertNull(scrolledAway)

        // Paged mode: bookmark at 444 matches repaginated full-screen page spanning 300..560
        val onFullPage = findMatchingEReaderBookmark(
            bookmarks = listOf(bm),
            isPagedMode = true,
            pagePermilleStart = 300,
            pagePermilleEnd = 560,
            isLastPage = false,
            scrollPx = 0,
            maxScrollPx = 0,
            isFullScreen = true,
            chromeDeltaPx = 400,
        )
        assertNotNull(onFullPage)
        assertEquals(10L, onFullPage.id)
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

    @Test
    fun wheelMultiClickClassifierDistinguishesSingleDoubleAndInstantTriple() {
        val instantDouble = WheelMultiClickClassifier(clickWindowMs = 360L)

        val d1 = instantDouble.onPress(1_000L)
        assertTrue(d1 is WheelPressDecision.ScheduleSingle)
        assertTrue(instantDouble.commitPending(1_000L, 1))

        assertTrue(instantDouble.onPress(2_000L) is WheelPressDecision.ScheduleSingle)
        assertEquals(WheelPressDecision.TriggerDoubleNow, instantDouble.onPress(2_180L))
        assertEquals(false, instantDouble.commitPending(2_000L, 1))

        val tripleMode = WheelMultiClickClassifier(
            clickWindowMs = 360L,
            tripleWindowMs = 300L,
            enableTripleClick = true,
        )
        assertTrue(tripleMode.onPress(3_000L) is WheelPressDecision.ScheduleSingle)
        assertTrue(tripleMode.onPress(3_150L) is WheelPressDecision.ScheduleDouble)
        assertEquals(WheelPressDecision.TriggerTripleNow, tripleMode.onPress(3_300L))
        assertEquals(false, tripleMode.commitPending(3_150L, 2))
    }

    @Test
    fun spinToFlySustainedAccelerationRampsUpAndRespectsDisableFlag() {
        val accelEngine = SmoothWheelScrollEngine()
        var now = 1_000L
        repeat(16) { i ->
            accelEngine.onPulse(
                direction = 1,
                nowMs = now,
                actualScrollPx = accelEngine.currentPx,
                maxScrollPx = 50_000f,
                baseStepPx = 40f,
                isGliding = i > 0,
                accelerationEnabled = true,
            )
            now += 60L
        }

        val linearEngine = SmoothWheelScrollEngine()
        now = 1_000L
        repeat(16) { i ->
            linearEngine.onPulse(
                direction = 1,
                nowMs = now,
                actualScrollPx = linearEngine.currentPx,
                maxScrollPx = 50_000f,
                baseStepPx = 40f,
                isGliding = i > 0,
                accelerationEnabled = false,
            )
            now += 60L
        }

        assertTrue(
            accelEngine.targetPx > linearEngine.targetPx * 2.5f,
            "Expected Spin-to-Fly target (${accelEngine.targetPx}) >> linear (${linearEngine.targetPx})",
        )
        assertEquals(WheelSensitivity.BALANCED, WheelSensitivity.fromName("unknown"))
        assertEquals(WheelSensitivity.FAST, WheelSensitivity.BALANCED.next())
    }
}
