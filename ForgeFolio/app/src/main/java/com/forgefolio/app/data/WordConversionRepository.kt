package com.forgefolio.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlinx.coroutines.ensureActive
import org.apache.poi.util.Units
import org.apache.poi.xwpf.usermodel.BodyElementType
import org.apache.poi.xwpf.usermodel.IBodyElement
import org.apache.poi.xwpf.usermodel.ParagraphAlignment
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.apache.poi.xwpf.usermodel.XWPFParagraph
import org.apache.poi.xwpf.usermodel.XWPFTable
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STPageOrientation
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import kotlin.coroutines.coroutineContext
import kotlin.math.min
import kotlin.math.roundToInt

class WordConversionRepository(private val context: Context) {

    fun inspectDocx(uri: Uri): DocxDocumentInfo {
        val (name, size) = SafFileHelper.queryFileMeta(context, uri, "document.docx")
        var paraCount = 0
        var tableCount = 0
        var geometry = PageGeometrySpec()
        context.contentResolver.openInputStream(uri)?.use { stream ->
            XWPFDocument(stream).use { doc ->
                paraCount = doc.paragraphs.size
                tableCount = doc.tables.size
                geometry = extractFirstDocxGeometry(doc)
            }
        } ?: error("Unable to open Word (.docx) file.")

        return DocxDocumentInfo(
            uri = uri,
            displayName = name,
            sizeBytes = size,
            paragraphCount = paraCount,
            tableCount = tableCount,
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

                    fun contentWidth() = (activeGeom.widthPt - activeGeom.marginLeftPt - activeGeom.marginRightPt)
                        .toInt().coerceAtLeast(72)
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

                                if (spannable.isNotEmpty()) {
                                    cursorY += extraBefore
                                    val paraContentW = (cW - leftIndent.toInt()).coerceAtLeast(48)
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
                                    cursorY += extraAfter
                                } else {
                                    cursorY += 10f
                                    if (cursorY > bottomLimit()) startNewPage()
                                }

                                // If this paragraph ended a .docx section, advance to the next section's original geometry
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
                                    val cellLayouts = cells.map { cell ->
                                        val txt = cell.text ?: ""
                                        StaticLayout.Builder.obtain(
                                            txt,
                                            0,
                                            txt.length,
                                            basePaint,
                                            (colW - cellPadding * 2).toInt().coerceAtLeast(16)
                                        ).build()
                                    }
                                    val rowHeight = (cellLayouts.maxOfOrNull { it.height } ?: 14) + cellPadding * 2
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
        return ConversionResult(
            uri = outputUri,
            displayName = outName,
            mimeType = "application/pdf",
            summary = "Rendered $pageIndex PDF page(s) • $geometryLabel • ${PageRangeParser.formatBytes(outSize)}."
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
                                "[${pad2(idx + 1)}/${pad2(total)}] Extracting text & margins from page $pageNum..."
                            )

                            val pdPage = pdDoc.getPage(pageNum - 1)
                            val box = pdPage.cropBox ?: pdPage.mediaBox
                            val rawW = box?.width ?: pdfInfo.firstPageWidthPt.toFloat()
                            val rawH = box?.height ?: pdfInfo.firstPageHeightPt.toFloat()
                            val rot = ((pdPage.rotation % 360) + 360) % 360
                            val pageW = if (rot == 90 || rot == 270) rawH else rawW
                            val pageH = if (rot == 90 || rot == 270) rawW else rawH

                            val stripper = MarginDetectingTextStripper().apply {
                                startPage = pageNum
                                endPage = pageNum
                            }
                            val rawText = stripper.getText(pdDoc).orEmpty()

                            val pageGeom = if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) {
                                DocumentGeometryMath.inferMarginsFromTextBounds(
                                    pageWidthPt = pageW,
                                    pageHeightPt = pageH,
                                    minX = if (stripper.hasText) stripper.minX else null,
                                    minY = if (stripper.hasText) stripper.minY else null,
                                    maxX = if (stripper.hasText) stripper.maxX else null,
                                    maxY = if (stripper.hasText) stripper.maxY else null,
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

                            val bodyFontSize = if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) {
                                stripper.detectedFontSizePt()
                            } else {
                                11
                            }

                            val lines = rawText.replace("\r\n", "\n").split("\n")
                            if (lines.all { it.isBlank() }) {
                                outDoc.createParagraph().createRun().apply {
                                    fontSize = bodyFontSize
                                    setText("[Page $pageNum — No extractable text]")
                                }
                            } else {
                                for (line in lines) {
                                    val p = outDoc.createParagraph()
                                    val run = p.createRun()
                                    run.fontSize = bodyFontSize
                                    run.setText(line)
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
                                val run = para.createRun()
                                run.addPicture(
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
        return ConversionResult(
            uri = outputUri,
            displayName = outName,
            mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            summary = "Converted ${targetPages.size} page(s) (${mode.label}) • $appliedFormatSummary • ${PageRangeParser.formatBytes(outSize)}."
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
            kotlin.math.abs(a.marginLeftPt - b.marginLeftPt) > 2f ||
            kotlin.math.abs(a.marginTopPt - b.marginTopPt) > 2f ||
            kotlin.math.abs(a.marginRightPt - b.marginRightPt) > 2f ||
            kotlin.math.abs(a.marginBottomPt - b.marginBottomPt) > 2f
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

    private class MarginDetectingTextStripper : PDFTextStripper() {
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = Float.MIN_VALUE
        var maxY = Float.MIN_VALUE
        var hasText = false
        private val fontSizes = mutableListOf<Int>()

        override fun writeString(text: String?, textPositions: MutableList<TextPosition>?) {
            super.writeString(text, textPositions)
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
                val pt = tp.fontSizeInPt.roundToInt()
                if (pt in 6..48) fontSizes.add(pt)
                hasText = true
            }
        }

        fun detectedFontSizePt(): Int {
            if (fontSizes.isEmpty()) return 11
            return fontSizes.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: 11
        }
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
