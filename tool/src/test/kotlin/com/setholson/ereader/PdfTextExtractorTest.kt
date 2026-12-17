package com.setholson.ereader

import com.setholson.ereader.data.PdfTextExtractionResult
import com.setholson.ereader.data.PdfTextExtractor
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PdfTextExtractorTest {

    @Test
    fun extractsMultiPagePdfWithHeadingsKerningAndDehyphenation() {
        val page1Stream = """
            BT
            /F1 18 Tf
            72 740 Td
            (Chapter 1: Into the Light) Tj
            /F1 12 Tf
            0 -32 Td
            [(It was a bright cold day in April, and the clocks were strik-) -20 ()] TJ
            0 -15 Td
            (ing thirteen across the valley.) Tj
            0 -30 Td
            (A second paragraph starts clearly below.) Tj
            ET
        """.trimIndent()

        val page2Stream = """
            BT
            /F1 12 Tf
            72 720 Td
            [(Hello) -260 (World) -260 (from) -260 (Page) -260 (Two!)] TJ
            ET
        """.trimIndent()

        val pdf = buildSimplePdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>",
                2 to "<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 /Resources << /Font << /F1 5 0 R >> >> >>",
                3 to "<< /Type /Page /Parent 2 0 R /Contents 6 0 R >>",
                4 to "<< /Type /Page /Parent 2 0 R /Contents 7 0 R >>",
                5 to "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
                6 to streamObject(page1Stream.toByteArray(Charsets.ISO_8859_1), compress = false),
                7 to streamObject(page2Stream.toByteArray(Charsets.ISO_8859_1), compress = false),
            ),
            rootObj = 1,
        )

        val progressCalls = mutableListOf<Pair<Int, Int>>()
        val result = PdfTextExtractor.extractBytes(
            bytes = pdf,
            onProgress = { cur, total -> progressCalls.add(cur to total) },
        )

        val success = assertIs<PdfTextExtractionResult.Success>(result)
        assertEquals(2, success.book.pageCount)
        assertEquals(listOf(1 to 2, 2 to 2), progressCalls)

        val p1 = success.book.pages[0]
        assertTrue(p1.blocks.size >= 3, "Expected heading + 2 paragraphs, got: ${p1.blocks}")
        assertEquals("Chapter 1: Into the Light", p1.blocks[0].text)
        assertTrue(p1.blocks[0].isHeading, "Larger font chapter line should be detected as heading")
        assertTrue(
            p1.blocks[1].text.contains("striking thirteen across the valley."),
            "Line-break hyphenation should be joined cleanly, got: ${p1.blocks[1].text}",
        )
        assertEquals("A second paragraph starts clearly below.", p1.blocks[2].text)

        val p2 = success.book.pages[1]
        assertEquals(1, p2.blocks.size)
        assertEquals("Hello World from Page Two!", p2.blocks[0].text)
    }

    @Test
    fun extractsFlateCompressedContentWithTwoByteToUnicodeCMapAndLigatures() {
        val cmap = """
            /CIDInit /ProcSet findresource begin
            12 dict begin
            begincmap
            1 begincodespacerange
            <0000> <FFFF>
            endcodespacerange
            3 beginbfchar
            <0001> <00660069>
            <0002> <201C>
            <0003> <201D>
            endbfchar
            1 beginbfrange
            <0010> <0015> <0041>
            endbfrange
            endcmap
            end
            end
        """.trimIndent()

        // <0002><0010><0011><0012><0003> -> “ABC”  and <0001><0013> -> fiD
        val content = """
            BT
            /F0 12 Tf
            72 700 Td
            <00020010001100120003> Tj
            0 -28 Td
            <00010013> Tj
            ET
        """.trimIndent()

        val pdf = buildSimplePdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>",
                2 to "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                3 to "<< /Type /Page /Parent 2 0 R /Resources << /Font << /F0 4 0 R >> >> /Contents 6 0 R >>",
                4 to "<< /Type /Font /Subtype /Type0 /BaseFont /CustomSubset /ToUnicode 5 0 R >>",
                5 to streamObject(cmap.toByteArray(Charsets.ISO_8859_1), compress = true),
                6 to streamObject(content.toByteArray(Charsets.ISO_8859_1), compress = true),
            ),
            rootObj = 1,
        )

        val result = PdfTextExtractor.extractBytes(pdf)
        val success = assertIs<PdfTextExtractionResult.Success>(result)
        assertEquals(1, success.book.pageCount)
        val texts = success.book.pages[0].blocks.map { it.text }
        assertTrue(texts.any { it.contains("\u201CABC\u201D") }, "Expected smart-quoted ABC, got: $texts")
        assertTrue(texts.any { it.contains("fiD") }, "Expected ligature fiD, got: $texts")
    }

    @Test
    fun extractsTextFromPdf15CompressedObjectStream() {
        // Put Page (3 0) and Font (4 0) inside a compressed /ObjStm (10 0)
        val obj3Body = "<< /Type /Page /Parent 2 0 R /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>"
        val obj4Body = "<< /Type /Font /Subtype /Type1 /BaseFont /Times-Roman /Encoding /WinAnsiEncoding >>"
        val obj3Offset = 0
        val obj4Offset = obj3Body.length + 1
        val header = "3 $obj3Offset 4 $obj4Offset "
        val objStmPayload = (header + obj3Body + "\n" + obj4Body).toByteArray(Charsets.ISO_8859_1)

        val compressedObjStm = flateCompress(objStmPayload)
        val objStmDictAndStream = buildByteStreamObject(
            extraDictEntries = "/Type /ObjStm /N 2 /First ${header.length} /Filter /FlateDecode",
            rawBytes = compressedObjStm,
        )

        val content = "BT /F1 12 Tf 72 720 Td (Modern PDF 1.5 compressed objects work!) Tj ET"

        val pdf = buildRawPdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>".toByteArray(Charsets.ISO_8859_1),
                2 to "<< /Type /Pages /Kids [3 0 R] /Count 1 >>".toByteArray(Charsets.ISO_8859_1),
                5 to streamObject(content.toByteArray(Charsets.ISO_8859_1), compress = true),
                10 to objStmDictAndStream,
            ),
            trailer = "<< /Root 1 0 R >>",
        )

        val result = PdfTextExtractor.extractBytes(pdf)
        val success = assertIs<PdfTextExtractionResult.Success>(result)
        assertEquals(1, success.book.pageCount)
        assertEquals(
            "Modern PDF 1.5 compressed objects work!",
            success.book.pages[0].blocks.first().text,
        )
    }

    @Test
    fun returnsNoTextFoundForScannedImageOnlyPdf() {
        val imageOnlyContent = "q 612 0 0 792 0 0 cm /Im0 Do Q"
        val pdf = buildSimplePdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>",
                2 to "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                3 to "<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>",
                4 to streamObject(imageOnlyContent.toByteArray(Charsets.ISO_8859_1), compress = false),
            ),
            rootObj = 1,
        )

        val result = PdfTextExtractor.extractBytes(pdf)
        assertIs<PdfTextExtractionResult.NoTextFound>(result)
    }

    @Test
    fun detectsEncryptedPdf() {
        val pdf = buildRawPdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>".toByteArray(Charsets.ISO_8859_1),
                2 to "<< /Type /Pages /Kids [] /Count 0 >>".toByteArray(Charsets.ISO_8859_1),
                9 to "<< /Filter /Standard /V 2 /R 3 >>".toByteArray(Charsets.ISO_8859_1),
            ),
            trailer = "<< /Root 1 0 R /Encrypt 9 0 R >>",
        )

        val result = PdfTextExtractor.extractBytes(pdf)
        assertIs<PdfTextExtractionResult.Encrypted>(result)
    }

    @Test
    fun extractsFlippedYAxisPdfInCorrectTopToBottomOrder() {
        // Common modern PDF export (Quartz / Skia / Canva / Chrome):
        // CTM flips Y axis (`1 0 0 -1 0 792 cm`) and text uses negative d (`1 0 0 -1 x y Tm`).
        // Previously this inverted top & bottom lines!
        val flippedStream = """
            q
            1 0 0 -1 0 792 cm
            BT
            /F1 18 Tf
            1 0 0 -1 72 80 Tm
            (Top Heading of the Page) Tj
            /F1 12 Tf
            1 0 0 -1 72 120 Tm
            (First line of paragraph one.) Tj
            0 -16 Td
            (Second line of paragraph one.) Tj
            1 0 0 -1 72 180 Tm
            (Bottom paragraph comes last.) Tj
            ET
            Q
        """.trimIndent()

        val pdf = buildSimplePdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>",
                2 to "<< /Type /Pages /Kids [3 0 R] /Count 1 /Resources << /Font << /F1 4 0 R >> >> >>",
                3 to "<< /Type /Page /Parent 2 0 R /Contents 5 0 R >>",
                4 to "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
                5 to streamObject(flippedStream.toByteArray(Charsets.ISO_8859_1), compress = false),
            ),
            rootObj = 1,
        )

        val result = PdfTextExtractor.extractBytes(pdf)
        val success = assertIs<PdfTextExtractionResult.Success>(result)
        val blocks = success.book.pages[0].blocks
        assertTrue(blocks.size >= 3, "Expected heading + 2 paragraphs, got: $blocks")
        assertEquals("Top Heading of the Page", blocks[0].text)
        assertTrue(blocks[1].text.startsWith("First line of paragraph one."), "Got: ${blocks[1].text}")
        assertTrue(blocks[1].text.contains("Second line of paragraph one."), "Got: ${blocks[1].text}")
        assertEquals("Bottom paragraph comes last.", blocks[2].text)
    }

    @Test
    fun extractsFormXObjectWithCtmAndMatrixWithoutDroppingToBottom() {
        // Callout box stored inside a Form XObject placed near top of page via CTM + /Matrix
        val formStream = """
            BT
            /F1 12 Tf
            0 0 Td
            (Header inside Form XObject) Tj
            ET
        """.trimIndent()

        val pageStream = """
            q
            1 0 0 1 72 740 cm
            /Fm1 Do
            Q
            BT
            /F1 12 Tf
            72 680 Td
            (Main body below the form header.) Tj
            ET
        """.trimIndent()

        val formObj = buildByteStreamObject(
            extraDictEntries = "/Type /XObject /Subtype /Form /Matrix [1 0 0 1 0 0] /Resources << /Font << /F1 4 0 R >> >>",
            rawBytes = formStream.toByteArray(Charsets.ISO_8859_1),
        )

        val pdf = buildSimplePdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>",
                2 to "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                3 to "<< /Type /Page /Parent 2 0 R /Resources << /Font << /F1 4 0 R >> /XObject << /Fm1 5 0 R >> >> /Contents 6 0 R >>",
                4 to "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
                5 to formObj,
                6 to streamObject(pageStream.toByteArray(Charsets.ISO_8859_1), compress = false),
            ),
            rootObj = 1,
        )

        val result = PdfTextExtractor.extractBytes(pdf)
        val success = assertIs<PdfTextExtractionResult.Success>(result)
        val texts = success.book.pages[0].blocks.map { it.text }
        assertEquals(2, texts.size, "Expected 2 blocks, got: $texts")
        assertEquals("Header inside Form XObject", texts[0])
        assertEquals("Main body below the form header.", texts[1])
    }

    @Test
    fun smartLayoutSeparatesSideBySideCalloutBoxWithoutInterleaving() {
        // Self-help book layout: full-width title, left main column, right callout box
        val pageStream = """
            BT
            /F1 18 Tf
            72 740 Td
            (Chapter 3: Better Habits) Tj
            /F1 11 Tf
            1 0 0 1 72 690 Tm
            (Left body line one explains) Tj
            1 0 0 1 360 690 Tm
            (KEY TAKEAWAY BOX) Tj
            1 0 0 1 72 674 Tm
            (the core habit loop clearly.) Tj
            1 0 0 1 360 674 Tm
            (Write down one tiny win) Tj
            1 0 0 1 72 658 Tm
            (Every cue leads to action.) Tj
            1 0 0 1 360 658 Tm
            (every single evening.) Tj
            ET
        """.trimIndent()

        val pdf = buildSimplePdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>",
                2 to "<< /Type /Pages /Kids [3 0 R] /Count 1 /Resources << /Font << /F1 4 0 R >> >> >>",
                3 to "<< /Type /Page /Parent 2 0 R /Contents 5 0 R >>",
                4 to "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
                5 to streamObject(pageStream.toByteArray(Charsets.ISO_8859_1), compress = false),
            ),
            rootObj = 1,
        )

        val result = PdfTextExtractor.extractBytes(pdf, com.setholson.ereader.data.PdfExtractionMode.SMART_LAYOUT)
        val success = assertIs<PdfTextExtractionResult.Success>(result)
        val texts = success.book.pages[0].blocks.map { it.text }
        assertTrue(texts.size >= 3, "Expected title + left column + right callout box, got: $texts")
        assertEquals("Chapter 3: Better Habits", texts[0])
        assertTrue(
            texts[1].contains("Left body line one explains") && texts[1].contains("Every cue leads to action.") && !texts[1].contains("KEY TAKEAWAY"),
            "Main column must not interleave with right callout box, got: ${texts[1]}",
        )
        assertTrue(
            texts[2].contains("KEY TAKEAWAY BOX") && texts[2].contains("every single evening."),
            "Callout box should be grouped cleanly after main column, got: ${texts[2]}",
        )
    }

    @Test
    fun streamOrderModePreservesPdfInternalEmissionOrder() {
        val stream = """
            BT
            /F1 12 Tf
            72 200 Td
            (Emitted first in stream.) Tj
            1 0 0 1 72 700 Tm
            (Emitted second in stream.) Tj
            ET
        """.trimIndent()

        val pdf = buildSimplePdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>",
                2 to "<< /Type /Pages /Kids [3 0 R] /Count 1 /Resources << /Font << /F1 4 0 R >> >> >>",
                3 to "<< /Type /Page /Parent 2 0 R /Contents 5 0 R >>",
                4 to "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
                5 to streamObject(stream.toByteArray(Charsets.ISO_8859_1), compress = false),
            ),
            rootObj = 1,
        )

        val streamRes = assertIs<PdfTextExtractionResult.Success>(
            PdfTextExtractor.extractBytes(pdf, com.setholson.ereader.data.PdfExtractionMode.STREAM_ORDER)
        )
        assertEquals("Emitted first in stream.", streamRes.book.pages[0].blocks[0].text)
        assertEquals("Emitted second in stream.", streamRes.book.pages[0].blocks[1].text)

        val topDownRes = assertIs<PdfTextExtractionResult.Success>(
            PdfTextExtractor.extractBytes(pdf, com.setholson.ereader.data.PdfExtractionMode.SINGLE_COLUMN)
        )
        assertEquals("Emitted second in stream.", topDownRes.book.pages[0].blocks[0].text)
        assertEquals("Emitted first in stream.", topDownRes.book.pages[0].blocks[1].text)
    }

    @Test
    fun respectsRealFontWidthsAndTightKerningWithoutSplittingWords() {
        // Wide custom glyphs (700 units each) where naive width estimation would under-predict endX
        // and falsely insert spaces between consecutive positioned runs, plus tight TJ kerning (-195).
        val widths = (32..122).joinToString(" ") { code ->
            if (code == 32) "280" else "700"
        }
        // "Wonder" = 6 * 700 * 12 / 1000 = 50.4 pt -> next chunk at x = 72 + 50.4 = 122.4 ("ful")
        val content = """
            BT
            /F1 12 Tf
            1 0 0 1 72 720 Tm
            (Wonder) Tj
            1 0 0 1 122.4 720 Tm
            (ful) Tj
            1 0 0 1 150.0 720 Tm
            [(A) -195 (V) -195 (enue) -280 (works) -280 (cleanly.)] TJ
            ET
        """.trimIndent()

        val pdf = buildSimplePdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>",
                2 to "<< /Type /Pages /Kids [3 0 R] /Count 1 /Resources << /Font << /F1 4 0 R >> >> >>",
                3 to "<< /Type /Page /Parent 2 0 R /Contents 5 0 R >>",
                4 to "<< /Type /Font /Subtype /Type1 /BaseFont /WideSerif /Encoding /WinAnsiEncoding /FirstChar 32 /LastChar 122 /Widths [$widths] >>",
                5 to streamObject(content.toByteArray(Charsets.ISO_8859_1), compress = false),
            ),
            rootObj = 1,
        )

        val result = assertIs<PdfTextExtractionResult.Success>(PdfTextExtractor.extractBytes(pdf))
        val text = result.book.pages[0].blocks.joinToString(" ") { it.text }
        assertTrue(text.contains("Wonderful"), "Wide glyph word must not be split, got: $text")
        assertTrue(text.contains("AVenue works cleanly."), "Tight TJ kerning (-195) must not split word, got: $text")
    }

    @Test
    fun mergesDropCapAndCollapsesTrackedHeadingLetters() {
        val content = """
            BT
            /F1 16 Tf
            1 0 0 1 72 740 Tm
            (C H A P T E R) Tj
            /F1 34 Tf
            1 0 0 1 72 676 Tm
            (T) Tj
            /F1 12 Tf
            1 0 0 1 96 694 Tm
            (he morning sun rose quietly) Tj
            1 0 0 1 96 678 Tm
            (over the eastern ridge.) Tj
            ET
        """.trimIndent()

        val pdf = buildSimplePdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>",
                2 to "<< /Type /Pages /Kids [3 0 R] /Count 1 /Resources << /Font << /F1 4 0 R >> >> >>",
                3 to "<< /Type /Page /Parent 2 0 R /Contents 5 0 R >>",
                4 to "<< /Type /Font /Subtype /Type1 /BaseFont /Times-Roman /Encoding /WinAnsiEncoding >>",
                5 to streamObject(content.toByteArray(Charsets.ISO_8859_1), compress = false),
            ),
            rootObj = 1,
        )

        val result = assertIs<PdfTextExtractionResult.Success>(PdfTextExtractor.extractBytes(pdf))
        val blocks = result.book.pages[0].blocks
        assertEquals("CHAPTER", blocks[0].text)
        assertTrue(blocks[0].isHeading)
        assertTrue(
            blocks[1].text.startsWith("The morning sun rose quietly"),
            "Drop cap should merge directly with opening word, got: ${blocks[1].text}",
        )
    }

    @Test
    fun keepsBoldAndFauxBoldHeadingsSeparateFromBodySentencesWhilePreservingInlineBold() {
        val content = """
            BT
            /F2 12 Tf
            1 0 0 1 72 740 Tm
            (The Power of Small Steps) Tj
            /F1 12 Tf
            1 0 0 1 72 724 Tm
            (Consistency beats intensity when building a habit.) Tj
            1 0 0 1 72 708 Tm
            (You must focus on ) Tj
            /F2 12 Tf
            (daily) Tj
            /F1 12 Tf
            ( progress every morning.) Tj
            1 0 0 1 72 676 Tm
            (A Faux Bold Subheading) Tj
            1 0 0 1 72.3 676 Tm
            (A Faux Bold Subheading) Tj
            1 0 0 1 72 660 Tm
            (This sentence follows right underneath with normal spacing.) Tj
            ET
        """.trimIndent()

        val pdf = buildSimplePdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>",
                2 to "<< /Type /Pages /Kids [3 0 R] /Count 1 /Resources << /Font << /F1 4 0 R /F2 5 0 R >> >> >>",
                3 to "<< /Type /Page /Parent 2 0 R /Contents 6 0 R >>",
                4 to "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
                5 to "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>",
                6 to streamObject(content.toByteArray(Charsets.ISO_8859_1), compress = false),
            ),
            rootObj = 1,
        )

        val result = assertIs<PdfTextExtractionResult.Success>(PdfTextExtractor.extractBytes(pdf))
        val blocks = result.book.pages[0].blocks
        assertEquals(4, blocks.size, "Expected 2 headings + 2 body paragraphs, got: $blocks")
        assertEquals("The Power of Small Steps", blocks[0].text)
        assertTrue(blocks[0].isHeading, "Same-size bold heading should be marked isHeading")
        assertTrue(
            blocks[1].text.contains("Consistency beats intensity") && blocks[1].text.contains("daily progress"),
            "Inline bold word must remain inside body paragraph, got: ${blocks[1].text}",
        )
        assertEquals("A Faux Bold Subheading", blocks[2].text)
        assertTrue(blocks[2].isHeading, "Double-stamped faux-bold heading should be marked isHeading")
        assertEquals("This sentence follows right underneath with normal spacing.", blocks[3].text)
    }

    @Test
    fun formatsMultiColumnTableCleanlyRowByRowInsteadOfMashing() {
        val content = """
            BT
            /F1 12 Tf
            1 0 0 1 72 740 Tm
            (Here is the pricing summary before the table.) Tj
            /F2 11 Tf
            1 0 0 1 72 700 Tm
            (Plan) Tj
            1 0 0 1 200 700 Tm
            (Price) Tj
            1 0 0 1 320 700 Tm
            (Storage) Tj
            /F1 11 Tf
            1 0 0 1 72 682 Tm
            (Basic) Tj
            1 0 0 1 200 682 Tm
            ($9/mo) Tj
            1 0 0 1 320 682 Tm
            (50 GB) Tj
            1 0 0 1 72 664 Tm
            (Pro) Tj
            1 0 0 1 200 664 Tm
            ($19/mo) Tj
            1 0 0 1 320 664 Tm
            (500 GB) Tj
            1 0 0 1 72 620 Tm
            (Closing note below the table.) Tj
            ET
        """.trimIndent()

        val pdf = buildSimplePdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>",
                2 to "<< /Type /Pages /Kids [3 0 R] /Count 1 /Resources << /Font << /F1 4 0 R /F2 5 0 R >> >> >>",
                3 to "<< /Type /Page /Parent 2 0 R /Contents 6 0 R >>",
                4 to "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
                5 to "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>",
                6 to streamObject(content.toByteArray(Charsets.ISO_8859_1), compress = false),
            ),
            rootObj = 1,
        )

        val result = assertIs<PdfTextExtractionResult.Success>(
            PdfTextExtractor.extractBytes(pdf, com.setholson.ereader.data.PdfExtractionMode.SMART_LAYOUT)
        )
        val blocks = result.book.pages[0].blocks
        assertTrue(blocks.any { it.isHeading && it.text == "Plan | Price | Storage" }, "Expected table header row, got: $blocks")
        assertTrue(blocks.any { it.text.contains("Basic") && it.text.contains("$9/mo") && it.text.contains("50 GB") }, "Expected Basic row intact, got: $blocks")
        assertTrue(blocks.any { it.text.contains("Pro") && it.text.contains("$19/mo") && it.text.contains("500 GB") }, "Expected Pro row intact, got: $blocks")
        assertEquals("Closing note below the table.", blocks.last().text)
    }

    @Test
    fun replacesChartAxisTickSoupWithCleanChartPlaceholderKeepingTitle() {
        val content = """
            BT
            /F2 13 Tf
            1 0 0 1 72 740 Tm
            (Figure 2: Quarterly Revenue Growth) Tj
            /F1 9 Tf
            1 0 0 1 72 700 Tm
            (100%) Tj
            1 0 0 1 72 680 Tm
            (75%) Tj
            1 0 0 1 72 660 Tm
            (50%) Tj
            1 0 0 1 72 640 Tm
            (25%) Tj
            1 0 0 1 72 620 Tm
            (0%) Tj
            1 0 0 1 130 605 Tm
            (Q1) Tj
            1 0 0 1 200 605 Tm
            (Q2) Tj
            1 0 0 1 270 605 Tm
            (Q3) Tj
            1 0 0 1 340 605 Tm
            (Q4) Tj
            ET
        """.trimIndent()

        val pdf = buildSimplePdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>",
                2 to "<< /Type /Pages /Kids [3 0 R] /Count 1 /Resources << /Font << /F1 4 0 R /F2 5 0 R >> >> >>",
                3 to "<< /Type /Page /Parent 2 0 R /Contents 6 0 R >>",
                4 to "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
                5 to "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>",
                6 to streamObject(content.toByteArray(Charsets.ISO_8859_1), compress = false),
            ),
            rootObj = 1,
        )

        val result = assertIs<PdfTextExtractionResult.Success>(
            PdfTextExtractor.extractBytes(pdf, com.setholson.ereader.data.PdfExtractionMode.SMART_LAYOUT)
        )
        val texts = result.book.pages[0].blocks.map { it.text }
        assertTrue(texts.any { it == "Figure 2: Quarterly Revenue Growth" }, "Chart title should be preserved, got: $texts")
        assertTrue(texts.any { it.contains("[Chart / Figure") }, "Axis ticks should become clean chart placeholder, got: $texts")
        assertTrue(texts.none { it.contains("100%") && it.contains("Q1") }, "Axis ticks should not be dumped inline, got: $texts")
    }

    @Test
    fun flagsImageQuotePagesWithPreferImageViewEvenWithPageNumber() {
        val textPageStream = "BT /F1 12 Tf 72 720 Td (This is a normal chapter page with plenty of readable book text.) Tj ET"
        val quoteImageOnlyStream = "q 612 0 0 792 0 0 cm /Im1 Do Q"
        val quoteImageWithPageNumStream = """
            q 500 0 0 650 56 80 cm /Im1 Do Q
            BT /F1 10 Tf 300 40 Td (42) Tj ET
        """.trimIndent()

        val fakeImageObj = buildByteStreamObject(
            extraDictEntries = "/Type /XObject /Subtype /Image /Width 10 /Height 10 /ColorSpace /DeviceGray /BitsPerComponent 8",
            rawBytes = ByteArray(10),
        )

        val pdf = buildSimplePdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>",
                2 to "<< /Type /Pages /Kids [3 0 R 4 0 R 5 0 R] /Count 3 /Resources << /Font << /F1 6 0 R >> /XObject << /Im1 7 0 R >> >> >>",
                3 to "<< /Type /Page /Parent 2 0 R /Contents 8 0 R >>",
                4 to "<< /Type /Page /Parent 2 0 R /Contents 9 0 R >>",
                5 to "<< /Type /Page /Parent 2 0 R /Contents 10 0 R >>",
                6 to "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
                7 to fakeImageObj,
                8 to streamObject(textPageStream.toByteArray(Charsets.ISO_8859_1), compress = false),
                9 to streamObject(quoteImageOnlyStream.toByteArray(Charsets.ISO_8859_1), compress = false),
                10 to streamObject(quoteImageWithPageNumStream.toByteArray(Charsets.ISO_8859_1), compress = false),
            ),
            rootObj = 1,
        )

        val result = assertIs<PdfTextExtractionResult.Success>(PdfTextExtractor.extractBytes(pdf))
        assertEquals(3, result.book.pageCount)
        assertTrue(!result.book.pages[0].preferImageView, "Normal text page should stay in text view")
        assertTrue(result.book.pages[1].hasImage && result.book.pages[1].preferImageView, "Image-only quote page should prefer inline image view")
        assertTrue(result.book.pages[2].hasImage && result.book.pages[2].preferImageView, "Image quote page with only page number should prefer inline image view")
    }

    @Test
    fun tableWithBlankMiddleCell_keepsValuesUnderCorrectColumnHeaders() {
        val stream = """
            BT
            /F2 11 Tf
            1 0 0 1 60 700 Tm (Item) Tj
            1 0 0 1 200 700 Tm (Category) Tj
            1 0 0 1 360 700 Tm (Price) Tj
            /F1 11 Tf
            1 0 0 1 60 680 Tm (Compass) Tj
            1 0 0 1 200 680 Tm (Gear) Tj
            1 0 0 1 360 680 Tm ($25) Tj
            1 0 0 1 60 660 Tm (Lantern) Tj
            1 0 0 1 360 660 Tm ($40) Tj
            1 0 0 1 60 640 Tm (Map) Tj
            1 0 0 1 200 640 Tm (Paper) Tj
            1 0 0 1 360 640 Tm ($10) Tj
            ET
        """.trimIndent()

        val pdf = buildSimplePdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>",
                2 to "<< /Type /Pages /Kids [3 0 R] /Count 1 /Resources << /Font << /F1 4 0 R /F2 5 0 R >> >> >>",
                3 to "<< /Type /Page /Parent 2 0 R /Contents 6 0 R >>",
                4 to "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
                5 to "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>",
                6 to streamObject(stream.toByteArray(Charsets.ISO_8859_1), compress = false),
            ),
            rootObj = 1,
        )

        val result = assertIs<PdfTextExtractionResult.Success>(PdfTextExtractor.extractBytes(pdf))
        val blocks = result.book.pages.single().blocks
        val lanternBlock = blocks.firstOrNull { it.text.contains("Lantern") }
        assertTrue(lanternBlock != null, "Expected Lantern row in blocks: $blocks")
        assertTrue(
            lanternBlock.text.contains("Price: $40"),
            "Missing middle cell should map $40 to Price (not Category), got: ${lanternBlock.text}",
        )
        assertTrue(
            !lanternBlock.text.contains("Category: $40"),
            "Price must not shift into Category column, got: ${lanternBlock.text}",
        )
    }

    @Test
    fun inlineBoldWordsAndLeadIns_preserveExactBoldRangesAndParagraphBreaks() {
        val stream = """
            BT
            /F1 11 Tf
            1 0 0 1 60 700 Tm (Normal opening sentence ends cleanly.) Tj
            /F2 11 Tf
            1 0 0 1 60 684 Tm (Key Insight:) Tj
            /F1 11 Tf
            1 0 0 1 132 684 Tm (Keep bold lead-ins clean with ) Tj
            /F2 11 Tf
            1 0 0 1 290 684 Tm (emphasis) Tj
            /F1 11 Tf
            1 0 0 1 345 684 Tm ( preserved.) Tj
            ET
        """.trimIndent()

        val pdf = buildSimplePdf(
            objects = listOf(
                1 to "<< /Type /Catalog /Pages 2 0 R >>",
                2 to "<< /Type /Pages /Kids [3 0 R] /Count 1 /Resources << /Font << /F1 4 0 R /F2 5 0 R >> >> >>",
                3 to "<< /Type /Page /Parent 2 0 R /Contents 6 0 R >>",
                4 to "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
                5 to "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>",
                6 to streamObject(stream.toByteArray(Charsets.ISO_8859_1), compress = false),
            ),
            rootObj = 1,
        )

        val result = assertIs<PdfTextExtractionResult.Success>(PdfTextExtractor.extractBytes(pdf))
        val blocks = result.book.pages.single().blocks
        val insightBlock = blocks.firstOrNull { it.text.startsWith("Key Insight:") }
        assertTrue(insightBlock != null, "Bold lead-in should start its own paragraph: $blocks")
        assertTrue(insightBlock.boldRanges.size >= 4, "Expected bold ranges for 'Key Insight:' and 'emphasis': ${insightBlock.boldRanges}")
        val boldSubstrings = buildList {
            var i = 0
            while (i + 1 < insightBlock.boldRanges.size) {
                add(insightBlock.text.substring(insightBlock.boldRanges[i], insightBlock.boldRanges[i + 1]))
                i += 2
            }
        }
        assertTrue(boldSubstrings.any { it.contains("Key Insight:") }, "Expected bold lead-in span, got $boldSubstrings")
        assertTrue(boldSubstrings.any { it.contains("emphasis") }, "Expected inline bold word span, got $boldSubstrings")
    }

    // -------------------------------------------------------------------------
    // Minimal synthetic PDF builder helpers for unit tests
    // -------------------------------------------------------------------------

    private fun buildSimplePdf(objects: List<Pair<Int, Any>>, rootObj: Int): ByteArray {
        val rawObjects = objects.map { (id, body) ->
            id to when (body) {
                is ByteArray -> body
                is String -> body.toByteArray(Charsets.ISO_8859_1)
                else -> error("Unsupported body")
            }
        }
        return buildRawPdf(rawObjects, "<< /Root $rootObj 0 R >>")
    }

    private fun buildRawPdf(objects: List<Pair<Int, ByteArray>>, trailer: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("%PDF-1.5\n".toByteArray(Charsets.ISO_8859_1))
        for ((id, body) in objects) {
            out.write("$id 0 obj\n".toByteArray(Charsets.ISO_8859_1))
            out.write(body)
            out.write("\nendobj\n".toByteArray(Charsets.ISO_8859_1))
        }
        out.write("trailer\n$trailer\n%%EOF\n".toByteArray(Charsets.ISO_8859_1))
        return out.toByteArray()
    }

    private fun streamObject(data: ByteArray, compress: Boolean): ByteArray {
        return if (compress) {
            val deflated = flateCompress(data)
            buildByteStreamObject("/Filter /FlateDecode", deflated)
        } else {
            buildByteStreamObject("", data)
        }
    }

    private fun buildByteStreamObject(extraDictEntries: String, rawBytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val extra = if (extraDictEntries.isBlank()) "" else " $extraDictEntries"
        out.write("<< /Length ${rawBytes.size}$extra >>\nstream\n".toByteArray(Charsets.ISO_8859_1))
        out.write(rawBytes)
        out.write("\nendstream".toByteArray(Charsets.ISO_8859_1))
        return out.toByteArray()
    }

    private fun flateCompress(input: ByteArray): ByteArray {
        val deflater = Deflater()
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!deflater.finished()) {
            val count = deflater.deflate(buf)
            if (count > 0) out.write(buf, 0, count)
        }
        deflater.end()
        return out.toByteArray()
    }
}
