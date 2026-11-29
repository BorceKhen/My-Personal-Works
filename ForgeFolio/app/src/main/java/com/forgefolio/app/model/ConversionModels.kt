package com.forgefolio.app.model

import android.graphics.Bitmap
import android.net.Uri

enum class ForgeTab(val index: Int, val code: String, val label: String) {
    PDF_TO_IMG(0, "01", "01. PDF → IMG"),
    IMG_TO_PDF(1, "02", "02. IMG → PDF"),
    DOCX_TO_PDF(2, "03", "03. DOCX → PDF"),
    PDF_TO_DOCX(3, "04", "04. PDF → DOCX")
}

enum class ImageOutputFormat(
    val label: String,
    val ext: String,
    val mimeType: String
) {
    PNG("PNG", "png", "image/png"),
    JPG("JPG", "jpg", "image/jpeg"),
    WEBP("WEBP", "webp", "image/webp")
}

enum class PdfDpiPreset(val dpi: Int, val badge: String) {
    DPI_72(72, "72 DPI • Draft"),
    DPI_150(150, "150 DPI • Standard"),
    DPI_300(300, "300 DPI • Archival")
}

enum class PdfToImageOutputMode(val label: String) {
    FOLDER("Folder (SAF Tree)"),
    ZIP("ZIP Archive (.zip)")
}

enum class PaperSizePreset(
    val label: String,
    val widthPt: Int,
    val heightPt: Int,
    val dimensionsBadge: String
) {
    FIT_TO_IMAGE("Fit to Image", 0, 0, "Auto • Source Size"),
    SHORT_BOND("Short Bond / Letter", 612, 792, "612 × 792 pt"),
    LONG_BOND("Long Bond / Folio", 612, 936, "612 × 936 pt"),
    A4("A4", 595, 842, "595 × 842 pt"),
    LEGAL("Legal", 612, 1008, "612 × 1008 pt");

    fun orientedSize(orientation: PageOrientation): Pair<Int, Int> {
        if (this == FIT_TO_IMAGE) return 0 to 0
        return if (orientation == PageOrientation.LANDSCAPE) {
            heightPt to widthPt
        } else {
            widthPt to heightPt
        }
    }
}

enum class PageOrientation(val label: String) {
    PORTRAIT("Portrait"),
    LANDSCAPE("Landscape")
}

enum class ImageScaleMode(val label: String) {
    FIT_INSIDE("Fit Inside"),
    FILL_PAGE("Fill Page")
}

enum class ImagePageLayout(val label: String, val badge: String, val perPage: Int) {
    SINGLE("1 / Page", "Full Folio", 1),
    TWO_UP("2 / Page", "Split Pair", 2),
    FOUR_UP("4 / Page", "2 × 2 Grid", 4)
}

enum class ImagePageMargin(val label: String, val marginPt: Int, val badge: String) {
    NONE("None", 0, "0 pt"),
    NARROW("Narrow", 18, "18 pt"),
    STANDARD("Book", 36, "36 pt"),
    WIDE("Gallery", 54, "54 pt")
}

enum class ImageSlotAlignment(val label: String) {
    START("Top / Left"),
    CENTER("Centered"),
    END("Bottom / Right")
}

enum class MarginPreset(val label: String, val marginPt: Float, val badge: String) {
    NORMAL("Normal (1.0 in)", 72f, "72 pt"),
    NARROW("Narrow (0.5 in)", 36f, "36 pt")
}

enum class DocumentPageFormatMode(val label: String, val badge: String) {
    KEEP_ORIGINAL("Keep Original", "Original Size & Margin"),
    CUSTOM_PRESET("Custom Preset", "Pick Size & Margin")
}

data class PageGeometrySpec(
    val widthPt: Int = 612,
    val heightPt: Int = 792,
    val marginTopPt: Float = 72f,
    val marginRightPt: Float = 72f,
    val marginBottomPt: Float = 72f,
    val marginLeftPt: Float = 72f
) {
    fun summaryBadge(): String =
        "$widthPt × $heightPt pt • Margins ${marginLeftPt.toInt()}/${marginTopPt.toInt()}/${marginRightPt.toInt()}/${marginBottomPt.toInt()} pt"
}

enum class PdfToWordMode(val label: String, val description: String) {
    EDITABLE_TEXT(
        "Editable Text (.docx)",
        "Extracts text blocks via PDFBox into editable Word paragraphs & page breaks."
    ),
    EXACT_LAYOUT(
        "Exact Layout Preserved (.docx)",
        "Renders each PDF page cleanly at high DPI and embeds it so tables & graphics stay intact."
    )
}

