package com.forgefolio.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.StyleSpan
import com.forgefolio.app.model.ConversionResult
import com.forgefolio.app.model.DocumentGeometryMath
import com.forgefolio.app.model.DocumentPageFormatMode
import com.forgefolio.app.model.DocxDocumentInfo
import com.forgefolio.app.model.MarginPreset
import com.forgefolio.app.model.PageGeometrySpec
import com.forgefolio.app.model.PageOrientation
import com.forgefolio.app.model.PageRangeParser
import com.forgefolio.app.model.PaperSizePreset
import com.forgefolio.app.model.PdfDocumentInfo
import com.forgefolio.app.model.PdfToWordMode
import com.tom_roush.pdfbox.contentstream.PDFGraphicsStreamEngine
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImage
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlinx.coroutines.ensureActive
import org.apache.poi.util.Units
import org.apache.poi.xwpf.usermodel.BodyElementType
import org.apache.poi.xwpf.usermodel.IBodyElement
import org.apache.poi.xwpf.usermodel.ParagraphAlignment
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.apache.poi.xwpf.usermodel.XWPFParagraph
import org.apache.poi.xwpf.usermodel.XWPFPicture
import org.apache.poi.xwpf.usermodel.XWPFTable
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STPageOrientation
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class WordConversionRepository(private val context: Context) {

    fun inspectDocx(uri: Uri): DocxDocumentInfo {
        val (name, size) = SafFileHelper.queryFileMeta(context, uri, "document.docx")
        var paraCount = 0
        var tableCount = 0
        var imageCount = 0
        var geometry = PageGeometrySpec()
        context.contentResolver.openInputStream(uri)?.use { stream ->
            XWPFDocument(stream).use { doc ->
                paraCount = doc.paragraphs.size
                tableCount = doc.tables.size
                imageCount = doc.allPictures.size
                geometry = extractFirstDocxGeometry(doc)
            }
        } ?: error("Unable to open Word (.docx) file.")

        return DocxDocumentInfo(
            uri = uri,
            displayName = name,
            sizeBytes = size,
            paragraphCount = paraCount,
            tableCount = tableCount,
            imageCount = imageCount,
            originalGeometry = geometry
        )
    }

    suspend fun convertDocxToPdf(
        docxInfo: DocxDocumentInfo,
        formatMode: DocumentPageFormatMode,
        paperPreset: PaperSizePreset,
        marginPreset: MarginPreset,
        outputUri: Uri,
        onProgress: (current: Int, total: Int, message: String) -> Unit
    ): ConversionResult {
        val pdfDoc = PdfDocument()
        var pageIndex = 0
        var embeddedPictureCount = 0
        lateinit var geometryLabel: String

        try {
            context.contentResolver.openInputStream(docxInfo.uri)?.use { input ->
                XWPFDocument(input).use { xwpf ->
                    val elements = xwpf.bodyElements
                    val sectionList = collectDocxSections(xwpf, elements)

                    var activeGeom = if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) {
                        sectionList.firstOrNull() ?: extractFirstDocxGeometry(xwpf)
                    } else {
                        val safePaper = if (paperPreset == PaperSizePreset.FIT_TO_IMAGE) {
                            PaperSizePreset.SHORT_BOND
                        } else {
                            paperPreset
                        }
                        val (w, h) = safePaper.orientedSize(PageOrientation.PORTRAIT)
                        val m = marginPreset.marginPt
                        PageGeometrySpec(
                            widthPt = w,
                            heightPt = h,
                            marginTopPt = m,
                            marginRightPt = m,
                            marginBottomPt = m,
                            marginLeftPt = m
                        )
                    }

                    geometryLabel = if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) {
                        "Original (${activeGeom.summaryBadge()})"
                    } else {
                        "${paperPreset.label} (${marginPreset.label})"
                    }

                    val docDefaultFontPt = runCatching {
                        xwpf.styles?.defaultRunStyle?.fontSize?.takeIf { it in 6..72 }
                    }.getOrNull() ?: 11

                    pageIndex = 1
                    var currentPage = pdfDoc.startPage(
                        PdfDocument.PageInfo.Builder(activeGeom.widthPt, activeGeom.heightPt, pageIndex).create()
                    )
                    var canvas = currentPage.canvas
                    canvas.drawColor(Color.WHITE)
                    var cursorY = activeGeom.marginTopPt

                    val basePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.parseColor("#18181B")
                        textSize = docDefaultFontPt.toFloat()
                        typeface = Typeface.SERIF
                    }
                    val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.parseColor("#D4D4D8")
                        style = Paint.Style.STROKE
                        strokeWidth = 0.8f
                    }
                    val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

                    fun contentWidth() = (activeGeom.widthPt - activeGeom.marginLeftPt - activeGeom.marginRightPt)
                        .toInt().coerceAtLeast(72)
                    fun contentHeight() = (activeGeom.heightPt - activeGeom.marginTopPt - activeGeom.marginBottomPt)
                        .coerceAtLeast(72f)
                    fun bottomLimit() = activeGeom.heightPt - activeGeom.marginBottomPt

                    fun startNewPage(nextGeom: PageGeometrySpec = activeGeom) {
                        pdfDoc.finishPage(currentPage)
                        activeGeom = nextGeom
                        pageIndex++
                        currentPage = pdfDoc.startPage(
                            PdfDocument.PageInfo.Builder(activeGeom.widthPt, activeGeom.heightPt, pageIndex).create()
                        )
                        canvas = currentPage.canvas
                        canvas.drawColor(Color.WHITE)
                        cursorY = activeGeom.marginTopPt
                    }

                    fun drawEmbeddedPictures(
                        pictures: List<XWPFPicture>,
                        xStartPt: Float,
                        availWidthPt: Float,
                        align: ParagraphAlignment
                    ) {
                        for (pic in pictures) {
                            val bytes = pic.pictureData?.data ?: continue
                            val bmp = decodeSampledBytes(bytes, 2048) ?: continue
                            try {
                                val ext = runCatching { pic.ctPicture?.spPr?.xfrm?.ext }.getOrNull()
                                val origWPt = ext?.cx?.takeIf { it > 0L }?.let { Units.toPoints(it).toFloat() }
                                    ?: bmp.width.toFloat()
                                val origHPt = ext?.cy?.takeIf { it > 0L }?.let { Units.toPoints(it).toFloat() }
                                    ?: bmp.height.toFloat()

                                val maxH = contentHeight()
                                val fitScale = min(
                                    1f,
                                    min(availWidthPt / origWPt.coerceAtLeast(1f), maxH / origHPt.coerceAtLeast(1f))
                                )
                                val drawW = origWPt * fitScale
                                val drawH = origHPt * fitScale

                                if (cursorY + drawH > bottomLimit() && cursorY > activeGeom.marginTopPt + 4f) {
                                    startNewPage()
                                }
                                // Re-clamp height against possibly updated section height
                                val safeH = min(drawH, contentHeight())
                                val safeW = drawW * (safeH / drawH.coerceAtLeast(1f))

                                val drawX = when (align) {
                                    ParagraphAlignment.CENTER -> xStartPt + (availWidthPt - safeW) / 2f
                                    ParagraphAlignment.RIGHT -> xStartPt + (availWidthPt - safeW)
                                    else -> xStartPt
                                }
                                canvas.drawBitmap(
                                    bmp,
                                    null,
                                    RectF(drawX, cursorY, drawX + safeW, cursorY + safeH),
                                    bitmapPaint
                                )
                                cursorY += safeH + 4f
                                embeddedPictureCount++
                            } finally {
                                bmp.recycle()
                            }
                        }
                    }

                    val total = elements.size.coerceAtLeast(1)
                    var currentSectionIdx = 0

                    elements.forEachIndexed { idx, element ->
                        coroutineContext.ensureActive()
                        onProgress(
                            idx + 1,
                            total,
                            "[${pad2(idx + 1)}/${pad2(total)}] Typesetting block ${idx + 1}..."
                        )

                        when (element.elementType) {
                            BodyElementType.PARAGRAPH -> {
                                val para = element as XWPFParagraph
                                val spannable = buildParagraphSpannable(para, docDefaultFontPt)
                                val pictures = para.runs.flatMap { it.embeddedPictures }

                                val extraBefore = if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL && para.spacingBefore > 0) {
                                    (para.spacingBefore / 20f).coerceIn(0f, 36f)
                                } else {
                                    0f
                                }
                                val extraAfter = if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL && para.spacingAfter >= 0) {
                                    (para.spacingAfter / 20f).coerceIn(0f, 36f)
                                } else {
                                    6f
                                }
                                val cW = contentWidth()
                                val leftIndent = if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL && para.indentationLeft > 0) {
                                    (para.indentationLeft / 20f).coerceIn(0f, cW * 0.45f)
                                } else {
                                    0f
                                }
                                val paraContentW = (cW - leftIndent.toInt()).coerceAtLeast(48)

                                if (spannable.isNotEmpty()) {
                                    cursorY += extraBefore
                                    val alignment = when (para.alignment) {
                                        ParagraphAlignment.CENTER -> Layout.Alignment.ALIGN_CENTER
                                        ParagraphAlignment.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
                                        else -> Layout.Alignment.ALIGN_NORMAL
                                    }
                                    val layout = StaticLayout.Builder.obtain(
                                        spannable,
                                        0,
                                        spannable.length,
                                        basePaint,
                                        paraContentW
                                    )
                                        .setAlignment(alignment)
                                        .setLineSpacing(2f, 1.15f)
                                        .setIncludePad(false)
                                        .build()

                                    for (line in 0 until layout.lineCount) {
                                        val lineTop = layout.getLineTop(line)
                                        val lineBottom = layout.getLineBottom(line)
                                        val lineHeight = (lineBottom - lineTop).toFloat()
                                        if (cursorY + lineHeight > bottomLimit()) {
                                            startNewPage()
                                        }
                                        canvas.save()
                                        canvas.translate(activeGeom.marginLeftPt + leftIndent, cursorY - lineTop)
                                        canvas.clipRect(0, lineTop, paraContentW, lineBottom)
                                        layout.draw(canvas)
                                        canvas.restore()
                                        cursorY += lineHeight
                                    }
                                    cursorY += if (pictures.isNotEmpty()) 4f else extraAfter
                                } else if (pictures.isEmpty()) {
                                    cursorY += 10f
                                    if (cursorY > bottomLimit()) startNewPage()
                                }

                                if (pictures.isNotEmpty()) {
                                    if (spannable.isEmpty()) cursorY += extraBefore
                                    drawEmbeddedPictures(
                                        pictures = pictures,
                                        xStartPt = activeGeom.marginLeftPt + leftIndent,
                                        availWidthPt = paraContentW.toFloat(),
                                        align = para.alignment
                                    )
                                    cursorY += extraAfter
                                }

                                val paraHasSectPr = para.ctp?.pPr?.isSetSectPr == true
                                if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL && paraHasSectPr && idx < elements.lastIndex) {
                                    currentSectionIdx++
                                    val nextGeom = sectionList.getOrNull(currentSectionIdx) ?: activeGeom
                                    startNewPage(nextGeom)
                                }
                            }

                            BodyElementType.TABLE -> {
                                val table = element as XWPFTable
                                val cW = contentWidth()
                                for (row in table.rows) {
                                    val cells = row.tableCells
                                    if (cells.isEmpty()) continue
                                    val colW = (cW / cells.size).coerceAtLeast(36)
                                    val cellPadding = 6f
                                    val innerCellW = (colW - cellPadding * 2).coerceAtLeast(16f)

                                    val cellLayouts = cells.map { cell ->
                                        val txt = cell.text ?: ""
                                        StaticLayout.Builder.obtain(
                                            txt,
                                            0,
                                            txt.length,
                                            basePaint,
                                            innerCellW.toInt().coerceAtLeast(16)
                                        ).build()
                                    }
                                    val cellPicturesList = cells.map { cell ->
                                        cell.paragraphs.flatMap { p -> p.runs.flatMap { r -> r.embeddedPictures } }
                                    }
                                    val cellImgHeights = cellPicturesList.map { pics ->
                                        var sumH = 0f
                                        for (pic in pics) {
                                            val data = pic.pictureData?.data ?: continue
                                            val (bw, bh) = decodeBoundsOnly(data) ?: continue
                                            val ext = runCatching { pic.ctPicture?.spPr?.xfrm?.ext }.getOrNull()
                                            val origW = ext?.cx?.takeIf { it > 0L }?.let { Units.toPoints(it).toFloat() } ?: bw.toFloat()
                                            val origH = ext?.cy?.takeIf { it > 0L }?.let { Units.toPoints(it).toFloat() } ?: bh.toFloat()
                                            val s = min(1f, innerCellW / origW.coerceAtLeast(1f))
                                            sumH += origH * s + 4f
                                        }
                                        sumH
                                    }

                                    val rowContentH = cells.indices.maxOfOrNull { colIdx ->
                                        val txtH = cellLayouts[colIdx].height.toFloat()
                                        val imgH = cellImgHeights[colIdx]
                                        if (imgH > 0f && txtH > 0f) txtH + 4f + imgH else max(txtH, imgH)
                                    } ?: 14f
                                    val rowHeight = rowContentH + cellPadding * 2

                                    if (cursorY + rowHeight > bottomLimit()) {
                                        startNewPage()
                                    }
                                    cells.forEachIndexed { colIdx, _ ->
                                        val cellLeft = activeGeom.marginLeftPt + colIdx * colW
                                        canvas.drawRect(
                                            cellLeft,
                                            cursorY,
                                            cellLeft + colW,
                                            cursorY + rowHeight,
                                            borderPaint
                                        )
                                        canvas.save()
                                        canvas.translate(cellLeft + cellPadding, cursorY + cellPadding)
                                        cellLayouts[colIdx].draw(canvas)
                                        canvas.restore()

                                        val pics = cellPicturesList[colIdx]
                                        if (pics.isNotEmpty()) {
                                            val txtH = cellLayouts[colIdx].height.toFloat()
                                            var imgY = cursorY + cellPadding + if (txtH > 0f) txtH + 4f else 0f
                                            for (pic in pics) {
                                                val data = pic.pictureData?.data ?: continue
                                                val bmp = decodeSampledBytes(data, 1024) ?: continue
                                                try {
                                                    val ext = runCatching { pic.ctPicture?.spPr?.xfrm?.ext }.getOrNull()
                                                    val origW = ext?.cx?.takeIf { it > 0L }?.let { Units.toPoints(it).toFloat() }
                                                        ?: bmp.width.toFloat()
                                                    val origH = ext?.cy?.takeIf { it > 0L }?.let { Units.toPoints(it).toFloat() }
                                                        ?: bmp.height.toFloat()
                                                    val s = min(1f, innerCellW / origW.coerceAtLeast(1f))
                                                    val dw = origW * s
                                                    val dh = origH * s
                                                    val dx = cellLeft + cellPadding + (innerCellW - dw) / 2f
                                                    canvas.drawBitmap(bmp, null, RectF(dx, imgY, dx + dw, imgY + dh), bitmapPaint)
                                                    imgY += dh + 4f
                                                    embeddedPictureCount++
                                                } finally {
                                                    bmp.recycle()
                                                }
                                            }
                                        }
                                    }
                                    cursorY += rowHeight
                                }
                                cursorY += 8f
                            }

                            else -> Unit
                        }
                    }

                    pdfDoc.finishPage(currentPage)
                }
            } ?: error("Unable to open Word (.docx) file.")

            context.contentResolver.openOutputStream(outputUri)?.use { out ->
                pdfDoc.writeTo(out)
            } ?: error("Unable to open output PDF stream.")
        } finally {
            pdfDoc.close()
        }

        val (outName, outSize) = SafFileHelper.queryFileMeta(context, outputUri, "ForgeFolio_Doc.pdf")
        val mediaSuffix = if (embeddedPictureCount > 0) " • $embeddedPictureCount embedded image(s)" else ""
        return ConversionResult(
            uri = outputUri,
            displayName = outName,
            mimeType = "application/pdf",
            summary = "Rendered $pageIndex PDF page(s) • $geometryLabel$mediaSuffix • ${PageRangeParser.formatBytes(outSize)}."
        )
    }

    suspend fun convertPdfToDocx(
        pdfInfo: PdfDocumentInfo,
        pageRangeRaw: String,
        mode: PdfToWordMode,
        renderDpi: Int,
        formatMode: DocumentPageFormatMode,
        paperPreset: PaperSizePreset,
        marginPreset: MarginPreset,
        outputUri: Uri,
        onProgress: (current: Int, total: Int, message: String) -> Unit
    ): ConversionResult {
        val targetPages = PageRangeParser.parse(pageRangeRaw, pdfInfo.pageCount)
        require(targetPages.isNotEmpty()) { "No valid pages matched range \"$pageRangeRaw\"." }

        val safePresetPaper = if (paperPreset == PaperSizePreset.FIT_TO_IMAGE) {
            PaperSizePreset.SHORT_BOND
        } else {
            paperPreset
        }
        val (presetW, presetH) = safePresetPaper.orientedSize(PageOrientation.PORTRAIT)
        val customGeom = PageGeometrySpec(
            widthPt = presetW,
            heightPt = presetH,
            marginTopPt = marginPreset.marginPt,
            marginRightPt = marginPreset.marginPt,
            marginBottomPt = marginPreset.marginPt,
            marginLeftPt = marginPreset.marginPt
        )

        val outDoc = XWPFDocument()
        var extractedImageTotal = 0
        var appliedFormatSummary = if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) {
            "Original (${pdfInfo.originalGeometry.summaryBadge()})"
        } else {
            "${safePresetPaper.label} (${marginPreset.label})"
        }

        try {
            if (mode == PdfToWordMode.EDITABLE_TEXT) {
                context.contentResolver.openInputStream(pdfInfo.uri)?.use { stream ->
                    PDDocument.load(stream).use { pdDoc ->
                        val total = targetPages.size
                        var prevGeom: PageGeometrySpec? = null
                        var lastGeom = customGeom

                        targetPages.forEachIndexed { idx, pageNum ->
                            coroutineContext.ensureActive()
                            onProgress(
                                idx + 1,
                                total,
                                "[${pad2(idx + 1)}/${pad2(total)}] Extracting text, images & format from page $pageNum..."
                            )

                            val pdPage = pdDoc.getPage(pageNum - 1)
                            val box = pdPage.cropBox ?: pdPage.mediaBox
                            val rawW = box?.width ?: pdfInfo.firstPageWidthPt.toFloat()
                            val rawH = box?.height ?: pdfInfo.firstPageHeightPt.toFloat()
                            val rot = ((pdPage.rotation % 360) + 360) % 360
                            val pageW = if (rot == 90 || rot == 270) rawH else rawW
                            val pageH = if (rot == 90 || rot == 270) rawW else rawH

                            // Extract text lines + glyph bounds + font sizes
                            val stripper = MarginDetectingTextStripper().apply {
                                startPage = pageNum
                                endPage = pageNum
                            }
                            stripper.getText(pdDoc)
                            val textLines = stripper.collectLines()

                            // Extract all embedded images + positions on this page
                            val imageExtractor = PdfImagePlacementExtractor(pdPage, pageH)
                            runCatching { imageExtractor.processPage(pdPage) }
                            val pageImages = imageExtractor.images
                            extractedImageTotal += pageImages.size

                            // Include both text AND image bounds when detecting original PDF margins
                            val combinedMinX = listOfNotNull(
                                if (stripper.hasText) stripper.minX else null,
                                pageImages.minOfOrNull { it.leftPt }
                            ).minOrNull()
                            val combinedMinY = listOfNotNull(
                                if (stripper.hasText) stripper.minY else null,
                                pageImages.minOfOrNull { it.topPt }
                            ).minOrNull()
                            val combinedMaxX = listOfNotNull(
                                if (stripper.hasText) stripper.maxX else null,
                                pageImages.maxOfOrNull { it.leftPt + it.drawWidthPt }
                            ).maxOrNull()
                            val combinedMaxY = listOfNotNull(
                                if (stripper.hasText) stripper.maxY else null,
                                pageImages.maxOfOrNull { it.topPt + it.drawHeightPt }
                            ).maxOrNull()

                            val pageGeom = if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) {
                                DocumentGeometryMath.inferMarginsFromTextBounds(
                                    pageWidthPt = pageW,
                                    pageHeightPt = pageH,
                                    minX = combinedMinX,
                                    minY = combinedMinY,
                                    maxX = combinedMaxX,
                                    maxY = combinedMaxY,
                                    fallback = pdfInfo.originalGeometry
                                )
                            } else {
                                customGeom
                            }

                            if (idx == 0 && formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) {
                                appliedFormatSummary = "Original (${pageGeom.summaryBadge()})"
                            } else if (idx > 0 && prevGeom != null && formatMode == DocumentPageFormatMode.KEEP_ORIGINAL &&
                                sectionGeometryChanged(prevGeom!!, pageGeom)
                            ) {
                                val secPara = outDoc.createParagraph()
                                val pPr = secPara.ctp.addNewPPr()
                                applySectionGeometry(pPr.addNewSectPr(), prevGeom!!)
                            } else if (idx > 0) {
                                outDoc.createParagraph().isPageBreak = true
                            }

                            prevGeom = pageGeom
                            lastGeom = pageGeom

                            val availW = (pageGeom.widthPt - pageGeom.marginLeftPt - pageGeom.marginRightPt)
                                .toDouble().coerceAtLeast(72.0)
                            val availH = (pageGeom.heightPt - pageGeom.marginTopPt - pageGeom.marginBottomPt)
                                .toDouble().coerceAtLeast(72.0)

                            // Interleave text paragraphs and embedded images in vertical top-to-bottom order
                            val combinedBlocks = buildList<PageFlowBlock> {
                                textLines.forEach { add(TextFlowBlock(it.topYPt, it)) }
                                pageImages.forEach { add(ImageFlowBlock(it.topPt, it)) }
                            }.sortedBy { it.sortY }

                            if (combinedBlocks.isEmpty()) {
                                outDoc.createParagraph().createRun().apply {
                                    fontSize = 11
                                    setText("[Page $pageNum — Empty page]")
                                }
                            } else {
                                combinedBlocks.forEachIndexed { blockIdx, block ->
                                    when (block) {
                                        is TextFlowBlock -> {
                                            val p = outDoc.createParagraph()
                                            val run = p.createRun()
                                            run.fontSize = if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) {
                                                block.line.fontSizePt
                                            } else {
                                                11
                                            }
                                            if (block.line.isBold && formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) {
                                                run.isBold = true
                                            }
                                            run.setText(block.line.text)
                                        }
                                        is ImageFlowBlock -> {
                                            val img = block.img
                                            val fitScale = min(
                                                1.0,
                                                min(
                                                    availW / img.drawWidthPt.toDouble().coerceAtLeast(1.0),
                                                    availH / img.drawHeightPt.toDouble().coerceAtLeast(1.0)
                                                )
                                            )
                                            val finalW = img.drawWidthPt * fitScale
                                            val finalH = img.drawHeightPt * fitScale

                                            val para = outDoc.createParagraph().apply {
                                                val centerX = img.leftPt + img.drawWidthPt / 2f
                                                alignment = if (abs(centerX - pageW / 2f) < pageW * 0.14f) {
                                                    ParagraphAlignment.CENTER
                                                } else {
                                                    ParagraphAlignment.LEFT
                                                }
                                            }
                                            para.createRun().addPicture(
                                                ByteArrayInputStream(img.pngBytes),
                                                XWPFDocument.PICTURE_TYPE_PNG,
                                                "pdf_p${pageNum}_img_${blockIdx}.png",
                                                Units.toEMU(finalW),
                                                Units.toEMU(finalH)
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        val bodySectPr = if (outDoc.document.body.isSetSectPr) {
                            outDoc.document.body.sectPr
                        } else {
                            outDoc.document.body.addNewSectPr()
                        }
                        applySectionGeometry(bodySectPr, lastGeom)
                    }
                } ?: error("Unable to open PDF input stream.")
            } else {
                // Exact Layout Preserved: render each PDF page to high-DPI PNG and embed into Word
                val callerContext = coroutineContext
                SafFileHelper.withSeekablePdfDescriptor(context, pdfInfo.uri) { fd ->
                    PdfRenderer(fd).use { renderer ->
                        val total = targetPages.size
                        var prevGeom: PageGeometrySpec? = null
                        var lastGeom = customGeom

                        targetPages.forEachIndexed { idx, pageNum ->
                            callerContext.ensureActive()
                            onProgress(
                                idx + 1,
                                total,
                                "[${pad2(idx + 1)}/${pad2(total)}] Embedding exact layout page $pageNum @ $renderDpi DPI..."
                            )
                            renderer.openPage(pageNum - 1).use { page ->
                                val scale = min(renderDpi / 72f, min(3200f / page.width, 3200f / page.height))
                                val bmpW = (page.width * scale).roundToInt().coerceAtLeast(1)
                                val bmpH = (page.height * scale).roundToInt().coerceAtLeast(1)
                                val bitmap = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
                                val pngBytes = try {
                                    Canvas(bitmap).drawColor(Color.WHITE)
                                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                                    ByteArrayOutputStream().also { baos ->
                                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
                                    }.toByteArray()
                                } finally {
                                    bitmap.recycle()
                                }

                                val pageGeom = if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) {
                                    PageGeometrySpec(
                                        widthPt = page.width,
                                        heightPt = page.height,
                                        marginTopPt = 0f,
                                        marginRightPt = 0f,
                                        marginBottomPt = 0f,
                                        marginLeftPt = 0f
                                    )
                                } else {
                                    customGeom
                                }

                                if (idx == 0 && formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) {
                                    appliedFormatSummary = "Exact 1:1 (${page.width} × ${page.height} pt • 0 pt border)"
                                } else if (idx > 0 && prevGeom != null && formatMode == DocumentPageFormatMode.KEEP_ORIGINAL &&
                                    sectionGeometryChanged(prevGeom!!, pageGeom)
                                ) {
                                    val secPara = outDoc.createParagraph()
                                    val pPr = secPara.ctp.addNewPPr()
                                    applySectionGeometry(pPr.addNewSectPr(), prevGeom!!)
                                } else if (idx > 0) {
                                    outDoc.createParagraph().isPageBreak = true
                                }

                                prevGeom = pageGeom
                                lastGeom = pageGeom

                                val maxImgWidthPt = (pageGeom.widthPt - pageGeom.marginLeftPt - pageGeom.marginRightPt)
                                    .toDouble().coerceAtLeast(72.0) - if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) 0.5 else 0.0
                                val maxImgHeightPt = (pageGeom.heightPt - pageGeom.marginTopPt - pageGeom.marginBottomPt)
                                    .toDouble().coerceAtLeast(72.0) - if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) 0.5 else 0.0
                                val fitScale = min(maxImgWidthPt / page.width, maxImgHeightPt / page.height)
                                val drawW = page.width * fitScale
                                val drawH = page.height * fitScale

                                val para = outDoc.createParagraph().apply {
                                    alignment = ParagraphAlignment.CENTER
                                    spacingBefore = 0
                                    spacingAfter = 0
                                }
                                para.createRun().addPicture(
                                    ByteArrayInputStream(pngBytes),
                                    XWPFDocument.PICTURE_TYPE_PNG,
                                    "page_$pageNum.png",
                                    Units.toEMU(drawW),
                                    Units.toEMU(drawH)
                                )
                            }
                        }

                        val bodySectPr = if (outDoc.document.body.isSetSectPr) {
                            outDoc.document.body.sectPr
                        } else {
                            outDoc.document.body.addNewSectPr()
                        }
                        applySectionGeometry(bodySectPr, lastGeom)
                    }
                }
            }

            context.contentResolver.openOutputStream(outputUri)?.use { out ->
                outDoc.write(out)
            } ?: error("Unable to open DOCX output stream.")
        } finally {
            outDoc.close()
        }

        val (outName, outSize) = SafFileHelper.queryFileMeta(context, outputUri, "ForgeFolio_Export.docx")
        val mediaSuffix = if (extractedImageTotal > 0) " • $extractedImageTotal embedded image(s)" else ""
        return ConversionResult(
            uri = outputUri,
            displayName = outName,
            mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            summary = "Converted ${targetPages.size} page(s) (${mode.label}) • $appliedFormatSummary$mediaSuffix • ${PageRangeParser.formatBytes(outSize)}."
        )
    }

    private fun extractFirstDocxGeometry(doc: XWPFDocument): PageGeometrySpec {
        val firstParaSect = doc.paragraphs.firstOrNull { it.ctp?.pPr?.isSetSectPr == true }?.ctp?.pPr?.sectPr
        val bodySect = doc.document.body?.takeIf { it.isSetSectPr }?.sectPr
        return parseSectPr(firstParaSect ?: bodySect)
    }

    private fun collectDocxSections(
        doc: XWPFDocument,
        elements: List<IBodyElement>
    ): List<PageGeometrySpec> {
        val list = mutableListOf<PageGeometrySpec>()
        for (el in elements) {
            if (el.elementType == BodyElementType.PARAGRAPH) {
                val p = el as XWPFParagraph
                if (p.ctp?.pPr?.isSetSectPr == true) {
                    list.add(parseSectPr(p.ctp.pPr.sectPr))
                }
            }
        }
        val bodySect = doc.document.body?.takeIf { it.isSetSectPr }?.sectPr
        if (bodySect != null || list.isEmpty()) {
            list.add(parseSectPr(bodySect))
        }
        return list
    }

    private fun parseSectPr(sectPr: CTSectPr?): PageGeometrySpec {
        val pgSz = sectPr?.takeIf { it.isSetPgSz }?.pgSz
        val pgMar = sectPr?.takeIf { it.isSetPgMar }?.pgMar

        val orient = if (pgSz != null && pgSz.isSetOrient) {
            pgSz.orient == STPageOrientation.LANDSCAPE
        } else {
            null
        }

        val wPt = DocumentGeometryMath.parseOoxmlMeasureToPt(
            pgSz?.w,
            pgSz?.takeIf { it.isSetW }?.xgetW()?.stringValue
        )
        val hPt = DocumentGeometryMath.parseOoxmlMeasureToPt(
            pgSz?.h,
            pgSz?.takeIf { it.isSetH }?.xgetH()?.stringValue
        )
        val topPt = DocumentGeometryMath.parseOoxmlMeasureToPt(
            pgMar?.top,
            pgMar?.xgetTop()?.stringValue
        )
        val rightPt = DocumentGeometryMath.parseOoxmlMeasureToPt(
            pgMar?.right,
            pgMar?.xgetRight()?.stringValue
        )
        val bottomPt = DocumentGeometryMath.parseOoxmlMeasureToPt(
            pgMar?.bottom,
            pgMar?.xgetBottom()?.stringValue
        )
        val leftPt = DocumentGeometryMath.parseOoxmlMeasureToPt(
            pgMar?.left,
            pgMar?.xgetLeft()?.stringValue
        )

        return DocumentGeometryMath.resolveDocxSectionGeometryFromPts(
            rawWidthPt = wPt,
            rawHeightPt = hPt,
            isLandscape = orient,
            marginTopPt = topPt,
            marginRightPt = rightPt,
            marginBottomPt = bottomPt,
            marginLeftPt = leftPt
        )
    }

    private fun sectionGeometryChanged(a: PageGeometrySpec, b: PageGeometrySpec): Boolean {
        return a.widthPt != b.widthPt ||
            a.heightPt != b.heightPt ||
            abs(a.marginLeftPt - b.marginLeftPt) > 2f ||
            abs(a.marginTopPt - b.marginTopPt) > 2f ||
            abs(a.marginRightPt - b.marginRightPt) > 2f ||
            abs(a.marginBottomPt - b.marginBottomPt) > 2f
    }

    private fun applySectionGeometry(sectPr: CTSectPr, geom: PageGeometrySpec) {
        val pgSz = if (sectPr.isSetPgSz) sectPr.pgSz else sectPr.addNewPgSz()
        pgSz.w = BigInteger.valueOf(DocumentGeometryMath.ptToTwips(geom.widthPt.toFloat()).coerceAtLeast(1440L))
        pgSz.h = BigInteger.valueOf(DocumentGeometryMath.ptToTwips(geom.heightPt.toFloat()).coerceAtLeast(1440L))
        pgSz.orient = if (geom.widthPt > geom.heightPt) {
            STPageOrientation.LANDSCAPE
        } else {
            STPageOrientation.PORTRAIT
        }

        val pgMar = if (sectPr.isSetPgMar) sectPr.pgMar else sectPr.addNewPgMar()
        pgMar.top = BigInteger.valueOf(DocumentGeometryMath.ptToTwips(geom.marginTopPt))
        pgMar.right = BigInteger.valueOf(DocumentGeometryMath.ptToTwips(geom.marginRightPt))
        pgMar.bottom = BigInteger.valueOf(DocumentGeometryMath.ptToTwips(geom.marginBottomPt))
        pgMar.left = BigInteger.valueOf(DocumentGeometryMath.ptToTwips(geom.marginLeftPt))
        val hdrFtrTwips = if (geom.marginTopPt < 18f) 0L else 360L
        pgMar.header = BigInteger.valueOf(hdrFtrTwips)
        pgMar.footer = BigInteger.valueOf(hdrFtrTwips)
    }

    private data class ExtractedTextLine(
        val topYPt: Float,
        val fontSizePt: Int,
        val isBold: Boolean,
        val text: String
    )

    private data class ExtractedPdfImage(
        val leftPt: Float,
        val topPt: Float,
        val drawWidthPt: Float,
        val drawHeightPt: Float,
        val pngBytes: ByteArray
    )

    private sealed class PageFlowBlock(val sortY: Float)
    private data class TextFlowBlock(val y: Float, val line: ExtractedTextLine) : PageFlowBlock(y)
    private data class ImageFlowBlock(val y: Float, val img: ExtractedPdfImage) : PageFlowBlock(y)

    private class MarginDetectingTextStripper : PDFTextStripper() {
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = Float.MIN_VALUE
        var maxY = Float.MIN_VALUE
        var hasText = false

        private val capturedLines = mutableListOf<ExtractedTextLine>()
        private val currentLineBuffer = StringBuilder()
        private var currentLineTopY = Float.MAX_VALUE
        private val currentLineFontSizes = mutableListOf<Int>()
        private var boldChars = 0
        private var totalChars = 0

        override fun writeString(text: String?, textPositions: MutableList<TextPosition>?) {
            super.writeString(text, textPositions)
            if (text != null) {
                currentLineBuffer.append(text)
            }
            if (textPositions == null) return
            for (tp in textPositions) {
                if (tp.unicode.isNullOrBlank()) continue
                val x = tp.xDirAdj
                val y = tp.yDirAdj
                val w = tp.widthDirAdj
                val h = tp.heightDir
                minX = minOf(minX, x)
                minY = minOf(minY, y - h)
                maxX = maxOf(maxX, x + w)
                maxY = maxOf(maxY, y)
                currentLineTopY = minOf(currentLineTopY, y - h)
                val pt = tp.fontSizeInPt.roundToInt()
                if (pt in 6..48) currentLineFontSizes.add(pt)
                totalChars++
                val fontName = tp.font?.name.orEmpty()
                if (fontName.contains("Bold", ignoreCase = true) || fontName.contains("Black", ignoreCase = true)) {
                    boldChars++
                }
                hasText = true
            }
        }

        override fun writeLineSeparator() {
            super.writeLineSeparator()
            flushCurrentLine()
        }

        override fun endPage(page: PDPage?) {
            flushCurrentLine()
            super.endPage(page)
        }

        private fun flushCurrentLine() {
            val txt = currentLineBuffer.toString().trimEnd('\r', '\n')
            if (txt.isNotEmpty() || capturedLines.isNotEmpty()) {
                val topY = if (currentLineTopY == Float.MAX_VALUE) {
                    capturedLines.lastOrNull()?.let { it.topYPt + 14f } ?: 72f
                } else {
                    currentLineTopY
                }
                val modeSize = currentLineFontSizes.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: 11
                val mostlyBold = totalChars > 0 && boldChars * 2 >= totalChars
                capturedLines.add(ExtractedTextLine(topY, modeSize, mostlyBold, txt))
            }
            currentLineBuffer.setLength(0)
            currentLineTopY = Float.MAX_VALUE
            currentLineFontSizes.clear()
            boldChars = 0
            totalChars = 0
        }

        fun collectLines(): List<ExtractedTextLine> {
            if (currentLineBuffer.isNotEmpty()) flushCurrentLine()
            return capturedLines.toList()
        }
    }

    /**
     * Walks PDF page content stream (and nested Form XObjects) to capture drawn PDImages
     * together with their CTM-transformed size and top-down page coordinates.
     */
    private inner class PdfImagePlacementExtractor(
        pdPage: PDPage,
        private val pageHeightPt: Float
    ) : PDFGraphicsStreamEngine(pdPage) {

        val images = mutableListOf<ExtractedPdfImage>()

        override fun drawImage(pdImage: PDImage?) {
            if (pdImage == null || images.size >= 40) return
            val ctm = graphicsState?.currentTransformationMatrix ?: return
            val drawW = abs(ctm.scalingFactorX).takeIf { it > 4f } ?: pdImage.width.toFloat().coerceAtLeast(16f)
            val drawH = abs(ctm.scalingFactorY).takeIf { it > 4f } ?: pdImage.height.toFloat().coerceAtLeast(16f)
            val leftPt = ctm.translateX.coerceAtLeast(0f)
            val bottomPt = ctm.translateY
            val topPt = (pageHeightPt - bottomPt - drawH).coerceIn(0f, pageHeightPt)

            val rawBmp = runCatching { pdImage.image }.getOrNull() ?: return
            val pngBytes = try {
                val scaledBmp = downscaleBitmapIfLarge(rawBmp, 1800)
                try {
                    ByteArrayOutputStream().also { baos ->
                        scaledBmp.compress(Bitmap.CompressFormat.PNG, 95, baos)
                    }.toByteArray()
                } finally {
                    if (scaledBmp !== rawBmp) scaledBmp.recycle()
                }
            } finally {
                rawBmp.recycle()
            }

            images.add(
                ExtractedPdfImage(
                    leftPt = leftPt,
                    topPt = topPt,
                    drawWidthPt = drawW,
                    drawHeightPt = drawH,
                    pngBytes = pngBytes
                )
            )
        }

        override fun appendRectangle(p0: PointF?, p1: PointF?, p2: PointF?, p3: PointF?) = Unit
        override fun clip(windingRule: Path.FillType?) = Unit
        override fun moveTo(x: Float, y: Float) = Unit
        override fun lineTo(x: Float, y: Float) = Unit
        override fun curveTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) = Unit
        override fun getCurrentPoint(): PointF = PointF(0f, 0f)
        override fun closePath() = Unit
        override fun endPath() = Unit
        override fun strokePath() = Unit
        override fun fillPath(windingRule: Path.FillType?) = Unit
        override fun fillAndStrokePath(windingRule: Path.FillType?) = Unit
        override fun shadingFill(shadingName: COSName?) = Unit
    }

    private fun decodeBoundsOnly(bytes: ByteArray): Pair<Int, Int>? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        return if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
    }

    private fun decodeSampledBytes(bytes: ByteArray, maxDim: Int): Bitmap? {
        val bounds = decodeBoundsOnly(bytes) ?: return null
        var sample = 1
        while (bounds.first / sample > maxDim || bounds.second / sample > maxDim) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun downscaleBitmapIfLarge(source: Bitmap, maxDim: Int): Bitmap {
        val maxSide = max(source.width, source.height)
        if (maxSide <= maxDim) return source
        val scale = maxDim.toFloat() / maxSide.toFloat()
        val w = (source.width * scale).roundToInt().coerceAtLeast(1)
        val h = (source.height * scale).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, w, h, true)
    }

    private fun buildParagraphSpannable(
        paragraph: XWPFParagraph,
        defaultBodySizePt: Int
    ): SpannableStringBuilder {
        val builder = SpannableStringBuilder()
        val styleName = paragraph.style.orEmpty()
        val defaultSizePt = when {
            styleName.contains("Title", ignoreCase = true) -> 22
            styleName.contains("Heading1", ignoreCase = true) || styleName == "1" -> 18
            styleName.contains("Heading2", ignoreCase = true) || styleName == "2" -> 15
            styleName.contains("Heading3", ignoreCase = true) || styleName == "3" -> 13
            else -> defaultBodySizePt
        }
        val headingBold = defaultSizePt > defaultBodySizePt

        for (run in paragraph.runs) {
            val text = run.text() ?: continue
            if (text.isEmpty()) continue
            val start = builder.length
            builder.append(text)
            val end = builder.length

            val sizePt = run.fontSizeAsDouble?.roundToInt()?.takeIf { it in 6..72 } ?: defaultSizePt
            builder.setSpan(
                AbsoluteSizeSpan(sizePt, true),
                start,
                end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            val bold = run.isBold || headingBold
            val italic = run.isItalic
            val style = when {
                bold && italic -> Typeface.BOLD_ITALIC
                bold -> Typeface.BOLD
                italic -> Typeface.ITALIC
                else -> Typeface.NORMAL
            }
            if (style != Typeface.NORMAL) {
                builder.setSpan(
                    StyleSpan(style),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        return builder
    }

    private fun pad2(v: Int): String = String.format("%02d", v)
}
