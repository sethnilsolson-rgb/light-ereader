package com.setholson.ereader.model

import com.setholson.ereader.data.CachedPdfTextBook
import kotlin.math.ceil
import kotlin.math.roundToInt

data class NarrativeBounds(
    /** Number of chapters (EPUB/TXT) or pages (PDF) belonging to the main narrative (1..totalCount). */
    val narrativeCount: Int,
    /** Total chapters or pages in the file. */
    val totalCount: Int,
    /** Word counts per chapter/page (size == totalCount, or empty if unavailable). */
    val unitWordCounts: List<Int>,
    /** Total words within 0 until narrativeCount. */
    val narrativeTotalWords: Int,
    /** How many back-matter chapters/pages were excluded at the end. */
    val excludedBackMatterCount: Int,
)

data class NarrativeProgressStats(
    val percent: Int,
    val pagesLeft: Int,
    val minutesLeft: Int,
    val inBackMatter: Boolean,
    val excludedBackMatterCount: Int,
)

/**
 * Computes true narrative reading progress (% read, pages left, and time left) by identifying
 * and optionally excluding non-narrative back-matter resources at the back of a book
 * (Index, Endnotes, Bibliography, References, Glossary, Appendix, Acknowledgments, etc.).
 */
object NarrativeProgressAnalyzer {

    const val DEFAULT_WORDS_PER_MINUTE = 235
    const val DEFAULT_WORDS_PER_PAGE = 275

    private val backMatterExactOrPrefixRegex = Regex(
        pattern = """^(?:""" +
            """index|name\s+index|subject\s+index|author\s+index|general\s+index|""" +
            """notes|endnotes|end\s+notes|chapter\s+notes|source\s+notes|footnotes|""" +
            """bibliography|selected\s+bibliography|select\s+bibliography|""" +
            """references|works\s+cited|sources|further\s+reading|suggested\s+reading|""" +
            """glossary|glossary\s+of\s+terms|""" +
            """appendix(?:\s+[a-z0-9ivx]+)?|appendices|""" +
            """acknowledgments|acknowledgements|""" +
            """about\s+the\s+author(?:s)?|about\s+the\s+publisher|about\s+this\s+book|""" +
            """colophon|credits|permissions|illustration\s+credits|photo\s+credits|image\s+credits|""" +
            """also\s+by\b.*|other\s+books\s+by\b.*|books\s+by\b.*|""" +
            """praise\s+for\b.*|acclaim\s+for\b.*|""" +
            """reading\s+group\s+guide|book\s+club\s+questions|discussion\s+questions|study\s+guide|""" +
            """excerpt\s+from\b.*|preview\s+of\b.*|sneak\s+peek\b.*|""" +
            """copyright|publication\s+history|list\s+of\s+illustrations|list\s+of\s+figures|list\s+of\s+tables""" +
            """)(?:\s*[:\-–—].*)?$""",
        option = RegexOption.IGNORE_CASE,
    )

    private val backMatterInlineHeadingRegex = Regex(
        pattern = """^(?:notes\s+to\s+chapter|notes\s+for\s+chapter|appendix\s+[a-z0-9]|index\s+of\s+)""",
        option = RegexOption.IGNORE_CASE,
    )

    fun isBackMatterTitle(rawTitle: String?): Boolean {
        val cleaned = rawTitle
            ?.replace(Regex("""[\u00A0\s]+"""), " ")
            ?.trim()
            ?.trimEnd('.', ':', '-', '–', '—')
            ?.trim()
            .orEmpty()
        if (cleaned.isEmpty() || cleaned.length > 90) return false
        return backMatterExactOrPrefixRegex.matches(cleaned) ||
            backMatterInlineHeadingRegex.containsMatchIn(cleaned)
    }

    fun countWords(text: String): Int {
        if (text.isBlank()) return 0
        var count = 0
        var inWord = false
        for (c in text) {
            if (c.isLetterOrDigit()) {
                if (!inWord) {
                    count++
                    inWord = true
                }
            } else if (c != '\'' && c != '\u2019' && c != '-') {
                inWord = false
            }
        }
        return count
    }

