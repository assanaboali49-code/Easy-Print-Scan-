package com.easyprintscan.app.print

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import com.easyprintscan.app.model.PaperSize
import java.io.File
import java.io.FileOutputStream

object PdfComposer {

    /**
     * Converts selected image URIs into a single PDF while preserving full original
     * image resolution (no downscaling or low-quality JPEG recompression).
     */
    fun composeImagesToPdf(
        context: Context,
        imageUris: List<Uri>,
        paperSize: PaperSize,
        outFile: File
    ): File {
        val pdf = PdfDocument()
        try {
            imageUris.forEachIndexed { idx, uri ->
                val bmp = decodeFullBitmap(context, uri)
                val isLandscape = bmp.width > bmp.height
                val pageW = if (isLandscape) paperSize.heightPt else paperSize.widthPt
                val pageH = if (isLandscape) paperSize.widthPt else paperSize.heightPt

                val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, idx + 1).create()
                val page = pdf.startPage(pageInfo)

                val scale = minOf(
                    pageW.toFloat() / bmp.width.toFloat(),
                    pageH.toFloat() / bmp.height.toFloat()
                )
                val drawW = bmp.width * scale
                val drawH = bmp.height * scale
                val left = (pageW - drawW) / 2f
                val top = (pageH - drawH) / 2f

                val matrix = Matrix().apply {
                    postScale(scale, scale)
                    postTranslate(left, top)
                }
                page.canvas.drawBitmap(bmp, matrix, null)
                pdf.finishPage(page)
                bmp.recycle()
            }
            FileOutputStream(outFile).use { fos ->
                pdf.writeTo(fos)
                fos.flush()
            }
        } finally {
            pdf.close()
        }
        return outFile
    }

    private fun decodeFullBitmap(context: Context, uri: Uri): Bitmap {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = false
            }
        } else {
            context.contentResolver.openInputStream(uri)?.use { input ->
                BitmapFactory.decodeStream(input)
            } ?: throw IllegalStateException("تعذر قراءة الصورة المختارة")
        }
    }
}