data class PdfDocumentInfo(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val pageCount: Int,
    val firstPageThumbnail: Bitmap? = null,
    val firstPageWidthPt: Int = 612,
    val firstPageHeightPt: Int = 792,
    val originalGeometry: PageGeometrySpec = PageGeometrySpec()
)

data class DocxDocumentInfo(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val paragraphCount: Int,
    val tableCount: Int,
    val imageCount: Int = 0,
    val originalGeometry: PageGeometrySpec = PageGeometrySpec()
)

data class SelectedImageItem(
    val id: String,
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val widthPx: Int,
    val heightPx: Int,
    val thumbnail: Bitmap?,
    val rotationDegrees: Int = 0
) {
    fun effectiveDimensions(): Pair<Int, Int> =
        if (((rotationDegrees % 360) + 360) % 360 % 180 == 90) {
            heightPx to widthPx
        } else {
            widthPx to heightPx
        }
}

data class ConversionProgress(
    val isRunning: Boolean = false,
    val current: Int = 0,
    val total: Int = 0,
    val message: String = ""
)

data class ConversionResult(
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
    val isFolderTree: Boolean = false,
    val summary: String
)

data class ShelfArchiveEntry(
    val id: String,
    val title: String,
    val meta: String,
    val badge: String,
    val uri: Uri,
    val mimeType: String,
    val isFolderTree: Boolean,
    val sourceTab: ForgeTab,
    val isExportedOutput: Boolean
)

object PageRangeParser {
    /**
     * Parses a 1-based range string like "1-3, 5, 8-10" into a sorted, deduplicated
     * list of valid 1-based page numbers within [1, totalPages].
     * Blank input or "all" returns all pages 1..totalPages.
     */
    fun parse(raw: String, totalPages: Int): List<Int> {
        if (totalPages <= 0) return emptyList()
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.equals("all", ignoreCase = true)) {
            return (1..totalPages).toList()
        }

        val pages = sortedSetOf<Int>()
        for (token in trimmed.split(",")) {
            val part = token.trim()
            if (part.isEmpty()) continue
            if ("-" in part) {
                val bounds = part.split("-", limit = 2)
                val start = bounds[0].trim().toIntOrNull()
                val end = bounds.getOrNull(1)?.trim()?.toIntOrNull()
                if (start != null && end != null) {
                    val lo = minOf(start, end).coerceAtLeast(1)
                    val hi = maxOf(start, end).coerceAtMost(totalPages)
                    if (lo <= hi) {
                        for (p in lo..hi) pages.add(p)
                    }
                }
            } else {
                val single = part.toIntOrNull()
                if (single != null && single in 1..totalPages) {
                    pages.add(single)
                }
            }
        }
        return pages.toList()
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format("%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format("%.2f MB", mb)
    }
}

data class LayoutRectF(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
}

/**
 * Pure geometry engine shared identically between the interactive Compose layout preview
 * and PdfConversionRepository's PdfDocument canvas export.
 */
object ImagePdfLayoutEngine {

    fun <T> paginate(items: List<T>, layout: ImagePageLayout): List<List<T>> {
        if (items.isEmpty()) return emptyList()
        return items.chunked(layout.perPage.coerceAtLeast(1))
    }

    fun resolvePageDimensionsPt(
        refWidthPx: Int,
        refHeightPx: Int,
        preset: PaperSizePreset,
        orientation: PageOrientation
    ): Pair<Int, Int> {
        if (preset != PaperSizePreset.FIT_TO_IMAGE) {
            return preset.orientedSize(orientation)
        }
        val safeW = refWidthPx.coerceAtLeast(72)
        val safeH = refHeightPx.coerceAtLeast(72)
        val maxPt = 1440f
        val scale = minOf(1f, minOf(maxPt / safeW, maxPt / safeH))
        var w = (safeW * scale).toInt().coerceAtLeast(72)
        var h = (safeH * scale).toInt().coerceAtLeast(72)
        if (orientation == PageOrientation.LANDSCAPE && h > w) {
            val tmp = w; w = h; h = tmp
        } else if (orientation == PageOrientation.PORTRAIT && w > h) {
            val tmp = w; w = h; h = tmp
        }
        return w to h
    }

