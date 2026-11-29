package com.forgefolio.app

import com.forgefolio.app.model.DocumentGeometryMath
import com.forgefolio.app.model.DocxFastScanner
import com.forgefolio.app.model.ImagePageLayout
import com.forgefolio.app.model.ImagePdfLayoutEngine
import com.forgefolio.app.model.ImageScaleMode
import com.forgefolio.app.model.ImageSlotAlignment
import com.forgefolio.app.model.PageOrientation
import com.forgefolio.app.model.PageRangeParser
import com.forgefolio.app.model.PaperSizePreset
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class ConversionModelsTest {

    @Test
    fun pageRangeParserHandlesAllAndCustomRanges() {
        assertEquals(listOf(1, 2, 3, 4, 5), PageRangeParser.parse("", 5))
        assertEquals(listOf(1, 2, 3, 4, 5), PageRangeParser.parse("all", 5))
        assertEquals(listOf(1, 2, 3, 5, 8, 9), PageRangeParser.parse("1-3, 5, 9-8, 99", 10))
    }

    @Test
    fun paperSizePresetOrientsCorrectly() {
        assertEquals(612 to 792, PaperSizePreset.SHORT_BOND.orientedSize(PageOrientation.PORTRAIT))
        assertEquals(792 to 612, PaperSizePreset.SHORT_BOND.orientedSize(PageOrientation.LANDSCAPE))
        assertEquals(612 to 936, PaperSizePreset.LONG_BOND.orientedSize(PageOrientation.PORTRAIT))
        assertEquals(595 to 842, PaperSizePreset.A4.orientedSize(PageOrientation.PORTRAIT))
        assertEquals(612 to 1008, PaperSizePreset.LEGAL.orientedSize(PageOrientation.PORTRAIT))
    }

    @Test
    fun apachePoiXwpfRoundTripsOffline() {
        val baos = ByteArrayOutputStream()
        XWPFDocument().use { doc ->
            val p = doc.createParagraph()
            p.createRun().apply {
                isBold = true
                fontSize = 14
                setText("ForgeFolio Archival Test")
            }
            doc.write(baos)
        }

        XWPFDocument(ByteArrayInputStream(baos.toByteArray())).use { readBack ->
            assertEquals(1, readBack.paragraphs.size)
            assertTrue(readBack.paragraphs[0].text.contains("ForgeFolio Archival Test"))
        }
    }

    @Test
    fun imagePdfLayoutEnginePaginatesAndComputesAlignedSlots() {
        val pagesTwoUp = ImagePdfLayoutEngine.paginate(listOf(1, 2, 3, 4, 5), ImagePageLayout.TWO_UP)
        assertEquals(listOf(listOf(1, 2), listOf(3, 4), listOf(5)), pagesTwoUp)

        val portraitSlots = ImagePdfLayoutEngine.computeSlotRects(
            pageW = 600f,
            pageH = 800f,
            marginPt = 20f,
            gapPt = 20f,
            layout = ImagePageLayout.TWO_UP,
            orientation = PageOrientation.PORTRAIT
        )
        assertEquals(2, portraitSlots.size)
        assertEquals(20f, portraitSlots[0].left, 0.01f)
        assertEquals(390f, portraitSlots[0].bottom, 0.01f)
        assertEquals(410f, portraitSlots[1].top, 0.01f)

        val fourSlots = ImagePdfLayoutEngine.computeSlotRects(
            pageW = 600f,
            pageH = 800f,
            marginPt = 0f,
            gapPt = 0f,
            layout = ImagePageLayout.FOUR_UP,
            orientation = PageOrientation.PORTRAIT
        )
        assertEquals(4, fourSlots.size)
        assertEquals(300f, fourSlots[0].width, 0.01f)
        assertEquals(400f, fourSlots[0].height, 0.01f)

        val topAligned = ImagePdfLayoutEngine.computeImageRectInSlot(
            srcW = 1000,
            srcH = 500,
            slot = fourSlots[0],
            scaleMode = ImageScaleMode.FIT_INSIDE,
            alignment = ImageSlotAlignment.START
        )
        assertEquals(0f, topAligned.top, 0.01f)
        assertEquals(150f, topAligned.height, 0.01f)
    }

    @Test
    fun documentGeometryMathPreservesDocxAndPdfBounds() {
        // A4 landscape in twips (11906 x 16838 portrait -> swapped by landscape flag) with 0.5 in (720 twips) margins
        val a4Landscape = DocumentGeometryMath.resolveDocxSectionGeometry(
            rawWidthTwips = 11906L,
            rawHeightTwips = 16838L,
            isLandscape = true,
            marginTopTwips = 720L,
            marginRightTwips = 1080L,
            marginBottomTwips = 720L,
            marginLeftTwips = 1440L
        )
        assertEquals(841, a4Landscape.widthPt)
        assertEquals(595, a4Landscape.heightPt)
        assertEquals(36f, a4Landscape.marginTopPt, 0.1f)
        assertEquals(54f, a4Landscape.marginRightPt, 0.1f)
        assertEquals(72f, a4Landscape.marginLeftPt, 0.1f)

        val inferred = DocumentGeometryMath.inferMarginsFromTextBounds(
            pageWidthPt = 612f,
            pageHeightPt = 792f,
            minX = 54f,
            minY = 60f,
            maxX = 550f,
            maxY = 730f
        )
        assertEquals(612, inferred.widthPt)
        assertEquals(792, inferred.heightPt)
        assertEquals(54f, inferred.marginLeftPt, 0.1f)
        assertEquals(62f, inferred.marginRightPt, 0.1f)
        assertEquals(60f, inferred.marginTopPt, 0.1f)
        assertEquals(62f, inferred.marginBottomPt, 0.1f)

        assertEquals(595.27f, DocumentGeometryMath.parseOoxmlMeasureToPt("210mm")!!, 0.2f)
        assertEquals(72f, DocumentGeometryMath.parseOoxmlMeasureToPt("1in")!!, 0.05f)
        assertEquals(54f, DocumentGeometryMath.parseOoxmlMeasureToPt("1080.0")!!, 0.05f)
    }

    @Test
    fun docxFastScannerMatchesPoiParagraphTableAndGeometry() {
        val baos = ByteArrayOutputStream()
        XWPFDocument().use { doc ->
            val sectPr = doc.document.body.addNewSectPr()
            sectPr.addNewPgSz().apply {
                w = java.math.BigInteger.valueOf(11906L)
                h = java.math.BigInteger.valueOf(16838L)
                orient = org.openxmlformats.schemas.wordprocessingml.x2006.main.STPageOrientation.LANDSCAPE
            }
            sectPr.addNewPgMar().apply {
                top = java.math.BigInteger.valueOf(720L)
                right = java.math.BigInteger.valueOf(1080L)
                bottom = java.math.BigInteger.valueOf(720L)
                left = java.math.BigInteger.valueOf(1440L)
            }
            doc.createParagraph().createRun().setText("First paragraph")
            doc.createParagraph().createRun().setText("Second paragraph")
            val tbl = doc.createTable(1, 2)
            tbl.getRow(0).getCell(0).text = "Cell A"
            doc.write(baos)
        }

        val scan = DocxFastScanner.scan(ByteArrayInputStream(baos.toByteArray()))!!
        assertEquals(2, scan.paragraphCount)
        assertEquals(1, scan.tableCount)
        assertEquals(841, scan.geometry.widthPt)
        assertEquals(595, scan.geometry.heightPt)
        assertEquals(36f, scan.geometry.marginTopPt, 0.1f)
        assertEquals(54f, scan.geometry.marginRightPt, 0.1f)
        assertEquals(72f, scan.geometry.marginLeftPt, 0.1f)
    }
}
