package com.virtualprinter.pdf

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

data class ConversionResult(
    val pdfFile: File,
    val formatDetected: String,
    val savedInDownloads: Boolean
)

object TicketPdfConverter {

    fun getTicketsDir(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
            ?: File(context.filesDir, "tickets")
        val dir = File(base, "TicketsPDF")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun convertAndSave(context: Context, rawData: ByteArray): ConversionResult {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = getTicketsDir(context)

        if (Prefs.isSaveRaw(context)) {
            val rawFile = File(dir, "raw_$ts.bin")
            FileOutputStream(rawFile).use { it.write(rawData) }
            copyFileToPublicDownloads(context, rawFile, "application/octet-stream")
        }

        val pdfFile = File(dir, "ticket_$ts.pdf")
        val formatDetected: String
        val zplText = extractZplBlock(rawData)

        if (isPdfData(rawData)) {
            FileOutputStream(pdfFile).use { it.write(rawData) }
            formatDetected = "PDF directo"
        } else if (zplText != null) {
            val gfaBitmaps = extractZplGfaBitmaps(zplText)
            if (gfaBitmaps.isNotEmpty()) {
                writeLabelBitmapsToPdf(
                    bitmaps = gfaBitmaps,
                    outputFile = pdfFile,
                    letterFormat = Prefs.isLetterFormat(context)
                )
                gfaBitmaps.forEach { it.recycle() }
                formatDetected = "Etiqueta ZPL grafica (${gfaBitmaps.size})"
            } else if (convertZplViaLabelary(zplText, pdfFile)) {
                formatDetected = "Etiqueta ZPL a PDF"
            } else {
                val bmp = renderTextToBitmap(zplText)
                writeBitmapToPdf(bmp, pdfFile, Prefs.isLetterFormat(context))
                bmp.recycle()
                formatDetected = "Etiqueta ZPL (sin conexion)"
            }
        } else {
            val rasterBitmap = extractGsV0Bitmaps(rawData)
            val escStarBitmap = if (rasterBitmap == null) extractEscStarBitmaps(rawData) else null

            val finalBitmap: Bitmap
            if (rasterBitmap != null) {
                finalBitmap = rasterBitmap
                formatDetected = "Imagen raster ESC/POS (GS v 0)"
            } else if (escStarBitmap != null) {
                finalBitmap = escStarBitmap
                formatDetected = "Imagen ESC/POS (ESC *)"
            } else {
                val rawText = decodeEscPosText(rawData)
                formatDetected = "Texto ESC/POS"
                finalBitmap = renderTextToBitmap(rawText)
            }

            writeBitmapToPdf(
                bitmap = finalBitmap,
                outputFile = pdfFile,
                letterFormat = Prefs.isLetterFormat(context)
            )
            finalBitmap.recycle()
        }

        val savedPublic = copyFileToPublicDownloads(context, pdfFile, "application/pdf")
        return ConversionResult(pdfFile, formatDetected, savedPublic)
    }

    /**
     * Normaliza prefijos binarios del SDK de Zebra:
     * 0x1E (RS) -> '^', 0x1F (US) -> ',', 0x10 (DLE) -> '~'
     */
    private fun normalizeZplControls(data: ByteArray): String {
        val sb = StringBuilder(data.size)
        for (b in data) {
            when (val v = b.toInt() and 0xFF) {
                0x1E -> sb.append('^')
                0x1F -> sb.append(',')
                0x10 -> sb.append('~')
                else -> sb.append(v.toChar())
            }
        }
        return sb.toString()
    }

    private fun extractZplBlock(data: ByteArray): String? {
        val text = normalizeZplControls(data)
        val start = text.indexOf("^XA", ignoreCase = true)
        val end = text.lastIndexOf("^XZ", ignoreCase = true)
        if (start != -1 && end != -1 && end > start) {
            return text.substring(start, end + 3)
        }
        return null
    }

    /**
     * Decodifica imagenes ^GFA (ASCII-Hex + compresion RLE ZPL) 100% offline.
     */
    private fun extractZplGfaBitmaps(zplText: String): List<Bitmap> {
        val bitmaps = mutableListOf<Bitmap>()
        val regex = Regex("\\^GF([AB])?\\s*,?\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,([^\\^~]*)", RegexOption.IGNORE_CASE)
        for (match in regex.findAll(zplText)) {
            val type = match.groupValues[1].uppercase(Locale.US)
            if (type.isNotEmpty() && type != "A") continue

            val totalBytes = match.groupValues[3].toIntOrNull() ?: continue
            val bytesPerRow = match.groupValues[4].toIntOrNull() ?: continue
            val graphicData = match.groupValues[5]

            if (bytesPerRow <= 0 || totalBytes <= 0 || totalBytes < bytesPerRow) continue
            val bmp = decodeZplGfaBitmap(totalBytes, bytesPerRow, graphicData)
            if (bmp != null) {
                bitmaps.add(bmp)
            }
        }
        return bitmaps
    }

    private fun decodeZplGfaBitmap(totalBytes: Int, bytesPerRow: Int, data: String): Bitmap? {
        val height = totalBytes / bytesPerRow
        val widthPx = bytesPerRow * 8
        if (widthPx <= 0 || height <= 0 || widthPx > 4096 || height > 8192) return null

        val rowNibbles = bytesPerRow * 2
        val totalNibbles = height * rowNibbles
        val nibbles = ByteArray(totalNibbles)
        var pos = 0
        var repeatCount = 0

        for (ch in data) {
            if (pos >= totalNibbles) break
            when {
                ch in 'G'..'Y' -> repeatCount += (ch - 'G' + 1)
                ch in 'g'..'z' -> repeatCount += (ch - 'g' + 1) * 20
                ch in '0'..'9' || ch in 'A'..'F' || ch in 'a'..'f' -> {
                    val v = when {
                        ch in '0'..'9' -> ch - '0'
                        ch in 'A'..'F' -> ch - 'A' + 10
                        else -> ch - 'a' + 10
                    }.toByte()
                    val reps = if (repeatCount > 0) repeatCount else 1
                    repeatCount = 0
                    val end = min(totalNibbles, pos + reps)
                    while (pos < end) {
                        nibbles[pos++] = v
                    }
                }
                ch == ',' -> {
                    repeatCount = 0
                    val rem = rowNibbles - (pos % rowNibbles)
                    val end = min(totalNibbles, pos + rem)
                    while (pos < end) {
                        nibbles[pos++] = 0
                    }
                }
                ch == '!' -> {
                    repeatCount = 0
                    val rem = rowNibbles - (pos % rowNibbles)
                    val end = min(totalNibbles, pos + rem)
                    while (pos < end) {
                        nibbles[pos++] = 15
                    }
                }
                ch == ':' -> {
                    repeatCount = 0
                    val rowStart = pos - (pos % rowNibbles)
                    if (rowStart >= rowNibbles) {
                        val end = min(totalNibbles, pos + rowNibbles)
                        while (pos < end) {
                            nibbles[pos] = nibbles[pos - rowNibbles]
                            pos++
                        }
                    }
                }
            }
        }

        val pixels = IntArray(widthPx * height)
        var pxIdx = 0
        for (i in 0 until totalNibbles) {
            val n = nibbles[i].toInt() and 0x0F
            pixels[pxIdx++] = if ((n and 8) != 0) Color.BLACK else Color.WHITE
            pixels[pxIdx++] = if ((n and 4) != 0) Color.BLACK else Color.WHITE
            pixels[pxIdx++] = if ((n and 2) != 0) Color.BLACK else Color.WHITE
            pixels[pxIdx++] = if ((n and 1) != 0) Color.BLACK else Color.WHITE
        }

        val bmp = Bitmap.createBitmap(widthPx, height, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, widthPx, 0, 0, widthPx, height)
        return bmp
    }

    private fun writeLabelBitmapsToPdf(bitmaps: List<Bitmap>, outputFile: File, letterFormat: Boolean) {
        val pdfDocument = PdfDocument()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        bitmaps.forEachIndexed { index, bitmap ->
            if (letterFormat) {
                // Hoja Carta: 612 x 792 pt. Etiqueta centrada a tamano real (~10x10 cm)
                val pageW = 612
                val pageH = 792
                val margin = 36
                val maxW = (pageW - margin * 2).toFloat()
                val maxH = (pageH - margin * 2).toFloat()

                val physicalW = bitmap.width * (72f / 203f)
                val baseW = if (physicalW in 180f..360f) max(physicalW, 284f) else min(340f, maxW)
                val scale = min(baseW / bitmap.width.toFloat(), maxH / bitmap.height.toFloat())
                val destW = (bitmap.width * scale).toInt()
                val destH = (bitmap.height * scale).toInt()
                val destLeft = (pageW - destW) / 2
                val destTop = margin

                val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, index + 1).create()
                val page = pdfDocument.startPage(pageInfo)
                page.canvas.drawColor(Color.WHITE)
                val dstRect = Rect(destLeft, destTop, destLeft + destW, destTop + destH)
                page.canvas.drawBitmap(bitmap, null, dstRect, paint)
                pdfDocument.finishPage(page)
            } else {
                // Pagina exacta del tamano de la etiqueta (203 dpi -> puntos PDF)
                val pageW = max(144, (bitmap.width * (72f / 203f)).toInt())
                val pageH = max(144, (bitmap.height * (72f / 203f)).toInt())
                val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, index + 1).create()
                val page = pdfDocument.startPage(pageInfo)
                page.canvas.drawColor(Color.WHITE)
                page.canvas.drawBitmap(bitmap, null, Rect(0, 0, pageW, pageH), paint)
                pdfDocument.finishPage(page)
            }
        }