    fun analyzeTextBook(book: ParsedBook): NarrativeBounds {
        val chapters = book.chapters
        val total = chapters.size
        if (total == 0) {
            return NarrativeBounds(0, 0, emptyList(), 0, 0)
        }

        val wordCounts = chapters.map { chapter ->
            chapter.blocks.sumOf { countWords(it.text) }.coerceAtLeast(1)
        }

        // Only scan the tail of multi-chapter books (last 45%, keeping at least the first chapter)
        var narrativeEnd = total
        if (total >= 3) {
            val minNarrativeChapters = (total * 0.55f).roundToInt().coerceAtLeast(1)
            for (idx in total - 1 downTo minNarrativeChapters) {
                val ch = chapters[idx]
                val firstHeading = ch.blocks.firstOrNull { it.isHeading }?.text
                val firstLine = ch.blocks.firstOrNull()?.text?.take(80)
                val matchesBackMatter = isBackMatterTitle(ch.title) ||
                    isBackMatterTitle(firstHeading) ||
                    (firstLine != null && firstLine.length <= 50 && isBackMatterTitle(firstLine))
                if (matchesBackMatter) {
                    narrativeEnd = idx
                } else {
                    break
                }
            }
        }

        val excluded = (total - narrativeEnd).coerceAtLeast(0)
        val narrativeWords = wordCounts.take(narrativeEnd).sum().coerceAtLeast(1)
        return NarrativeBounds(
            narrativeCount = narrativeEnd.coerceAtLeast(1),
            totalCount = total,
            unitWordCounts = wordCounts,
            narrativeTotalWords = narrativeWords,
            excludedBackMatterCount = excluded,
        )
    }

    fun analyzePdfBook(
        totalPages: Int,
        cachedText: CachedPdfTextBook?,
    ): NarrativeBounds {
        if (totalPages <= 0) {
            return NarrativeBounds(0, 0, emptyList(), 0, 0)
        }
        if (cachedText == null || cachedText.pages.isEmpty()) {
            val fallbackWords = List(totalPages) { DEFAULT_WORDS_PER_PAGE }
            return NarrativeBounds(
                narrativeCount = totalPages,
                totalCount = totalPages,
                unitWordCounts = fallbackWords,
                narrativeTotalWords = totalPages * DEFAULT_WORDS_PER_PAGE,
                excludedBackMatterCount = 0,
            )
        }

        val pageMap = cachedText.pages.associateBy { it.pageIndex }
        val wordCounts = List(totalPages) { idx ->
            val p = pageMap[idx]
            val words = p?.blocks?.sumOf { countWords(it.text) } ?: 0
            if (words > 0) words else DEFAULT_WORDS_PER_PAGE
        }

        // Scan backward from the end looking for the earliest back-matter heading in the tail 38% of pages.
        // Once we spot a back-matter section heading (e.g., "NOTES" on p.260, "INDEX" on p.290),
        // everything from that heading to the end of the PDF is back matter!
        var narrativeEnd = totalPages
        if (totalPages >= 12) {
            val minNarrativePage = (totalPages * 0.62f).roundToInt().coerceAtLeast(1)
            var earliestBackMatterStart = totalPages
            var seenBackMatterHeading = false
            for (idx in totalPages - 1 downTo minNarrativePage) {
                val page = pageMap[idx] ?: continue
                val topBlocks = page.blocks.take(3)
                val hasBackMatterStart = topBlocks.any { blk ->
                    (blk.isHeading || blk.text.length <= 45) && isBackMatterTitle(blk.text)
                }
                if (hasBackMatterStart) {
                    earliestBackMatterStart = idx
                    seenBackMatterHeading = true
                } else if (seenBackMatterHeading) {
                    // Check if we hit an obvious regular chapter heading above back-matter
                    val hasChapterHeading = topBlocks.any { blk ->
                        blk.isHeading && Regex("""^(?:chapter|part|epilogue|conclusion)\b""", RegexOption.IGNORE_CASE)
                            .containsMatchIn(blk.text.trim())
                    }
                    if (hasChapterHeading) break
                }
            }
            if (seenBackMatterHeading) {
                narrativeEnd = earliestBackMatterStart.coerceAtLeast(1)
            }
        }

        val excluded = (totalPages - narrativeEnd).coerceAtLeast(0)
        val narrativeWords = wordCounts.take(narrativeEnd).sum().coerceAtLeast(1)
        return NarrativeBounds(
            narrativeCount = narrativeEnd,
            totalCount = totalPages,
            unitWordCounts = wordCounts,
            narrativeTotalWords = narrativeWords,
            excludedBackMatterCount = excluded,
        )
    }