    fun computeSlotRects(
        pageW: Float,
        pageH: Float,
        marginPt: Float,
        gapPt: Float,
        layout: ImagePageLayout,
        orientation: PageOrientation
    ): List<LayoutRectF> {
        val safeMargin = marginPt.coerceIn(0f, minOf(pageW, pageH) * 0.25f)
        val availW = (pageW - safeMargin * 2f).coerceAtLeast(1f)
        val availH = (pageH - safeMargin * 2f).coerceAtLeast(1f)
        val left = safeMargin
        val top = safeMargin

        return when (layout) {
            ImagePageLayout.SINGLE -> listOf(
                LayoutRectF(left, top, left + availW, top + availH)
            )
            ImagePageLayout.TWO_UP -> {
                val safeGap = gapPt.coerceIn(0f, minOf(availW, availH) * 0.2f)
                if (orientation == PageOrientation.LANDSCAPE && availW >= availH) {
                    val colW = (availW - safeGap) / 2f
                    listOf(
                        LayoutRectF(left, top, left + colW, top + availH),
                        LayoutRectF(left + colW + safeGap, top, left + availW, top + availH)
                    )
                } else {
                    val rowH = (availH - safeGap) / 2f
                    listOf(
                        LayoutRectF(left, top, left + availW, top + rowH),
                        LayoutRectF(left, top + rowH + safeGap, left + availW, top + availH)
                    )
                }
            }
            ImagePageLayout.FOUR_UP -> {
                val safeGap = gapPt.coerceIn(0f, minOf(availW, availH) * 0.2f)
                val colW = (availW - safeGap) / 2f
                val rowH = (availH - safeGap) / 2f
                listOf(
                    LayoutRectF(left, top, left + colW, top + rowH),
                    LayoutRectF(left + colW + safeGap, top, left + availW, top + rowH),
                    LayoutRectF(left, top + rowH + safeGap, left + colW, top + availH),
                    LayoutRectF(left + colW + safeGap, top + rowH + safeGap, left + availW, top + availH)
                )
            }
        }
    }

    fun computeImageRectInSlot(
        srcW: Int,
        srcH: Int,
        slot: LayoutRectF,
        scaleMode: ImageScaleMode,
        alignment: ImageSlotAlignment
    ): LayoutRectF {
        val safeSrcW = srcW.coerceAtLeast(1).toFloat()
        val safeSrcH = srcH.coerceAtLeast(1).toFloat()
        val slotW = slot.width.coerceAtLeast(1f)
        val slotH = slot.height.coerceAtLeast(1f)

        val scale = if (scaleMode == ImageScaleMode.FIT_INSIDE) {
            minOf(slotW / safeSrcW, slotH / safeSrcH)
        } else {
            maxOf(slotW / safeSrcW, slotH / safeSrcH)
        }

        val drawW = safeSrcW * scale
        val drawH = safeSrcH * scale
        val extraX = slotW - drawW
        val extraY = slotH - drawH

        val dstLeft = when {
            scaleMode == ImageScaleMode.FILL_PAGE -> slot.left + extraX / 2f
            alignment == ImageSlotAlignment.START -> slot.left
            alignment == ImageSlotAlignment.END -> slot.left + extraX
            else -> slot.left + extraX / 2f
        }
        val dstTop = when {
            scaleMode == ImageScaleMode.FILL_PAGE -> slot.top + extraY / 2f
            alignment == ImageSlotAlignment.START -> slot.top
            alignment == ImageSlotAlignment.END -> slot.top + extraY
            else -> slot.top + extraY / 2f
        }

        return LayoutRectF(dstLeft, dstTop, dstLeft + drawW, dstTop + drawH)
    }
}

/**
 * Pure conversion math between OOXML twips (1/20 pt) and PDF point geometry,
 * used by WordConversionRepository and unit-tested directly.
 */
object DocumentGeometryMath {
    const val TWIPS_PER_POINT = 20L

    fun twipsToPt(twips: Long?): Float? = twips?.takeIf { it >= 0L }?.let { it / 20f }

    fun ptToTwips(pt: Float): Long = (pt.coerceAtLeast(0f) * TWIPS_PER_POINT).toLong()

