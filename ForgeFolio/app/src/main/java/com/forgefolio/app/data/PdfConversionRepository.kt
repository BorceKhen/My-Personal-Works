package com.forgefolio.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.forgefolio.app.model.ConversionResult
import com.forgefolio.app.model.DocumentGeometryMath
import com.forgefolio.app.model.ImageOutputFormat
import com.forgefolio.app.model.ImagePageLayout
import com.forgefolio.app.model.ImagePageMargin
import com.forgefolio.app.model.ImagePdfLayoutEngine
import com.forgefolio.app.model.ImageScaleMode
import com.forgefolio.app.model.ImageSlotAlignment
import com.forgefolio.app.model.PageGeometrySpec
import com.forgefolio.app.model.PageOrientation
import com.forgefolio.app.model.PageRangeParser
import com.forgefolio.app.model.PaperSizePreset
import com.forgefolio.app.model.PdfDocumentInfo
import com.forgefolio.app.model.PdfToImageOutputMode
import com.forgefolio.app.model.SelectedImageItem
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class PdfConversionRepository(private val context: Context) {

    fun inspectPdf(uri: Uri): PdfDocumentInfo {
        val (name, size) = SafFileHelper.queryFileMeta(context, uri, "document.pdf")
        var pageCount = 0
        var thumb: Bitmap? = null
        var firstW = 612
        var firstH = 792
        var originalGeom = PageGeometrySpec()

        SafFileHelper.withSeekablePdfDescriptor(context, uri) { fd ->
            PdfRenderer(fd).use { renderer ->
                pageCount = renderer.pageCount
                if (pageCount > 0) {
                    renderer.openPage(0).use { page ->
                        firstW = page.width
                        firstH = page.height
                        val maxThumb = 420f
                        val scale = min(maxThumb / page.width, maxThumb / page.height).coerceAtMost(2f)
                        val w = (page.width * scale).roundToInt().coerceAtLeast(1)
                        val h = (page.height * scale).roundToInt().coerceAtLeast(1)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        Canvas(bmp).drawColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        thumb = bmp
                        originalGeom = inferVisualMarginsFromThumbnail(bmp, firstW.toFloat(), firstH.toFloat())
                    }
                }
            }
        }
        return PdfDocumentInfo(
            uri = uri,
            displayName = name,
            sizeBytes = size,
            pageCount = pageCount,
            firstPageThumbnail = thumb,
            firstPageWidthPt = firstW,
            firstPageHeightPt = firstH,
            originalGeometry = originalGeom
        )
    }

    private fun inferVisualMarginsFromThumbnail(
        bmp: Bitmap,
        pageW: Float,
        pageH: Float
    ): PageGeometrySpec {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return PageGeometrySpec(widthPt = pageW.toInt(), heightPt = pageH.toInt())
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)

        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1
        for (y in 0 until h) {
            val rowOffset = y * w
            for (x in 0 until w) {
                val px = pixels[rowOffset + x]
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)
                if (r < 246 || g < 246 || b < 246) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < minX || maxY < minY) {
            return PageGeometrySpec(widthPt = pageW.toInt().coerceAtLeast(72), heightPt = pageH.toInt().coerceAtLeast(72))
        }
        val ptPerPxX = pageW / w.toFloat()
        val ptPerPxY = pageH / h.toFloat()
        return DocumentGeometryMath.inferMarginsFromTextBounds(
            pageWidthPt = pageW,
            pageHeightPt = pageH,
            minX = minX * ptPerPxX,
            minY = minY * ptPerPxY,
            maxX = (maxX + 1) * ptPerPxX,
            maxY = (maxY + 1) * ptPerPxY
        )
    }

    fun renderPreviewPage(uri: Uri, pageIndex: Int, maxDim: Float = 960f): Bitmap? {
        var result: Bitmap? = null
        SafFileHelper.withSeekablePdfDescriptor(context, uri) { fd ->
            PdfRenderer(fd).use { renderer ->
                if (pageIndex in 0 until renderer.pageCount) {
                    renderer.openPage(pageIndex).use { page ->
                        val scale = min(maxDim / page.width, maxDim / page.height).coerceAtMost(2.5f)
                        val w = (page.width * scale).roundToInt().coerceAtLeast(1)
                        val h = (page.height * scale).roundToInt().coerceAtLeast(1)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        Canvas(bmp).drawColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        result = bmp
                    }
                }
            }
        }
        return result
    }

    fun inspectSelectedImage(uri: Uri): SelectedImageItem {
        val (name, size) = SafFileHelper.queryFileMeta(context, uri, "image.jpg")
        val (w, h) = SafFileHelper.readImageBounds(context, uri)
        val thumb = runCatching { SafFileHelper.decodeSampledBitmapWithExif(context, uri, 220) }.getOrNull()
        return SelectedImageItem(
            id = UUID.randomUUID().toString(),
            uri = uri,
            displayName = name,
            sizeBytes = size,
            widthPx = thumb?.width ?: w,
            heightPx = thumb?.height ?: h,
            thumbnail = thumb
        )
    }

    suspend fun convertPdfToImages(
        pdfInfo: PdfDocumentInfo,
        pageRangeRaw: String,
        format: ImageOutputFormat,
        dpi: Int,
        quality: Int,
        outputMode: PdfToImageOutputMode,
        outputUri: Uri,
        onProgress: (current: Int, total: Int, message: String) -> Unit
    ): ConversionResult {
        val baseName = pdfInfo.displayName.substringBeforeLast(".").ifBlank { "document" }
        val compressFmt = SafFileHelper.compressFormatCompat(format.ext)
        val clampedQuality = quality.coerceIn(10, 100)
        val callerContext = coroutineContext
        var exportedCount = 0

        val pdfHandle = SafFileHelper.openSeekablePdfDescriptor(context, pdfInfo.uri)
        val renderer = PdfRenderer(pdfHandle.descriptor)
        try {
            val targetPages = PageRangeParser.parse(pageRangeRaw, renderer.pageCount)
            require(targetPages.isNotEmpty()) { "No valid pages matched range \"$pageRangeRaw\"." }

            val total = targetPages.size

            if (outputMode == PdfToImageOutputMode.ZIP) {
                val outStream = context.contentResolver.openOutputStream(outputUri)
                    ?: error("Unable to open ZIP output stream.")
                val zos = ZipOutputStream(BufferedOutputStream(outStream, 65536))
                try {
                    coroutineScope {
                        val encodeSem = Semaphore(3)
                        val queue = ArrayDeque<Pair<Int, Deferred<ByteArray>>>()
                        val maxQueued = 3

                        suspend fun flushOldest() {
                            val (pageNum, job) = queue.removeFirst()
                            val bytes = job.await()
                            val entryName = "${baseName}_page_${String.format("%03d", pageNum)}.${format.ext}"
                            zos.putNextEntry(ZipEntry(entryName))
                            zos.write(bytes)
                            zos.closeEntry()
                            exportedCount++
                        }

                        targetPages.forEachIndexed { idx, pageNum ->
                            callerContext.ensureActive()
                            onProgress(idx + 1, total, "[${pad2(idx + 1)}/${pad2(total)}] Rendering page $pageNum @ $dpi DPI...")
                            val renderedBmp = renderPageBitmap(renderer, pageNum - 1, dpi)
                            val job = async(Dispatchers.Default) {
                                encodeSem.withPermit {
                                    compressAndRecycle(renderedBmp, compressFmt, clampedQuality)
                                }
                            }
                            queue.addLast(pageNum to job)
                            if (queue.size >= maxQueued) {
                                flushOldest()
                            }
                        }
                        while (queue.isNotEmpty()) {
                            flushOldest()
                        }
                    }
                } finally {
                    zos.close()
                }
            } else {
                val treeDir = DocumentFile.fromTreeUri(context, outputUri)
                    ?: error("Unable to access selected output folder.")
                coroutineScope {
                    val encodeSem = Semaphore(3)
                    val queue = ArrayDeque<Pair<Int, Deferred<ByteArray>>>()
                    val maxQueued = 3

                    suspend fun flushOldestToFolder() {
                        val (pageNum, job) = queue.removeFirst()
                        val bytes = job.await()
                        val fileName = "${baseName}_page_${String.format("%03d", pageNum)}.${format.ext}"
                        val docFile = treeDir.createFile(format.mimeType, fileName)
                            ?: error("Failed to create $fileName in destination folder.")
                        context.contentResolver.openOutputStream(docFile.uri)?.use { out ->
                            BufferedOutputStream(out, 65536).use { it.write(bytes) }
                        } ?: error("Unable to write $fileName.")
                        exportedCount++
                    }

                    targetPages.forEachIndexed { idx, pageNum ->
                        callerContext.ensureActive()
                        onProgress(idx + 1, total, "[${pad2(idx + 1)}/${pad2(total)}] Writing page $pageNum.${format.ext}...")
                        val renderedBmp = renderPageBitmap(renderer, pageNum - 1, dpi)
                        val job = async(Dispatchers.Default) {
                            encodeSem.withPermit {
                                compressAndRecycle(renderedBmp, compressFmt, clampedQuality)
                            }
                        }
                        queue.addLast(pageNum to job)
                        if (queue.size >= maxQueued) {
                            flushOldestToFolder()
                        }
                    }
                    while (queue.isNotEmpty()) {
                        flushOldestToFolder()
                    }
                }
            }
        } finally {
            runCatching { renderer.close() }
            pdfHandle.close()
        }

        val (outName, _) = SafFileHelper.queryFileMeta(
            context,
            outputUri,
            if (outputMode == PdfToImageOutputMode.ZIP) "${baseName}_pages.zip" else "Selected Folder"
        )
        return ConversionResult(
            uri = outputUri,
            displayName = outName,
            mimeType = if (outputMode == PdfToImageOutputMode.ZIP) "application/zip" else "*/*",
            isFolderTree = outputMode == PdfToImageOutputMode.FOLDER,
            summary = "Exported $exportedCount page(s) as ${format.label} @ $dpi DPI ($clampedQuality% quality)."
        )
    }

    suspend fun convertImagesToPdf(
        images: List<SelectedImageItem>,
        paperPreset: PaperSizePreset,
        orientation: PageOrientation,
        scaleMode: ImageScaleMode,
        layout: ImagePageLayout,
        margin: ImagePageMargin,
        alignment: ImageSlotAlignment,
        outputUri: Uri,
        onProgress: (current: Int, total: Int, message: String) -> Unit
    ): ConversionResult {
        require(images.isNotEmpty()) { "Select at least one image to convert." }

        val pages = ImagePdfLayoutEngine.paginate(images, layout)
        val totalPages = pages.size
        val pdfDocument = PdfDocument()
        try {
            val maxEdge = if (layout == ImagePageLayout.SINGLE) 1800 else 1280
            coroutineScope {
                val decodeSem = Semaphore(4)
                val prefetchWindow = 4
                val prefetched = HashMap<Int, Deferred<Bitmap>>()
                var nextToPrefetch = 0

                fun launchPrefetchUpTo() {
                    while (nextToPrefetch < images.size && prefetched.size < prefetchWindow) {
                        val targetIdx = nextToPrefetch++
                        val targetItem = images[targetIdx]
                        prefetched[targetIdx] = async(Dispatchers.Default) {
                            decodeSem.withPermit {
                                val baseBmp = SafFileHelper.decodeSampledBitmapWithExif(context, targetItem.uri, maxEdge)
                                val rotated = rotateBitmapIfNeeded(baseBmp, targetItem.rotationDegrees)
                                if (rotated !== baseBmp) baseBmp.recycle()
                                rotated
                            }
                        }
                    }
                }

                launchPrefetchUpTo()
                var globalImgIdx = 0

                pages.forEachIndexed { pageIndex, pageItems ->
                    ensureActive()
                    onProgress(
                        pageIndex + 1,
                        totalPages,
                        "[${pad2(pageIndex + 1)}/${pad2(totalPages)}] Laying out PDF page ${pageIndex + 1} (${pageItems.size} plate(s))..."
                    )

                    val (refW, refH) = pageItems.first().effectiveDimensions()
                    val (pageW, pageH) = ImagePdfLayoutEngine.resolvePageDimensionsPt(
                        refWidthPx = refW,
                        refHeightPx = refH,
                        preset = paperPreset,
                        orientation = orientation
                    )

                    val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, pageIndex + 1).create()
                    val page = pdfDocument.startPage(pageInfo)
                    val canvas = page.canvas
                    canvas.drawColor(Color.WHITE)

                    val slotRects = ImagePdfLayoutEngine.computeSlotRects(
                        pageW = pageW.toFloat(),
                        pageH = pageH.toFloat(),
                        marginPt = margin.marginPt.toFloat(),
                        gapPt = 12f,
                        layout = layout,
                        orientation = orientation
                    )

                    pageItems.forEachIndexed { slotIdx, _ ->
                        ensureActive()
                        val slot = slotRects[slotIdx]
                        val curIdx = globalImgIdx++
                        val deferred = prefetched.remove(curIdx)!!
                        launchPrefetchUpTo()
                        val orientedBmp = deferred.await()
                        try {
                            val dst = ImagePdfLayoutEngine.computeImageRectInSlot(
                                srcW = orientedBmp.width,
                                srcH = orientedBmp.height,
                                slot = slot,
                                scaleMode = scaleMode,
                                alignment = alignment
                            )
                            canvas.save()
                            canvas.clipRect(slot.left, slot.top, slot.right, slot.bottom)
                            canvas.drawBitmap(
                                orientedBmp,
                                null,
                                RectF(dst.left, dst.top, dst.right, dst.bottom),
                                null
                            )
                            canvas.restore()
                        } finally {
                            orientedBmp.recycle()
                        }
                    }

                    pdfDocument.finishPage(page)
                }
            }

            context.contentResolver.openOutputStream(outputUri)?.use { out ->
                BufferedOutputStream(out, 65536).use { buffered ->
                    pdfDocument.writeTo(buffered)
                    buffered.flush()
                }
            } ?: error("Unable to open PDF output stream.")
        } finally {
            pdfDocument.close()
        }

        val (outName, outSize) = SafFileHelper.queryFileMeta(context, outputUri, "ForgeFolio_Bundle.pdf")
        return ConversionResult(
            uri = outputUri,
            displayName = outName,
            mimeType = "application/pdf",
            summary = "Compiled ${images.size} plate(s) across $totalPages page(s) • ${paperPreset.label} (${layout.label}) • ${PageRangeParser.formatBytes(outSize)}."
        )
    }

    private fun rotateBitmapIfNeeded(source: Bitmap, rotationDegrees: Int): Bitmap {
        val norm = ((rotationDegrees % 360) + 360) % 360
        if (norm == 0) return source
        val matrix = Matrix().apply { postRotate(norm.toFloat()) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    private fun renderPageBitmap(
        renderer: PdfRenderer,
        pageIndex: Int,
        dpi: Int
    ): Bitmap {
        renderer.openPage(pageIndex).use { page ->
            val rawScale = dpi / 72f
            val maxEdge = 4096f
            val safeScale = min(rawScale, min(maxEdge / page.width, maxEdge / page.height))
            val targetW = (page.width * safeScale).roundToInt().coerceAtLeast(1)
            val targetH = (page.height * safeScale).roundToInt().coerceAtLeast(1)

            val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            Canvas(bitmap).drawColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
            return bitmap
        }
    }

    private fun compressAndRecycle(
        bitmap: Bitmap,
        format: Bitmap.CompressFormat,
        quality: Int
    ): ByteArray {
        return try {
            val baos = ByteArrayOutputStream()
            bitmap.compress(format, quality, baos)
            baos.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun pad2(v: Int): String = String.format("%02d", v)
}