    fun computeProgress(
        bounds: NarrativeBounds,
        currentUnitIndex: Int,
        unitScrollPermille: Int,
        excludeBackMatter: Boolean,
        isPdfFixedPages: Boolean = false,
        wordsPerMinute: Int = DEFAULT_WORDS_PER_MINUTE,
    ): NarrativeProgressStats {
        if (bounds.totalCount <= 0) {
            return NarrativeProgressStats(0, 0, 0, false, 0)
        }
        val activeCount = if (excludeBackMatter) bounds.narrativeCount else bounds.totalCount
        val activeExcluded = if (excludeBackMatter) bounds.excludedBackMatterCount else 0
        val clampedPermille = unitScrollPermille.coerceIn(0, 1000)

        if (excludeBackMatter && bounds.excludedBackMatterCount > 0 && currentUnitIndex >= activeCount) {
            return NarrativeProgressStats(
                percent = 100,
                pagesLeft = 0,
                minutesLeft = 0,
                inBackMatter = true,
                excludedBackMatterCount = activeExcluded,
            )
        }

        val unitIdx = currentUnitIndex.coerceIn(0, (activeCount - 1).coerceAtLeast(0))
        val unitWords = bounds.unitWordCounts
        val totalWords = if (unitWords.size >= activeCount) {
            unitWords.take(activeCount).sum().coerceAtLeast(1)
        } else {
            (activeCount * DEFAULT_WORDS_PER_PAGE).coerceAtLeast(1)
        }

        val wordsBeforeCurrent = if (unitWords.size >= activeCount) {
            unitWords.take(unitIdx).sum()
        } else {
            unitIdx * DEFAULT_WORDS_PER_PAGE
        }
        val currentUnitWords = unitWords.getOrNull(unitIdx) ?: DEFAULT_WORDS_PER_PAGE
        val wordsInCurrent = ((currentUnitWords.toLong() * clampedPermille.toLong()) / 1000L).toInt()
        val wordsRead = (wordsBeforeCurrent + wordsInCurrent).coerceIn(0, totalWords)
        val wordsRemaining = (totalWords - wordsRead).coerceAtLeast(0)

        val percent = ((wordsRead.toDouble() / totalWords.toDouble()) * 100.0)
            .roundToInt()
            .coerceIn(0, 100)

        val pagesLeft = if (isPdfFixedPages) {
            (activeCount - 1 - unitIdx).coerceAtLeast(0)
        } else {
            if (wordsRemaining <= 0) 0 else ceil(wordsRemaining.toDouble() / DEFAULT_WORDS_PER_PAGE.toDouble()).toInt()
        }

        val minutesLeft = if (wordsRemaining <= 0) {
            0
        } else {
            ceil(wordsRemaining.toDouble() / wordsPerMinute.coerceAtLeast(100).toDouble()).toInt()
        }

        return NarrativeProgressStats(
            percent = percent,
            pagesLeft = pagesLeft,
            minutesLeft = minutesLeft,
            inBackMatter = false,
            excludedBackMatterCount = activeExcluded,
        )
    }

    fun formatMinutesLeft(minutesLeft: Int): String {
        if (minutesLeft <= 0) return "Done"
        if (minutesLeft < 60) return "${minutesLeft}m left"
        val hrs = minutesLeft / 60
        val mins = minutesLeft % 60
        return if (mins == 0) "${hrs}h left" else "${hrs}h ${mins}m left"
    }

    fun formatCompactLabel(
        mode: ReaderProgressMode,
        stats: NarrativeProgressStats,
        chapterPercent: Int,
        unitLabel: String = "p",
    ): String? {
        if (mode == ReaderProgressMode.HIDDEN) return null
        if (stats.inBackMatter) {
            return when (mode) {
                ReaderProgressMode.CHAPTER -> "Ch $chapterPercent%"
                else -> "Back matter"
            }
        }
        return when (mode) {
            ReaderProgressMode.BOOK -> "${stats.percent}%"
            ReaderProgressMode.TIME_LEFT -> formatMinutesLeft(stats.minutesLeft)
            ReaderProgressMode.PAGES_LEFT -> if (stats.pagesLeft <= 0) "Last $unitLabel" else "${stats.pagesLeft} ${unitLabel} left"
            ReaderProgressMode.CHAPTER -> "Ch $chapterPercent%"
            ReaderProgressMode.HIDDEN -> null
        }
    }
}