    /**
     * Parses OOXML dimension values in twips (BigInteger / Number / numeric String) or
     * explicit unit strings ("pt", "in", "mm", "cm", "pc", "pi") into PDF points (1/72 in).
     */
    fun parseOoxmlMeasureToPt(raw: Any?, xmlString: String? = null): Float? {
        when (raw) {
            is Number -> return (raw.toDouble() / 20.0).toFloat().takeIf { it >= 0f }
        }
        val text = (raw?.toString() ?: xmlString)?.trim()?.lowercase().orEmpty()
        if (text.isEmpty()) return null

        val unitSuffixes = listOf(
            "pt" to 1.0,
            "in" to 72.0,
            "mm" to (72.0 / 25.4),
            "cm" to (72.0 / 2.54),
            "pc" to 12.0,
            "pi" to 12.0
        )
        for ((suffix, multiplier) in unitSuffixes) {
            if (text.endsWith(suffix)) {
                val num = text.removeSuffix(suffix).trim().toDoubleOrNull() ?: return null
                return (num * multiplier).toFloat().takeIf { it >= 0f }
            }
        }
        val twips = text.toDoubleOrNull() ?: return null
        return (twips / 20.0).toFloat().takeIf { it >= 0f }
    }

    fun resolveDocxSectionGeometryFromPts(
        rawWidthPt: Float?,
        rawHeightPt: Float?,
        isLandscape: Boolean?,
        marginTopPt: Float?,
        marginRightPt: Float?,
        marginBottomPt: Float?,
        marginLeftPt: Float?
    ): PageGeometrySpec {
        var wPt = (rawWidthPt?.toInt() ?: 612).coerceIn(144, 2880)
        var hPt = (rawHeightPt?.toInt() ?: 792).coerceIn(144, 2880)

        if (isLandscape == true && wPt < hPt) {
            val tmp = wPt; wPt = hPt; hPt = tmp
        } else if (isLandscape == false && wPt > hPt) {
            val tmp = wPt; wPt = hPt; hPt = tmp
        }

        val maxSideMargin = minOf(wPt, hPt) * 0.4f
        val top = (marginTopPt ?: 72f).coerceIn(0f, maxSideMargin)
        val right = (marginRightPt ?: 72f).coerceIn(0f, maxSideMargin)
        val bottom = (marginBottomPt ?: 72f).coerceIn(0f, maxSideMargin)
        val left = (marginLeftPt ?: 72f).coerceIn(0f, maxSideMargin)

        return PageGeometrySpec(
            widthPt = wPt,
            heightPt = hPt,
            marginTopPt = top,
            marginRightPt = right,
            marginBottomPt = bottom,
            marginLeftPt = left
        )
    }

    fun resolveDocxSectionGeometry(
        rawWidthTwips: Long?,
        rawHeightTwips: Long?,
        isLandscape: Boolean?,
        marginTopTwips: Long?,
        marginRightTwips: Long?,
        marginBottomTwips: Long?,
        marginLeftTwips: Long?
    ): PageGeometrySpec = resolveDocxSectionGeometryFromPts(
        rawWidthPt = twipsToPt(rawWidthTwips),
        rawHeightPt = twipsToPt(rawHeightTwips),
        isLandscape = isLandscape,
        marginTopPt = twipsToPt(marginTopTwips),
        marginRightPt = twipsToPt(marginRightTwips),
        marginBottomPt = twipsToPt(marginBottomTwips),
        marginLeftPt = twipsToPt(marginLeftTwips)
    )

    fun inferMarginsFromTextBounds(
        pageWidthPt: Float,
        pageHeightPt: Float,
        minX: Float?,
        minY: Float?,
        maxX: Float?,
        maxY: Float?,
        fallback: PageGeometrySpec? = null
    ): PageGeometrySpec {
        val wInt = pageWidthPt.toInt().coerceAtLeast(72)
        val hInt = pageHeightPt.toInt().coerceAtLeast(72)
        if (minX == null || minY == null || maxX == null || maxY == null) {
            return fallback?.copy(widthPt = wInt, heightPt = hInt)
                ?: PageGeometrySpec(widthPt = wInt, heightPt = hInt)
        }
        val maxMargin = minOf(pageWidthPt, pageHeightPt) * 0.4f
        val left = minX.coerceIn(0f, maxMargin)
        val right = (pageWidthPt - maxX).coerceIn(0f, maxMargin)
        val top = minY.coerceIn(0f, maxMargin)
        val bottom = (pageHeightPt - maxY).coerceIn(0f, maxMargin)
        return PageGeometrySpec(
            widthPt = wInt,
            heightPt = hInt,
            marginTopPt = top,
            marginRightPt = right,
            marginBottomPt = bottom,
            marginLeftPt = left
        )
    }
}

data class DocxScanSummary(
    val paragraphCount: Int,
    val tableCount: Int,
    val imageCount: Int,
    val geometry: PageGeometrySpec
)

