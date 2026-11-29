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
import com.forgefolio.app.model.DocxFastScanner
import com.forgefolio.app.model.MarginPreset
import com.forgefolio.app.model.PageGeometrySpec
import com.forgefolio.app.model.PageOrientation
import com.forgefolio.app.model.PageRangeParser
import com.forgefolio.app.model.PaperSizePreset
import com.forgefolio.app.model.PdfDocumentInfo
import com.forgefolio.app.model.PdfToWordMode
import com.tom_roush.pdfbox.contentstream.PDFGraphicsStreamEngine
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImage
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.apache.poi.openxml4j.opc.OPCPackage
import org.apache.poi.openxml4j.opc.PackageAccess
import org.apache.poi.util.Units
import org.apache.poi.xwpf.usermodel.BodyElementType
import org.apache.poi.xwpf.usermodel.IBodyElement
import org.apache.poi.xwpf.usermodel.ParagraphAlignment
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.apache.poi.xwpf.usermodel.XWPFParagraph
import org.apache.poi.xwpf.usermodel.XWPFPictureData
import org.apache.poi.xwpf.usermodel.XWPFSDT
import org.apache.poi.xwpf.usermodel.XWPFTable
import org.apache.xmlbeans.XmlCursor
import org.apache.xmlbeans.XmlObject
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STBrType
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STPageOrientation
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.math.BigInteger
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.namespace.QName
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class WordConversionRepository(private val context: Context) {

    fun inspectDocx(uri: Uri): DocxDocumentInfo {
        val (name, size) = SafFileHelper.queryFileMeta(context, uri, "document.docx")
        val fastScan = context.contentResolver.openInputStream(uri)?.use { stream ->
            DocxFastScanner.scan(BufferedInputStream(stream, 65536))
        } ?: error("Unable to open Word (.docx) file.")

        val resolved = fastScan ?: context.contentResolver.openInputStream(uri)?.use { fallbackStream ->
            XWPFDocument(fallbackStream).use { doc ->
                com.forgefolio.app.model.DocxScanSummary(
                    paragraphCount = doc.paragraphs.size,
                    tableCount = doc.tables.size,
                    imageCount = doc.allPictures.size,
                    geometry = extractFirstDocxGeometry(doc)
                )
            }
        } ?: error("Unable to open Word (.docx) file.")

        return DocxDocumentInfo(
            uri = uri,
            displayName = name,
            sizeBytes = size,
            paragraphCount = resolved.paragraphCount,
            tableCount = resolved.tableCount,
            imageCount = resolved.imageCount,
            originalGeometry = resolved.geometry
        )
    }

    /**
     * For large DOCX archives (>= 1.5 MB), copies entries to a STORE-mode temp zip without
     * `word/fonts/` obfuscated font blobs and opens via random-access `OPCPackage`.
     * Cuts heap pressure dramatically and skips ~25+ MB of unused `.odttf` fonts.
     */
    private inline fun <T> withOptimizedDocx(
        uri: Uri,
        sizeBytes: Long,
        onOpen: (XWPFDocument) -> T
    ): T {
        var tempZip: File? = null
        try {
            if (sizeBytes >= 1_500_000L) {
                val candidate = File.createTempFile("ff_docx_", ".zip", context.cacheDir)
                var prepared = false
                try {
                    context.contentResolver.openInputStream(uri)?.use { rawIn ->
                        ZipInputStream(BufferedInputStream(rawIn, 65536)).use { zis ->
                            ZipOutputStream(BufferedOutputStream(FileOutputStream(candidate), 65536)).use { zos ->
                                zos.setLevel(0)
                                val buffer = ByteArray(32768)
                                while (true) {
                                    val entry = zis.nextEntry ?: break
                                    val entryName = entry.name
                                    if (!entryName.startsWith("word/fonts/", ignoreCase = true)) {
                                        val outEntry = ZipEntry(entryName)
                                        zos.putNextEntry(outEntry)
                                        if (!entry.isDirectory) {
                                            while (true) {
                                                val read = zis.read(buffer)
                                                if (read <= 0) break
                                                zos.write(buffer, 0, read)
                                            }
                                        }
                                        zos.closeEntry()
                                    }
                                    zis.closeEntry()
                                }
                            }
                        }
                    } ?: error("Unable to open Word (.docx) file.")
                    prepared = true
                } catch (_: Exception) {
                    candidate.delete()
                }
                if (prepared) {
                    tempZip = candidate
                    val pkg = runCatching { OPCPackage.open(candidate, PackageAccess.READ) }.getOrNull()
                    if (pkg != null) {
                        return pkg.use { openPkg ->
                            XWPFDocument(openPkg).use { doc ->
                                onOpen(doc)
                            }
                        }
                    }
                }
            }
            return context.contentResolver.openInputStream(uri)?.use { input ->
                XWPFDocument(BufferedInputStream(input, 65536)).use { xwpf ->
                    onOpen(xwpf)
                }
            } ?: error("Unable to open Word (.docx) file.")
        } finally {
            tempZip?.delete()
        }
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
        val decodeExecutor = Executors.newFixedThreadPool(
            Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        )

        try {
            onProgress(0, 1, "Unpacking document structure...")
            withOptimizedDocx(docxInfo.uri, docxInfo.sizeBytes) { xwpf ->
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

                    @Suppress("DEPRECATION")
                    val docDefaultFontPt = runCatching {
                        xwpf.styles?.defaultRunStyle?.fontSize?.takeIf { it in 6..72 }
                    }.getOrNull() ?: 11

                    val drawnPictureParts = mutableSetOf<String>()
                    val pictureBytesCache = HashMap<String, ByteArray>()
                    val pictureBoundsCache = HashMap<String, CachedImageBounds>()
                    val hasAnyDocxPictures = xwpf.allPictures.isNotEmpty()
                    fun getCachedPictureBytes(pData: XWPFPictureData): Pair<String, ByteArray>? {
                        val key = pData.packagePart?.partName?.name
                        if (key != null) {
                            val existing = pictureBytesCache[key]
                            if (existing != null) return key to existing
                        }
                        val bytes = pData.data ?: return null
                        val finalKey = key ?: "pic_${bytes.contentHashCode()}"
                        pictureBytesCache[finalKey] = bytes
                        return finalKey to bytes
                    }
                    fun getCachedPictureBounds(key: String, bytes: ByteArray): CachedImageBounds? {
                        return pictureBoundsCache[key] ?: decodeBoundsOnly(bytes)?.also {
                            pictureBoundsCache[key] = it
                        }
                    }
                    val headerText = xwpf.headerList
                        .mapNotNull { it.text?.trim()?.takeIf { t -> t.isNotEmpty() } }
                        .joinToString(" • ")
                    val footerText = xwpf.footerList
                        .mapNotNull { it.text?.trim()?.takeIf { t -> t.isNotEmpty() } }
                        .joinToString(" • ")

                    val headerFooterPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.parseColor("#52525B")
                        textSize = 9f
                        typeface = Typeface.SERIF
                    }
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

                    fun drawHeaderFooterOnPage(canvas: Canvas) {
                        val cw = contentWidth()
                        if (headerText.isNotEmpty() && activeGeom.marginTopPt >= 16f) {
                            val hl = StaticLayout.Builder.obtain(
                                headerText, 0, headerText.length, headerFooterPaint, cw
                            ).setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
                            canvas.save()
                            val hy = (activeGeom.marginTopPt - hl.height - 4f).coerceAtLeast(6f)
                            canvas.translate(activeGeom.marginLeftPt, hy)
                            canvas.clipRect(0f, 0f, cw.toFloat(), (activeGeom.marginTopPt - 4f).coerceAtLeast(10f))
                            hl.draw(canvas)
                            canvas.restore()
                        }
                        if (footerText.isNotEmpty() && activeGeom.marginBottomPt >= 16f) {
                            val fl = StaticLayout.Builder.obtain(
                                footerText, 0, footerText.length, headerFooterPaint, cw
                            ).setAlignment(Layout.Alignment.ALIGN_CENTER).build()
                            canvas.save()
                            val fy = (activeGeom.heightPt - activeGeom.marginBottomPt + 4f)
                                .coerceAtMost(activeGeom.heightPt - fl.height.toFloat() - 4f)
                                .coerceAtLeast(activeGeom.heightPt - activeGeom.marginBottomPt)
                            canvas.translate(activeGeom.marginLeftPt, fy)
                            canvas.clipRect(0f, 0f, cw.toFloat(), (activeGeom.marginBottomPt - 4f).coerceAtLeast(10f))
                            fl.draw(canvas)
                            canvas.restore()
                        }
                    }

                    pageIndex = 1
                    var currentPage = pdfDoc.startPage(
                        PdfDocument.PageInfo.Builder(activeGeom.widthPt, activeGeom.heightPt, pageIndex).create()
                    )
                    var canvas = currentPage.canvas
                    canvas.drawColor(Color.WHITE)
                    drawHeaderFooterOnPage(canvas)
                    var cursorY = activeGeom.marginTopPt

                    fun startNewPage(nextGeom: PageGeometrySpec = activeGeom) {
                        pdfDoc.finishPage(currentPage)
                        activeGeom = nextGeom
                        pageIndex++
                        currentPage = pdfDoc.startPage(
                            PdfDocument.PageInfo.Builder(activeGeom.widthPt, activeGeom.heightPt, pageIndex).create()
                        )
                        canvas = currentPage.canvas
                        canvas.drawColor(Color.WHITE)
                        drawHeaderFooterOnPage(canvas)
                        cursorY = activeGeom.marginTopPt
                    }

                    data class PictureRenderSpec(
                        val data: ByteArray,
                        val partKey: String,
                        val widthPtHint: Float?,
                        val heightPtHint: Float?
                    )

                    fun paragraphHasComplexXml(para: XWPFParagraph): Boolean {
                        if (para.runs.any { (it.ctr?.sizeOfDrawingArray() ?: 0) > 0 || (it.ctr?.sizeOfPictArray() ?: 0) > 0 }) {
                            return true
                        }
                        val children = para.ctp?.domNode?.childNodes ?: return false
                        for (i in 0 until children.length) {
                            val local = children.item(i)?.localName ?: continue
                            if (local != "pPr" && local != "r" && local != "bookmarkStart" &&
                                local != "bookmarkEnd" && local != "proofErr"
                            ) {
                                return true
                            }
                        }
                        return false
                    }

                    fun collectParagraphPictures(para: XWPFParagraph, hasComplexXml: Boolean): List<PictureRenderSpec> {
                        if (!hasAnyDocxPictures) return emptyList()
                        val collected = mutableListOf<PictureRenderSpec>()
                        val seenInPara = mutableSetOf<String>()

                        para.runs.forEach { run ->
                            if ((run.ctr?.sizeOfDrawingArray() ?: 0) == 0 && (run.ctr?.sizeOfPictArray() ?: 0) == 0) {
                                return@forEach
                            }
                            run.embeddedPictures.forEach { pic ->
                                val pData = pic.pictureData ?: return@forEach
                                val (key, bytes) = getCachedPictureBytes(pData) ?: return@forEach
                                val ext = runCatching { pic.ctPicture?.spPr?.xfrm?.ext }.getOrNull()
                                val wPt = ext?.cx?.takeIf { it > 0L }?.let { Units.toPoints(it).toFloat() }
                                val hPt = ext?.cy?.takeIf { it > 0L }?.let { Units.toPoints(it).toFloat() }
                                collected.add(PictureRenderSpec(bytes, key, wPt, hPt))
                                seenInPara.add(key)
                            }
                        }

                        // Only scan XML relationships when complex drawing/VML/AlternateContent nodes exist
                        if (hasComplexXml) {
                            val xmlIds = extractXmlRelationshipIds(para.ctp)
                            for (rId in xmlIds) {
                                val pData = xwpf.getPictureDataByID(rId) ?: continue
                                val (key, bytes) = getCachedPictureBytes(pData) ?: continue
                                if (key !in seenInPara) {
                                    collected.add(PictureRenderSpec(bytes, key, null, null))
                                    seenInPara.add(key)
                                }
                            }
                        }
                        return collected
                    }

                    fun drawPictureSpecs(
                        specs: List<PictureRenderSpec>,
                        xStartPt: Float,
                        availWidthPt: Float,
                        align: ParagraphAlignment
                    ) {
                        if (specs.isEmpty()) return
                        val prefetched = if (specs.size > 1) {
                            ArrayList<CompletableFuture<Bitmap?>>(specs.size).apply {
                                val initialLimit = min(6, specs.size)
                                for (k in 0 until initialLimit) {
                                    val s = specs[k]
                                    val bounds = getCachedPictureBounds(s.partKey, s.data)
                                    add(
                                        CompletableFuture.supplyAsync(
                                            { decodeSampledBytes(s.data, 1200, bounds) },
                                            decodeExecutor
                                        )
                                    )
                                }
                            }
                        } else {
                            null
                        }
                        var nextPrefetchIdx = min(6, specs.size)
                        for (idx in specs.indices) {
                            val spec = specs[idx]
                            val bmp = if (prefetched != null) {
                                while (nextPrefetchIdx < specs.size && nextPrefetchIdx - idx < 6) {
                                    val upcoming = specs[nextPrefetchIdx]
                                    val bounds = getCachedPictureBounds(upcoming.partKey, upcoming.data)
                                    prefetched.add(
                                        CompletableFuture.supplyAsync(
                                            { decodeSampledBytes(upcoming.data, 1200, bounds) },
                                            decodeExecutor
                                        )
                                    )
                                    nextPrefetchIdx++
                                }
                                prefetched[idx].get()
                            } else {
                                val bounds = getCachedPictureBounds(spec.partKey, spec.data)
                                decodeSampledBytes(spec.data, 1200, bounds)
                            } ?: continue
                            try {
                                val origWPt = spec.widthPtHint ?: bmp.width.toFloat()
                                val origHPt = spec.heightPtHint ?: bmp.height.toFloat()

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
                                drawnPictureParts.add(spec.partKey)
                                embeddedPictureCount++
                            } finally {
                                bmp.recycle()
                            }
                        }
                    }

                    val listCounters = mutableMapOf<String, Int>()
                    var currentSectionIdx = 0

                    fun renderParagraph(para: XWPFParagraph, isLastElement: Boolean) {
                        val spannable = buildParagraphSpannable(para, docDefaultFontPt, listCounters)
                        val isComplex = paragraphHasComplexXml(para)
                        val pictures = collectParagraphPictures(para, isComplex)
                        val textBoxStrings = if (isComplex) extractTextBoxParagraphs(para.ctp) else emptyList()
                        val hasManualPageBreak = para.runs.any { run ->
                            run.ctr?.brList?.any { it.type == STBrType.PAGE } == true
                        }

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
                                spannable, 0, spannable.length, basePaint, paraContentW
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
                            cursorY += if (pictures.isNotEmpty() || textBoxStrings.isNotEmpty()) 4f else extraAfter
                        } else if (pictures.isEmpty() && textBoxStrings.isEmpty()) {
                            cursorY += 10f
                            if (cursorY > bottomLimit()) startNewPage()
                        }

                        if (textBoxStrings.isNotEmpty()) {
                            for (tbText in textBoxStrings) {
                                val tbLayout = StaticLayout.Builder.obtain(
                                    tbText, 0, tbText.length, basePaint, paraContentW
                                ).setLineSpacing(2f, 1.15f).setIncludePad(false).build()
                                for (line in 0 until tbLayout.lineCount) {
                                    val lt = tbLayout.getLineTop(line)
                                    val lb = tbLayout.getLineBottom(line)
                                    val lh = (lb - lt).toFloat()
                                    if (cursorY + lh > bottomLimit()) startNewPage()
                                    canvas.save()
                                    canvas.translate(activeGeom.marginLeftPt + leftIndent, cursorY - lt)
                                    canvas.clipRect(0, lt, paraContentW, lb)
                                    tbLayout.draw(canvas)
                                    canvas.restore()
                                    cursorY += lh
                                }
                                cursorY += 4f
                            }
                        }

                        if (pictures.isNotEmpty()) {
                            if (spannable.isEmpty() && textBoxStrings.isEmpty()) cursorY += extraBefore
                            drawPictureSpecs(
                                specs = pictures,
                                xStartPt = activeGeom.marginLeftPt + leftIndent,
                                availWidthPt = paraContentW.toFloat(),
                                align = para.alignment
                            )
                            cursorY += extraAfter
                        }

                        val paraHasSectPr = para.ctp?.pPr?.isSetSectPr == true
                        if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL && paraHasSectPr && !isLastElement) {
                            currentSectionIdx++
                            val nextGeom = sectionList.getOrNull(currentSectionIdx) ?: activeGeom
                            startNewPage(nextGeom)
                        } else if (hasManualPageBreak && !isLastElement) {
                            startNewPage()
                        }
                    }

                    fun renderTable(table: XWPFTable) {
                        val cW = contentWidth()
                        for (row in table.rows) {
                            val cells = row.tableCells
                            if (cells.isEmpty()) continue
                            val colW = (cW / cells.size).coerceAtLeast(36)
                            val cellPadding = 6f
                            val innerCellW = (colW - cellPadding * 2).coerceAtLeast(16f)

                            val cellLayouts = cells.map { cell ->
                                val txt = cell.textRecursively?.ifBlank { cell.text.orEmpty() } ?: cell.text.orEmpty()
                                StaticLayout.Builder.obtain(
                                    txt, 0, txt.length, basePaint, innerCellW.toInt().coerceAtLeast(16)
                                ).build()
                            }
                            val cellPicturesList = cells.map { cell ->
                                cell.paragraphs.flatMap { p -> collectParagraphPictures(p, paragraphHasComplexXml(p)) }
                            }
                            val cellImgHeights = cellPicturesList.map { pics ->
                                var sumH = 0f
                                for (spec in pics) {
                                    val bounds = getCachedPictureBounds(spec.partKey, spec.data) ?: continue
                                    val origW = spec.widthPtHint ?: bounds.width.toFloat()
                                    val origH = spec.heightPtHint ?: bounds.height.toFloat()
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

                            if (cursorY + rowHeight > bottomLimit() && cursorY > activeGeom.marginTopPt + 4f) {
                                startNewPage()
                            }
                            cells.forEachIndexed { colIdx, _ ->
                                val cellLeft = activeGeom.marginLeftPt + colIdx * colW
                                canvas.drawRect(
                                    cellLeft, cursorY, cellLeft + colW, cursorY + rowHeight, borderPaint
                                )
                                canvas.save()
                                canvas.translate(cellLeft + cellPadding, cursorY + cellPadding)
                                cellLayouts[colIdx].draw(canvas)
                                canvas.restore()

                                val pics = cellPicturesList[colIdx]
                                if (pics.isNotEmpty()) {
                                    val txtH = cellLayouts[colIdx].height.toFloat()
                                    var imgY = cursorY + cellPadding + if (txtH > 0f) txtH + 4f else 0f
                                    for (spec in pics) {
                                        val bmp = decodeSampledBytes(spec.data, 640) ?: continue
                                        try {
                                            val origW = spec.widthPtHint ?: bmp.width.toFloat()
                                            val origH = spec.heightPtHint ?: bmp.height.toFloat()
                                            val s = min(1f, innerCellW / origW.coerceAtLeast(1f))
                                            val dw = origW * s
                                            val dh = origH * s
                                            val dx = cellLeft + cellPadding + (innerCellW - dw) / 2f
                                            canvas.drawBitmap(bmp, null, RectF(dx, imgY, dx + dw, imgY + dh), bitmapPaint)
                                            imgY += dh + 4f
                                            drawnPictureParts.add(spec.partKey)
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

                    fun renderBodyElements(list: List<IBodyElement>) {
                        list.forEachIndexed { idx, element ->
                            when (element.elementType) {
                                BodyElementType.PARAGRAPH -> renderParagraph(
                                    element as XWPFParagraph,
                                    isLastElement = (list === elements && idx == list.lastIndex)
                                )
                                BodyElementType.TABLE -> renderTable(element as XWPFTable)
                                BodyElementType.CONTENTCONTROL -> {
                                    val sdt = element as XWPFSDT
                                    val sdtText = sdt.content?.text.orEmpty()
                                    if (sdtText.isNotBlank()) {
                                        val l = StaticLayout.Builder.obtain(
                                            sdtText, 0, sdtText.length, basePaint, contentWidth()
                                        ).setLineSpacing(2f, 1.15f).setIncludePad(false).build()
                                        for (line in 0 until l.lineCount) {
                                            val lt = l.getLineTop(line)
                                            val lb = l.getLineBottom(line)
                                            val lh = (lb - lt).toFloat()
                                            if (cursorY + lh > bottomLimit()) startNewPage()
                                            canvas.save()
                                            canvas.translate(activeGeom.marginLeftPt, cursorY - lt)
                                            canvas.clipRect(0, lt, contentWidth(), lb)
                                            l.draw(canvas)
                                            canvas.restore()
                                            cursorY += lh
                                        }
                                        cursorY += 6f
                                    }
                                }
                                else -> Unit
                            }
                        }
                    }

                    val total = elements.size.coerceAtLeast(1)
                    val progressStride = when {
                        total > 600 -> 25
                        total > 150 -> 10
                        else -> 1
                    }
                    elements.forEachIndexed { idx, element ->
                        coroutineContext.ensureActive()
                        if (idx == 0 || (idx + 1) % progressStride == 0 || idx + 1 == total) {
                            onProgress(
                                idx + 1,
                                total,
                                "[${pad2(idx + 1)}/${pad2(total)}] Typesetting block ${idx + 1}..."
                            )
                        }
                        renderBodyElements(listOf(element))
                    }

                    // Failsafe: check partName before unzipping bytes so already-drawn images are skipped in O(1)
                    val unrenderedPictures = xwpf.allPictures.mapNotNull { pData ->
                        val knownName = pData.packagePart?.partName?.name
                        if (knownName != null && knownName in drawnPictureParts) return@mapNotNull null
                        val (key, bytes) = getCachedPictureBytes(pData) ?: return@mapNotNull null
                        if (key in drawnPictureParts) null else PictureRenderSpec(bytes, key, null, null)
                    }
                    if (unrenderedPictures.isNotEmpty()) {
                        drawPictureSpecs(
                            specs = unrenderedPictures,
                            xStartPt = activeGeom.marginLeftPt,
                            availWidthPt = contentWidth().toFloat(),
                            align = ParagraphAlignment.CENTER
                        )
                    }

                    pdfDoc.finishPage(currentPage)
            }

            onProgress(1, 1, "Writing PDF & encoding images to storage...")
            context.contentResolver.openOutputStream(outputUri)?.use { out ->
                BufferedOutputStream(out, 65536).use { buffered ->
                    pdfDoc.writeTo(buffered)
                    buffered.flush()
                }
            } ?: error("Unable to open output PDF stream.")
        } finally {
            decodeExecutor.shutdownNow()
            pdfDoc.close()
        }

        val (outName, outSize) = SafFileHelper.queryFileMeta(context, outputUri, "ForgeFolio_Doc.pdf")
        val mediaSuffix = if (embeddedPictureCount > 0) " • $embeddedPictureCount image(s) preserved" else ""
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

                            // Extract text lines (with word separators + bounds + fonts)
                            val stripper = MarginDetectingTextStripper().apply {
                                startPage = pageNum
                                endPage = pageNum
                            }
                            val rawFallbackText = stripper.getText(pdDoc).orEmpty()
                            val textLines = stripper.collectLines().ifEmpty {
                                rawFallbackText.replace("\r\n", "\n")
                                    .split("\n")
                                    .filter { it.isNotEmpty() }
                                    .mapIndexed { li, txt ->
                                        ExtractedTextLine(72f + li * 14f, 11, false, txt)
                                    }
                            }

                            // Extract all embedded images + positions on this page (plus XObject resource fallback)
                            val imageExtractor = PdfImagePlacementExtractor(pdPage, pageH)
                            runCatching { imageExtractor.processPage(pdPage) }
                            val hasXObjects = runCatching {
                                pdPage.resources?.xObjectNames?.iterator()?.hasNext() == true
                            }.getOrDefault(false)
                            if (hasXObjects) {
                                imageExtractor.appendUnvisitedResourceImages(pdPage.resources)
                            }
                            val pageImages = imageExtractor.images
                            extractedImageTotal += pageImages.size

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
                // Exact Layout Preserved: render PDF pages sequentially on PdfRenderer, compress PNG in parallel
                val callerContext = coroutineContext
                val pdfHandle = SafFileHelper.openSeekablePdfDescriptor(context, pdfInfo.uri)
                val renderer = PdfRenderer(pdfHandle.descriptor)
                try {
                    val total = targetPages.size
                    var prevGeom: PageGeometrySpec? = null
                    var lastGeom = customGeom

                    data class ExactPageTask(
                        val idx: Int,
                        val pageNum: Int,
                        val pageW: Int,
                        val pageH: Int,
                        val bitmap: Bitmap,
                        val pngTask: Deferred<ByteArray>
                    )

                    coroutineScope {
                        val compressSemaphore = Semaphore(2)
                        val pending = ArrayDeque<ExactPageTask>(3)

                        suspend fun flushOldest() {
                            val task = pending.removeFirst()
                            val pngBytes = task.pngTask.await()

                            val pageGeom = if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) {
                                PageGeometrySpec(
                                    widthPt = task.pageW,
                                    heightPt = task.pageH,
                                    marginTopPt = 0f,
                                    marginRightPt = 0f,
                                    marginBottomPt = 0f,
                                    marginLeftPt = 0f
                                )
                            } else {
                                customGeom
                            }

                            if (task.idx == 0 && formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) {
                                appliedFormatSummary = "Exact 1:1 (${task.pageW} × ${task.pageH} pt • 0 pt border)"
                            } else if (task.idx > 0 && prevGeom != null && formatMode == DocumentPageFormatMode.KEEP_ORIGINAL &&
                                sectionGeometryChanged(prevGeom!!, pageGeom)
                            ) {
                                val secPara = outDoc.createParagraph()
                                val pPr = secPara.ctp.addNewPPr()
                                applySectionGeometry(pPr.addNewSectPr(), prevGeom!!)
                            } else if (task.idx > 0) {
                                outDoc.createParagraph().isPageBreak = true
                            }

                            prevGeom = pageGeom
                            lastGeom = pageGeom

                            val maxImgWidthPt = (pageGeom.widthPt - pageGeom.marginLeftPt - pageGeom.marginRightPt)
                                .toDouble().coerceAtLeast(72.0) - if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) 0.5 else 0.0
                            val maxImgHeightPt = (pageGeom.heightPt - pageGeom.marginTopPt - pageGeom.marginBottomPt)
                                .toDouble().coerceAtLeast(72.0) - if (formatMode == DocumentPageFormatMode.KEEP_ORIGINAL) 0.5 else 0.0
                            val fitScale = min(maxImgWidthPt / task.pageW, maxImgHeightPt / task.pageH)
                            val drawW = task.pageW * fitScale
                            val drawH = task.pageH * fitScale

                            val para = outDoc.createParagraph().apply {
                                alignment = ParagraphAlignment.CENTER
                                spacingBefore = 0
                                spacingAfter = 0
                            }
                            para.createRun().addPicture(
                                ByteArrayInputStream(pngBytes),
                                XWPFDocument.PICTURE_TYPE_PNG,
                                "page_${task.pageNum}.png",
                                Units.toEMU(drawW),
                                Units.toEMU(drawH)
                            )
                        }

                        try {
                            targetPages.forEachIndexed { idx, pageNum ->
                                callerContext.ensureActive()
                                onProgress(
                                    idx + 1,
                                    total,
                                    "[${pad2(idx + 1)}/${pad2(total)}] Embedding exact layout page $pageNum @ $renderDpi DPI..."
                                )
                                val (pageW, pageH, bitmap) = renderer.openPage(pageNum - 1).use { page ->
                                    val pw = page.width
                                    val ph = page.height
                                    val scale = min(renderDpi / 72f, min(3200f / pw, 3200f / ph))
                                    val bmpW = (pw * scale).roundToInt().coerceAtLeast(1)
                                    val bmpH = (ph * scale).roundToInt().coerceAtLeast(1)
                                    val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
                                    Canvas(bmp).drawColor(Color.WHITE)
                                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                                    Triple(pw, ph, bmp)
                                }

                                val pngTask = async(Dispatchers.Default) {
                                    compressSemaphore.withPermit {
                                        try {
                                            ByteArrayOutputStream(65536).also { baos ->
                                                bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
                                            }.toByteArray()
                                        } finally {
                                            if (!bitmap.isRecycled) bitmap.recycle()
                                        }
                                    }
                                }
                                pending.addLast(ExactPageTask(idx, pageNum, pageW, pageH, bitmap, pngTask))

                                while (pending.size >= 2) {
                                    flushOldest()
                                }
                            }

                            while (pending.isNotEmpty()) {
                                flushOldest()
                            }
                        } catch (t: Throwable) {
                            pending.forEach { task ->
                                task.pngTask.cancel()
                                if (!task.bitmap.isRecycled) task.bitmap.recycle()
                            }
                            throw t
                        }
                    }

                    val bodySectPr = if (outDoc.document.body.isSetSectPr) {
                        outDoc.document.body.sectPr
                    } else {
                        outDoc.document.body.addNewSectPr()
                    }
                    applySectionGeometry(bodySectPr, lastGeom)
                } finally {
                    runCatching { renderer.close() }
                    pdfHandle.close()
                }
            }

            onProgress(1, 1, "Writing .docx archive to storage...")
            context.contentResolver.openOutputStream(outputUri)?.use { out ->
                BufferedOutputStream(out, 65536).use { buffered ->
                    outDoc.write(buffered)
                    buffered.flush()
                }
            } ?: error("Unable to open DOCX output stream.")
        } finally {
            outDoc.close()
        }

        val (outName, outSize) = SafFileHelper.queryFileMeta(context, outputUri, "ForgeFolio_Export.docx")
        val mediaSuffix = if (extractedImageTotal > 0) " • $extractedImageTotal image(s) preserved" else ""
        return ConversionResult(
            uri = outputUri,
            displayName = outName,
            mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            summary = "Converted ${targetPages.size} page(s) (${mode.label}) • $appliedFormatSummary$mediaSuffix • ${PageRangeParser.formatBytes(outSize)}."
        )
    }

    private fun extractXmlRelationshipIds(xml: XmlObject?): List<String> {
        if (xml == null) return emptyList()
        val relNs = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        val qEmbed = QName(relNs, "embed")
        val qId = QName(relNs, "id")
        val ids = linkedSetOf<String>()
        val cursor = xml.newCursor()
        try {
            while (cursor.toNextToken() != XmlCursor.TokenType.NONE) {
                if (cursor.isStart) {
                    cursor.getAttributeText(qEmbed)?.takeIf { it.isNotBlank() }?.let { ids.add(it) }
                    cursor.getAttributeText(qId)?.takeIf { it.isNotBlank() }?.let { ids.add(it) }
                }
            }
        } finally {
            cursor.dispose()
        }
        return ids.toList()
    }

    private fun extractTextBoxParagraphs(xml: XmlObject?): List<String> {
        if (xml == null) return emptyList()
        val result = mutableListOf<String>()
        val cursor = xml.newCursor()
        try {
            var txbxDepth = 0
            val currentPara = StringBuilder()
            while (cursor.toNextToken() != XmlCursor.TokenType.NONE) {
                when {
                    cursor.isStart -> {
                        val name = cursor.name?.localPart
                        if (name == "txbxContent") {
                            txbxDepth++
                        } else if (txbxDepth > 0 && name == "p") {
                            currentPara.setLength(0)
                        } else if (txbxDepth > 0 && name == "t") {
                            cursor.textValue?.let { currentPara.append(it) }
                        } else if (txbxDepth > 0 && name == "br") {
                            currentPara.append('\n')
                        } else if (txbxDepth > 0 && name == "tab") {
                            currentPara.append("    ")
                        }
                    }
                    cursor.isEnd -> {
                        val name = cursor.name?.localPart
                        if (txbxDepth > 0 && name == "p") {
                            val txt = currentPara.toString().trim()
                            if (txt.isNotEmpty()) result.add(txt)
                            currentPara.setLength(0)
                        } else if (name == "txbxContent" && txbxDepth > 0) {
                            txbxDepth--
                        }
                    }
                }
            }
        } finally {
            cursor.dispose()
        }
        return result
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

        override fun writeWordSeparator() {
            super.writeWordSeparator()
            currentLineBuffer.append(wordSeparator ?: " ")
        }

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

        override fun writeParagraphEnd() {
            flushCurrentLine()
            super.writeParagraphEnd()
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
     * together with their CTM-transformed size and top-down page coordinates, with a
     * resource-level fallback so no attached image XObject is ever dropped.
     */
    private inner class PdfImagePlacementExtractor(
        pdPage: PDPage,
        private val pageHeightPt: Float
    ) : PDFGraphicsStreamEngine(pdPage) {

        val images = mutableListOf<ExtractedPdfImage>()
        private val capturedCosObjects = mutableSetOf<COSBase>()

        override fun drawImage(pdImage: PDImage?) {
            if (pdImage == null || images.size >= 250) return
            pdImage.cosObject?.let { capturedCosObjects.add(it) }
            val ctm = graphicsState?.currentTransformationMatrix ?: return
            val drawW = abs(ctm.scalingFactorX).takeIf { it > 4f } ?: pdImage.width.toFloat().coerceAtLeast(16f)
            val drawH = abs(ctm.scalingFactorY).takeIf { it > 4f } ?: pdImage.height.toFloat().coerceAtLeast(16f)
            val leftPt = ctm.translateX.coerceAtLeast(0f)
            val bottomPt = ctm.translateY
            val topPt = (pageHeightPt - bottomPt - drawH).coerceIn(0f, pageHeightPt)

            encodePdfImage(pdImage)?.let { pngBytes ->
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
        }

        fun appendUnvisitedResourceImages(resources: PDResources?, depth: Int = 0) {
            if (resources == null || depth > 4 || images.size >= 250) return
            for (name in resources.xObjectNames) {
                val xObj = runCatching { resources.getXObject(name) }.getOrNull() ?: continue
                when (xObj) {
                    is PDImageXObject -> {
                        val cos = xObj.cosObject
                        if (cos == null || cos !in capturedCosObjects) {
                            cos?.let { capturedCosObjects.add(it) }
                            encodePdfImage(xObj)?.let { pngBytes ->
                                images.add(
                                    ExtractedPdfImage(
                                        leftPt = 72f,
                                        topPt = pageHeightPt,
                                        drawWidthPt = xObj.width.toFloat().coerceAtLeast(24f),
                                        drawHeightPt = xObj.height.toFloat().coerceAtLeast(24f),
                                        pngBytes = pngBytes
                                    )
                                )
                            }
                        }
                    }
                    is PDFormXObject -> {
                        appendUnvisitedResourceImages(xObj.resources, depth + 1)
                    }
                }
            }
        }

        private fun encodePdfImage(pdImage: PDImage): ByteArray? {
            val rawBmp = runCatching { pdImage.image }.getOrNull() ?: return null
            return try {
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

    private data class CachedImageBounds(
        val width: Int,
        val height: Int,
        val mimeType: String?
    )

    private fun decodeBoundsOnly(bytes: ByteArray): CachedImageBounds? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        return if (opts.outWidth > 0 && opts.outHeight > 0) {
            CachedImageBounds(opts.outWidth, opts.outHeight, opts.outMimeType)
        } else {
            null
        }
    }

    private fun decodeSampledBytes(
        bytes: ByteArray,
        maxDim: Int,
        precomputedBounds: CachedImageBounds? = null
    ): Bitmap? {
        val bounds = precomputedBounds ?: decodeBoundsOnly(bytes) ?: return null
        var sample = 1
        while (bounds.width / (sample * 2) >= maxDim || bounds.height / (sample * 2) >= maxDim) {
            sample *= 2
        }
        val useRgb565 = bounds.mimeType.equals("image/jpeg", ignoreCase = true)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (useRgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val scaled = downscaleBitmapIfLarge(decoded, maxDim)
        if (scaled !== decoded) decoded.recycle()
        return scaled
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
        defaultBodySizePt: Int,
        listCounters: MutableMap<String, Int>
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

        val rawPlain = paragraph.text.orEmpty()
        if (paragraph.numID != null && rawPlain.isNotBlank()) {
            val lvl = paragraph.numIlvl?.toInt() ?: 0
            val fmt = paragraph.numFmt.orEmpty()
            val indentPrefix = "  ".repeat(lvl.coerceIn(0, 4))
            val marker = if (fmt.equals("bullet", ignoreCase = true)) {
                "$indentPrefix• "
            } else {
                val key = "${paragraph.numID}_$lvl"
                val nextIdx = (listCounters[key] ?: 0) + 1
                listCounters[key] = nextIdx
                "$indentPrefix$nextIdx. "
            }
            val start = builder.length
            builder.append(marker)
            builder.setSpan(
                AbsoluteSizeSpan(defaultSizePt, true),
                start,
                builder.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }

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