        FileOutputStream(outputFile).use { fos ->
            pdfDocument.writeTo(fos)
        }
        pdfDocument.close()
    }

    private fun detectZplInches(zplText: String): Pair<String, String> {
        val pwDots = Regex("\\^PW(\\d+)").find(zplText)?.groupValues?.get(1)?.toIntOrNull()
        val llDots = Regex("\\^LL(\\d+)").find(zplText)?.groupValues?.get(1)?.toIntOrNull()

        val widthIn = if (pwDots != null && pwDots in 200..1600) {
            (pwDots / 203.0).coerceIn(2.0, 6.0)
        } else {
            4.0
        }
        val heightIn = if (llDots != null && llDots in 200..2400) {
            (llDots / 203.0).coerceIn(2.0, 10.0)
        } else {
            4.0
        }
        return Pair(
            String.format(Locale.US, "%.2f", widthIn),
            String.format(Locale.US, "%.2f", heightIn)
        )
    }

    private fun convertZplViaLabelary(zplText: String, outputFile: File): Boolean {
        val (wStr, hStr) = detectZplInches(zplText)
        val zplBytes = zplText.toByteArray(Charsets.UTF_8)
        val endpoints = listOf(
            "https://api.labelary.com/v1/printers/8dpmm/labels/${wStr}x${hStr}/",
            "https://api.labelary.com/v1/printers/8dpmm/labels/${wStr}x${hStr}/0/"
        )
        for (endpoint in endpoints) {
            try {
                val url = URL(endpoint)
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 8000
                    readTimeout = 15000
                    setRequestProperty("Accept", "application/pdf")
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                }
                conn.outputStream.use { it.write(zplBytes) }
                if (conn.responseCode == 200) {
                    val bytes = conn.inputStream.use { it.readBytes() }
                    conn.disconnect()
                    if (isPdfData(bytes)) {
                        FileOutputStream(outputFile).use { it.write(bytes) }
                        return true
                    }
                } else {
                    conn.disconnect()
                }
            } catch (_: Exception) {
            }
        }
        return false
    }

    private fun isPdfData(data: ByteArray): Boolean {
        return data.size >= 4 &&
            data[0] == 0x25.toByte() &&
            data[1] == 0x50.toByte() &&
            data[2] == 0x44.toByte() &&
            data[3] == 0x46.toByte()
    }

    private fun extractGsV0Bitmaps(data: ByteArray): Bitmap? {
        val blocks = mutableListOf<Bitmap>()
        var i = 0
        val n = data.size

        while (i + 8 <= n) {
            if (data[i] == 0x1D.toByte() &&
                data[i + 1] == 0x76.toByte() &&
                data[i + 2] == 0x30.toByte()
            ) {
                val xL = data[i + 4].toInt() and 0xFF
                val xH = data[i + 5].toInt() and 0xFF
                val yL = data[i + 6].toInt() and 0xFF
                val yH = data[i + 7].toInt() and 0xFF

                val widthBytes = xL + (xH shl 8)
                val height = yL + (yH shl 8)
                val start = i + 8
                val totalBytes = widthBytes * height

                if (widthBytes > 0 && height > 0 && start + totalBytes <= n) {
                    val widthPx = widthBytes * 8
                    val pixels = IntArray(widthPx * height)
                    var offset = start
                    for (y in 0 until height) {
                        val rowStart = y * widthPx
                        for (xb in 0 until widthBytes) {
                            val b = data[offset++].toInt() and 0xFF
                            val pxBase = rowStart + xb * 8
                            for (bit in 0 until 8) {
                                val isBlack = ((b shr (7 - bit)) and 1) == 1
                                pixels[pxBase + bit] = if (isBlack) Color.BLACK else Color.WHITE
                            }
                        }
                    }
                    val bmp = Bitmap.createBitmap(widthPx, height, Bitmap.Config.ARGB_8888)
                    bmp.setPixels(pixels, 0, widthPx, 0, 0, widthPx, height)
                    blocks.add(bmp)
                    i = start + totalBytes
                    continue
                }
            }
            i++
        }

        if (blocks.isEmpty()) return null
        return stitchBitmapsVertically(blocks)
    }

    private fun extractEscStarBitmaps(data: ByteArray): Bitmap? {
        val stripes = mutableListOf<Bitmap>()
        var i = 0
        val n = data.size

        while (i + 5 <= n) {
            if (data[i] == 0x1B.toByte() && data[i + 1] == 0x2A.toByte()) {
                val mode = data[i + 2].toInt() and 0xFF
                val nL = data[i + 3].toInt() and 0xFF
                val nH = data[i + 4].toInt() and 0xFF
                val columns = nL + (nH shl 8)
                val bytesPerCol = when (mode) {
                    0, 1 -> 1
                    32, 33 -> 3
                    else -> 0
                }
                val start = i + 5
                val dataLen = columns * bytesPerCol

                if (bytesPerCol > 0 && columns > 0 && start + dataLen <= n) {
                    val height = bytesPerCol * 8
                    val pixels = IntArray(columns * height) { Color.WHITE }
                    for (x in 0 until columns) {
                        val colOffset = start + x * bytesPerCol
                        for (k in 0 until bytesPerCol) {
                            val b = data[colOffset + k].toInt() and 0xFF
                            for (bit in 0 until 8) {
                                val y = k * 8 + bit
                                val isBlack = ((b shr (7 - bit)) and 1) == 1
                                if (isBlack) {
                                    pixels[y * columns + x] = Color.BLACK
                                }
                            }
                        }
                    }
                    val bmp = Bitmap.createBitmap(columns, height, Bitmap.Config.ARGB_8888)
                    bmp.setPixels(pixels, 0, columns, 0, 0, columns, height)
                    stripes.add(bmp)
                    i = start + dataLen
                    continue
                }
            }
            i++
        }

        if (stripes.isEmpty()) return null
        return stitchBitmapsVertically(stripes)
    }

    private fun stitchBitmapsVertically(bitmaps: List<Bitmap>): Bitmap {
        val margin = 24
        val maxW = bitmaps.maxOf { it.width }
        val totalH = bitmaps.sumOf { it.height }
        val combined = Bitmap.createBitmap(maxW + margin * 2, totalH + margin * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(combined)
        canvas.drawColor(Color.WHITE)

        var y = margin.toFloat()
        for (bmp in bitmaps) {
            val x = ((combined.width - bmp.width) / 2f)
            canvas.drawBitmap(bmp, x, y, null)
            y += bmp.height
            bmp.recycle()
        }
        return combined
    }

    private fun decodeEscPosText(data: ByteArray): String {
        val out = ByteArrayOutputStream()
        var i = 0
        val n = data.size
        while (i < n) {
            val b = data[i].toInt() and 0xFF
            when (b) {
                0x1B -> {
                    if (i + 1 < n) {
                        val cmd = data[i + 1].toInt() and 0xFF
                        i += when (cmd) {
                            0x40 -> 2
                            0x21, 0x2D, 0x33, 0x45, 0x47, 0x4D, 0x52, 0x61, 0x64, 0x74 -> 3
                            0x70 -> 5
                            else -> 2
                        }
                    } else {
                        i++
                    }
                }
                0x1D -> {
                    if (i + 1 < n) {
                        val cmd = data[i + 1].toInt() and 0xFF
                        i += when (cmd) {
                            0x21, 0x42, 0x48, 0x66, 0x68, 0x77 -> 3
                            0x56 -> {
                                if (i + 2 < n && ((data[i + 2].toInt() and 0xFF) == 65 || (data[i + 2].toInt() and 0xFF) == 66)) 4 else 3
                            }
                            0x6B -> {
                                if (i + 3 < n) {
                                    val m = data[i + 2].toInt() and 0xFF
                                    if (m >= 65) {
                                        val len = data[i + 3].toInt() and 0xFF
                                        4 + len
                                    } else {
                                        var j = i + 3
                                        while (j < n && data[j] != 0.toByte()) j++
                                        (j - i) + 1
                                    }
                                } else 2
                            }
                            else -> 2
                        }
                    } else {
                        i++
                    }
                }
                0x0A, 0x0D, 0x09 -> {
                    out.write(b)
                    i++
                }
                else -> {
                    if (b >= 0x20) out.write(b)
                    i++
                }
            }
        }

        val cleanBytes = out.toByteArray()
        val utf8 = String(cleanBytes, Charsets.UTF_8)
        val decoded = if (utf8.contains('\uFFFD')) {
            String(cleanBytes, Charset.forName("ISO-8859-1"))
        } else {
            utf8
        }
        return decoded.replace("\r\n", "\n").replace("\r", "\n").trimEnd()
    }

    private fun renderTextToBitmap(text: String): Bitmap {
        val rawLines = if (text.isBlank()) listOf("(Ticket vacio o formato binario)") else text.split("\n")
        val maxCharsPerLine = 48
        val wrappedLines = mutableListOf<String>()
        for (line in rawLines) {
            if (line.length <= maxCharsPerLine) {
                wrappedLines.add(line)
            } else {
                var idx = 0
                while (idx < line.length) {
                    wrappedLines.add(line.substring(idx, min(idx + maxCharsPerLine, line.length)))
                    idx += maxCharsPerLine
                }
            }
        }

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = Typeface.MONOSPACE
            textSize = 24f
        }

        val margin = 36
        val lineHeight = 32
        val width = 760
        val height = max(260, margin * 2 + wrappedLines.size * lineHeight + 20)

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)

        var y = margin + 24f
        for (line in wrappedLines) {
            canvas.drawText(line, margin.toFloat(), y, paint)
            y += lineHeight
        }
        return bitmap
    }

    private fun writeBitmapToPdf(bitmap: Bitmap, outputFile: File, letterFormat: Boolean) {
        val pdfDocument = PdfDocument()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        if (letterFormat) {
            val pageW = 612
            val pageH = 792
            val marginX = 48
            val marginY = 36
            val usableH = pageH - marginY * 2

            val targetW = min(340f, (pageW - marginX * 2).toFloat())
            val scale = targetW / bitmap.width.toFloat()
            val scaledTotalH = bitmap.height * scale
            val totalPages = max(1, ceil(scaledTotalH / usableH).toInt())

            val srcSliceHeightPx = (usableH / scale).toInt().coerceAtLeast(1)

            for (p in 0 until totalPages) {
                val srcTop = p * srcSliceHeightPx
                if (srcTop >= bitmap.height) break
                val srcBottom = min(bitmap.height, srcTop + srcSliceHeightPx)
                val sliceH = srcBottom - srcTop

                val destW = targetW.toInt()
                val destH = (sliceH * scale).toInt()
                val destLeft = (pageW - destW) / 2
                val destTop = marginY

                val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, p + 1).create()
                val page = pdfDocument.startPage(pageInfo)
                page.canvas.drawColor(Color.WHITE)
                val srcRect = Rect(0, srcTop, bitmap.width, srcBottom)
                val dstRect = Rect(destLeft, destTop, destLeft + destW, destTop + destH)
                page.canvas.drawBitmap(bitmap, srcRect, dstRect, paint)
                pdfDocument.finishPage(page)
            }
        } else {
            val pageW = 226
            val scale = pageW.toFloat() / bitmap.width.toFloat()
            val pageH = max(160, (bitmap.height * scale).toInt())
            val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, 1).create()
            val page = pdfDocument.startPage(pageInfo)
            page.canvas.drawColor(Color.WHITE)
            val dstRect = Rect(0, 0, pageW, pageH)
            page.canvas.drawBitmap(bitmap, null, dstRect, paint)
            pdfDocument.finishPage(page)
        }

        FileOutputStream(outputFile).use { fos ->
            pdfDocument.writeTo(fos)
        }
        pdfDocument.close()
    }

    private fun copyFileToPublicDownloads(context: Context, sourceFile: File, mimeType: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, sourceFile.name)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/TicketsPDF")
                }
                val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        sourceFile.inputStream().use { input -> input.copyTo(out) }
                    }
                    true
                } else {
                    false
                }
            } else {
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val targetDir = File(downloadsDir, "TicketsPDF")
                if (!targetDir.exists()) targetDir.mkdirs()
                val target = File(targetDir, sourceFile.name)
                sourceFile.copyTo(target, overwrite = true)
                true
            }
        } catch (_: Exception) {
            false
        }
    }
}