/**
 * Fast streaming .docx inspector using ZipInputStream + SAX over word/document.xml,
 * bypassing XmlBeans DOM and skipping embedded word/fonts blobs.
 */
object DocxFastScanner {
    fun scan(input: java.io.InputStream): DocxScanSummary? {
        var paras = 0
        var tables = 0
        var images = 0
        var foundDocumentXml = false
        var geometry = PageGeometrySpec()

        java.util.zip.ZipInputStream(java.io.BufferedInputStream(input, 65536)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name
                if (name.startsWith("word/media/") && !entry.isDirectory) {
                    images++
                } else if (name == "word/document.xml") {
                    foundDocumentXml = true
                    val spf = javax.xml.parsers.SAXParserFactory.newInstance().apply {
                        isNamespaceAware = true
                    }
                    val parser = spf.newSAXParser()
                    val nonClosingStream = object : java.io.FilterInputStream(zis) {
                        override fun close() = Unit
                    }

                    var tblDepth = 0
                    var inBody = false
                    var capturedFirstSectPr = false
                    var inFirstSectPr = false

                    var rawW: String? = null
                    var rawH: String? = null
                    var isLandscape: Boolean? = null
                    var mTop: String? = null
                    var mRight: String? = null
                    var mBottom: String? = null
                    var mLeft: String? = null

                    fun attrVal(attrs: org.xml.sax.Attributes, key: String): String? {
                        return attrs.getValue("http://schemas.openxmlformats.org/wordprocessingml/2006/main", key)
                            ?: attrs.getValue("w:$key")
                            ?: attrs.getValue(key)
                    }

                    parser.parse(nonClosingStream, object : org.xml.sax.helpers.DefaultHandler() {
                        override fun startElement(
                            uri: String?,
                            localName: String?,
                            qName: String?,
                            attributes: org.xml.sax.Attributes
                        ) {
                            val ln = if (!localName.isNullOrEmpty()) localName else (qName ?: "").substringAfter(':')
                            when (ln) {
                                "body" -> inBody = true
                                "tbl" -> if (inBody) {
                                    if (tblDepth == 0) tables++
                                    tblDepth++
                                }
                                "p" -> if (inBody && tblDepth == 0) {
                                    paras++
                                }
                                "sectPr" -> if (!capturedFirstSectPr) {
                                    inFirstSectPr = true
                                }
                                "pgSz" -> if (inFirstSectPr) {
                                    rawW = attrVal(attributes, "w")
                                    rawH = attrVal(attributes, "h")
                                    val orientStr = attrVal(attributes, "orient")
                                    if (orientStr != null) {
                                        isLandscape = orientStr.equals("landscape", ignoreCase = true)
                                    }
                                }
                                "pgMar" -> if (inFirstSectPr) {
                                    mTop = attrVal(attributes, "top")
                                    mRight = attrVal(attributes, "right")
                                    mBottom = attrVal(attributes, "bottom")
                                    mLeft = attrVal(attributes, "left")
                                }
                            }
                        }

                        override fun endElement(uri: String?, localName: String?, qName: String?) {
                            val ln = if (!localName.isNullOrEmpty()) localName else (qName ?: "").substringAfter(':')
                            when (ln) {
                                "body" -> inBody = false
                                "tbl" -> if (tblDepth > 0) tblDepth--
                                "sectPr" -> if (inFirstSectPr) {
                                    inFirstSectPr = false
                                    capturedFirstSectPr = true
                                }
                            }
                        }
                    })

                    if (capturedFirstSectPr) {
                        geometry = DocumentGeometryMath.resolveDocxSectionGeometryFromPts(
                            rawWidthPt = DocumentGeometryMath.parseOoxmlMeasureToPt(rawW),
                            rawHeightPt = DocumentGeometryMath.parseOoxmlMeasureToPt(rawH),
                            isLandscape = isLandscape,
                            marginTopPt = DocumentGeometryMath.parseOoxmlMeasureToPt(mTop),
                            marginRightPt = DocumentGeometryMath.parseOoxmlMeasureToPt(mRight),
                            marginBottomPt = DocumentGeometryMath.parseOoxmlMeasureToPt(mBottom),
                            marginLeftPt = DocumentGeometryMath.parseOoxmlMeasureToPt(mLeft)
                        )
                    }
                }
                entry = zis.nextEntry
            }
        }
        return if (foundDocumentXml) DocxScanSummary(paras, tables, images, geometry) else null
    }
}
